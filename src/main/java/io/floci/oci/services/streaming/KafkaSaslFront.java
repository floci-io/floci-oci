package io.floci.oci.services.streaming;

import org.jboss.logging.Logger;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiPredicate;

/**
 * A SASL/PLAIN front for one stream pool's Kafka endpoint, in {@code strict} signature verification
 * mode. It listens on the pool's Kafka port, runs the SASL exchange of the Kafka protocol itself, and
 * once the client has authenticated it splices the connection to the broker's PLAINTEXT listener,
 * which advertises the front's address, so every connection a client opens from the metadata comes
 * through here too. floci-oci stores only the SHA-256 of an auth token, so the password can be checked
 * here and nowhere in the broker.
 *
 * <p>The exchange follows the Kafka protocol (KIP-43, KIP-152): an optional {@code ApiVersions} request,
 * answered by the broker, then {@code SaslHandshake} for {@code PLAIN}. After a v1 handshake the
 * RFC 4616 token travels in a {@code SaslAuthenticate} request (v0 to v2); after a v0 handshake it
 * travels as one raw size-prefixed frame and success is an empty frame. Anything else before the
 * client has authenticated closes the connection, as a broker with a SASL listener does.
 */
final class KafkaSaslFront implements Closeable {

    private static final Logger LOG = Logger.getLogger(KafkaSaslFront.class);

    static final short SASL_HANDSHAKE = 17;
    static final short API_VERSIONS = 18;
    static final short SASL_AUTHENTICATE = 36;
    static final short NONE = 0;
    static final short UNSUPPORTED_SASL_MECHANISM = 33;
    static final short SASL_AUTHENTICATION_FAILED = 58;
    static final String PLAIN = "PLAIN";
    static final String AUTHENTICATION_FAILED = "Authentication failed: Invalid username or password";

    /** Kafka's default {@code sasl.server.max.receive.size}: no SASL frame is larger. */
    private static final int MAX_PRE_AUTH_FRAME = 524288;
    private static final int CONNECT_TIMEOUT_MILLIS = 5000;
    private static final Duration CLOSE_TIMEOUT = Duration.ofSeconds(5);

    private final ServerSocket server;
    private final String brokerHost;
    private final int brokerPort;
    private final BiPredicate<String, String> credentials;
    private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
    private Thread acceptor;

    private KafkaSaslFront(ServerSocket server, String brokerHost, int brokerPort,
                           BiPredicate<String, String> credentials) {
        this.server = server;
        this.brokerHost = brokerHost;
        this.brokerPort = brokerPort;
        this.credentials = credentials;
    }

    /**
     * Listens on {@code port} (0 for any free port) and splices authenticated connections to
     * {@code brokerHost:brokerPort}. {@code credentials} decides whether a PLAIN username and password
     * may connect.
     */
    static KafkaSaslFront open(int port, String brokerHost, int brokerPort, BiPredicate<String, String> credentials)
            throws IOException {
        ServerSocket server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress(port));
        KafkaSaslFront front = new KafkaSaslFront(server, brokerHost, brokerPort, credentials);
        front.acceptor = Thread.ofVirtual().name("kafka-sasl-front-" + server.getLocalPort()).start(front::accept);
        return front;
    }

    int port() {
        return server.getLocalPort();
    }

    /**
     * Stops listening and closes every connection. It returns once the port is released: a socket a
     * thread is blocked on is only released when that thread wakes up, and the next start of the pool
     * claims the same port again.
     */
    @Override
    public void close() {
        closeQuietly(server);
        for (Socket socket : sockets) {
            closeQuietly(socket);
        }
        sockets.clear();
        try {
            if (!acceptor.join(CLOSE_TIMEOUT)) {
                LOG.warnv("Kafka SASL front on port {0} did not stop within {1}", server.getLocalPort(),
                        CLOSE_TIMEOUT);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void accept() {
        while (!server.isClosed()) {
            try {
                Socket client = server.accept();
                sockets.add(client);
                Thread.ofVirtual().start(() -> serve(client));
            } catch (IOException e) {
                if (!server.isClosed()) {
                    LOG.warnv("Kafka SASL front on port {0} stopped accepting: {1}", server.getLocalPort(),
                            e.getMessage());
                }
                return;
            }
        }
    }

    private void serve(Socket client) {
        Socket broker = new Socket();
        sockets.add(broker);
        try {
            client.setTcpNoDelay(true);
            DataInputStream clientIn = new DataInputStream(new BufferedInputStream(client.getInputStream()));
            DataOutputStream clientOut = new DataOutputStream(new BufferedOutputStream(client.getOutputStream()));
            broker.connect(new InetSocketAddress(brokerHost, brokerPort), CONNECT_TIMEOUT_MILLIS);
            broker.setTcpNoDelay(true);
            DataInputStream brokerIn = new DataInputStream(new BufferedInputStream(broker.getInputStream()));
            DataOutputStream brokerOut = new DataOutputStream(new BufferedOutputStream(broker.getOutputStream()));
            if (!authenticate(clientIn, clientOut, brokerIn, brokerOut)) {
                return;
            }
            Thread upstream = Thread.ofVirtual().start(() -> pipe(clientIn, broker, client));
            pipe(brokerIn, client, broker);
            upstream.join();
        } catch (IOException | BufferUnderflowException e) {
            LOG.debugv("Kafka SASL front connection on port {0} closed: {1}", server.getLocalPort(), e.toString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            closeQuietly(client);
            closeQuietly(broker);
            sockets.remove(client);
            sockets.remove(broker);
        }
    }

    /** Copies {@code from} to {@code to} until either side closes, then closes {@code to}'s output. */
    private static void pipe(InputStream from, Socket to, Socket source) {
        try {
            OutputStream out = to.getOutputStream();
            byte[] buffer = new byte[16384];
            int read;
            while ((read = from.read(buffer)) >= 0) {
                out.write(buffer, 0, read);
                out.flush();
            }
            to.shutdownOutput();
        } catch (IOException e) {
            LOG.debugv("Kafka SASL front stream closed: {0}", e.getMessage());
            closeQuietly(to);
            closeQuietly(source);
        }
    }

    /**
     * Runs the SASL exchange.
     *
     * @return true once the client has authenticated; false when the connection must close
     */
    boolean authenticate(DataInputStream clientIn, DataOutputStream clientOut,
                         DataInputStream brokerIn, DataOutputStream brokerOut) throws IOException {
        boolean handshaken = false;
        while (true) {
            byte[] frame = readFrame(clientIn);
            ByteBuffer request = ByteBuffer.wrap(frame);
            short apiKey = request.getShort();
            short apiVersion = request.getShort();
            int correlationId = request.getInt();
            skipNullableString(request);
            switch (apiKey) {
                case API_VERSIONS -> {
                    if (handshaken) {
                        return false;
                    }
                    writeFrame(brokerOut, frame);
                    writeFrame(clientOut, readFrame(brokerIn));
                }
                case SASL_HANDSHAKE -> {
                    if (handshaken || apiVersion > 1) {
                        return false;
                    }
                    String mechanism = readString(request);
                    boolean plain = PLAIN.equals(mechanism);
                    writeFrame(clientOut, handshakeResponse(correlationId, plain ? NONE : UNSUPPORTED_SASL_MECHANISM));
                    if (!plain) {
                        LOG.debugv("Kafka SASL front refused mechanism {0}", mechanism);
                        return false;
                    }
                    if (apiVersion == 0) {
                        boolean accepted = accepts(readFrame(clientIn));
                        if (accepted) {
                            writeFrame(clientOut, new byte[0]);
                        }
                        return accepted;
                    }
                    handshaken = true;
                }
                case SASL_AUTHENTICATE -> {
                    if (!handshaken || apiVersion > 2) {
                        return false;
                    }
                    boolean flexible = apiVersion >= 2;
                    if (flexible) {
                        skipTaggedFields(request);
                    }
                    byte[] token = flexible ? readCompactBytes(request) : readBytes(request);
                    boolean accepted = accepts(token);
                    writeFrame(clientOut, authenticateResponse(correlationId, apiVersion,
                            accepted ? NONE : SASL_AUTHENTICATION_FAILED, accepted ? null : AUTHENTICATION_FAILED));
                    return accepted;
                }
                default -> {
                    LOG.debugv("Kafka SASL front closed a connection that sent API key {0} before authenticating",
                            apiKey);
                    return false;
                }
            }
        }
    }

    /** Checks an RFC 4616 PLAIN token: {@code [authzid] NUL authcid NUL passwd}. */
    private boolean accepts(byte[] token) {
        String[] parts = new String(token, StandardCharsets.UTF_8).split("\u0000", -1);
        if (parts.length != 3 || parts[1].isEmpty() || parts[2].isEmpty()) {
            return false;
        }
        if (!parts[0].isEmpty() && !parts[0].equals(parts[1])) {
            return false;
        }
        boolean accepted = credentials.test(parts[1], parts[2]);
        if (!accepted) {
            LOG.debugv("Kafka SASL front refused username {0}", parts[1]);
        }
        return accepted;
    }

    static byte[] handshakeResponse(int correlationId, short errorCode) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeInt(correlationId);
        out.writeShort(errorCode);
        out.writeInt(1);
        writeString(out, PLAIN);
        return bytes.toByteArray();
    }

    static byte[] authenticateResponse(int correlationId, short apiVersion, short errorCode, String errorMessage)
            throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeInt(correlationId);
        boolean flexible = apiVersion >= 2;
        if (flexible) {
            writeUnsignedVarint(out, 0);
        }
        out.writeShort(errorCode);
        byte[] message = errorMessage == null ? null : errorMessage.getBytes(StandardCharsets.UTF_8);
        if (flexible) {
            writeUnsignedVarint(out, message == null ? 0 : message.length + 1);
        } else {
            out.writeShort(message == null ? -1 : message.length);
        }
        if (message != null) {
            out.write(message);
        }
        if (flexible) {
            writeUnsignedVarint(out, 1);
        } else {
            out.writeInt(0);
        }
        if (apiVersion >= 1) {
            out.writeLong(0L);
        }
        if (flexible) {
            writeUnsignedVarint(out, 0);
        }
        return bytes.toByteArray();
    }

    private static byte[] readFrame(DataInputStream in) throws IOException {
        int size = in.readInt();
        if (size < 0 || size > MAX_PRE_AUTH_FRAME) {
            throw new IOException("a frame of " + size + " bytes before authentication");
        }
        byte[] frame = new byte[size];
        in.readFully(frame);
        return frame;
    }

    private static void writeFrame(DataOutputStream out, byte[] frame) throws IOException {
        out.writeInt(frame.length);
        out.write(frame);
        out.flush();
    }

    private static void skipNullableString(ByteBuffer buffer) {
        short length = buffer.getShort();
        if (length > 0) {
            buffer.position(buffer.position() + length);
        }
    }

    private static String readString(ByteBuffer buffer) {
        short length = buffer.getShort();
        if (length < 0) {
            return null;
        }
        byte[] value = new byte[length];
        buffer.get(value);
        return new String(value, StandardCharsets.UTF_8);
    }

    private static byte[] readBytes(ByteBuffer buffer) {
        int length = buffer.getInt();
        byte[] value = new byte[Math.max(0, length)];
        buffer.get(value);
        return value;
    }

    private static byte[] readCompactBytes(ByteBuffer buffer) {
        int length = readUnsignedVarint(buffer) - 1;
        byte[] value = new byte[Math.max(0, length)];
        buffer.get(value);
        return value;
    }

    private static void skipTaggedFields(ByteBuffer buffer) {
        int count = readUnsignedVarint(buffer);
        for (int i = 0; i < count; i++) {
            readUnsignedVarint(buffer);
            int size = readUnsignedVarint(buffer);
            buffer.position(buffer.position() + size);
        }
    }

    private static int readUnsignedVarint(ByteBuffer buffer) {
        int value = 0;
        int shift = 0;
        byte b;
        do {
            if (shift > 28) {
                throw new BufferUnderflowException();
            }
            b = buffer.get();
            value |= (b & 0x7f) << shift;
            shift += 7;
        } while ((b & 0x80) != 0);
        return value;
    }

    private static void writeString(DataOutputStream out, String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        out.writeShort(bytes.length);
        out.write(bytes);
    }

    private static void writeUnsignedVarint(DataOutputStream out, int value) throws IOException {
        int remaining = value;
        while ((remaining & ~0x7f) != 0) {
            out.writeByte((remaining & 0x7f) | 0x80);
            remaining >>>= 7;
        }
        out.writeByte(remaining);
    }

    private static void closeQuietly(Closeable closeable) {
        try {
            closeable.close();
        } catch (IOException e) {
            LOG.debugv("Kafka SASL front could not close a socket: {0}", e.getMessage());
        }
    }
}
