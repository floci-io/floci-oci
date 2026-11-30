package io.floci.oci.services.streaming;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The SASL exchange of {@link KafkaSaslFront}, byte for byte, against a stand-in broker that answers
 * {@code ApiVersions} with a marker and echoes every other frame it receives.
 */
class KafkaSaslFrontTest {

    private static final short METADATA = 3;
    private static final String USER = "acme/alice/ocid1.streampool.oc1.us-ashburn-1.pool";
    private static final String PASSWORD = "token";
    private static final byte[] API_VERSIONS_MARKER = "api-versions".getBytes(StandardCharsets.UTF_8);

    private ServerSocket broker;
    private KafkaSaslFront front;
    private final AtomicInteger brokerFrames = new AtomicInteger();
    private final AtomicInteger brokerConnections = new AtomicInteger();

    @BeforeEach
    void start() throws IOException {
        broker = new ServerSocket(0);
        Thread.ofVirtual().start(this::serveBroker);
        front = KafkaSaslFront.open(0, "127.0.0.1", broker.getLocalPort(),
                (username, password) -> USER.equals(username) && PASSWORD.equals(password));
    }

    @AfterEach
    void stop() throws IOException {
        front.close();
        broker.close();
    }

    @Test
    void handshakeV1AndAuthenticateV0_thenTheConnectionReachesTheBroker() throws IOException {
        try (Client client = connect()) {
            ByteBuffer versions = client.roundTrip(request(KafkaSaslFront.API_VERSIONS, 3, 1, new byte[] {0}));
            assertEquals(1, versions.getInt());
            assertArrayEquals(API_VERSIONS_MARKER, remaining(versions));

            ByteBuffer handshake = client.roundTrip(request(KafkaSaslFront.SASL_HANDSHAKE, 1, 2, string("PLAIN")));
            assertEquals(2, handshake.getInt());
            assertEquals(0, handshake.getShort());
            assertEquals(1, handshake.getInt());
            assertEquals("PLAIN", readString(handshake));

            ByteBuffer authenticated = client.roundTrip(request(KafkaSaslFront.SASL_AUTHENTICATE, 0, 3,
                    bytes(plain("", USER, PASSWORD))));
            assertEquals(3, authenticated.getInt());
            assertEquals(0, authenticated.getShort());
            assertEquals(-1, authenticated.getShort());
            assertEquals(0, authenticated.getInt());
            assertEquals(0, authenticated.remaining());

            byte[] metadata = request(METADATA, 12, 4, new byte[] {1, 2, 3});
            assertArrayEquals(metadata, remaining(client.roundTrip(metadata)));
            assertEquals(2, brokerFrames.get(), "ApiVersions and Metadata reached the broker, SASL did not");
        }
    }

    @Test
    void authenticateV1_carriesTheSessionLifetime() throws IOException {
        try (Client client = connect()) {
            client.roundTrip(request(KafkaSaslFront.SASL_HANDSHAKE, 1, 1, string("PLAIN")));
            ByteBuffer authenticated = client.roundTrip(request(KafkaSaslFront.SASL_AUTHENTICATE, 1, 2,
                    bytes(plain(USER, USER, PASSWORD))));
            assertEquals(2, authenticated.getInt());
            assertEquals(0, authenticated.getShort());
            assertEquals(-1, authenticated.getShort());
            assertEquals(0, authenticated.getInt());
            assertEquals(0L, authenticated.getLong());
            assertEquals(0, authenticated.remaining());
        }
    }

    @Test
    void authenticateV2_wrongPassword_answersSaslAuthenticationFailedAndCloses() throws IOException {
        try (Client client = connect()) {
            client.roundTrip(request(KafkaSaslFront.SASL_HANDSHAKE, 1, 1, string("PLAIN")));
            byte[] token = plain("", USER, "wrong");
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            body.write(token.length + 1);
            body.write(token);
            body.write(0);
            ByteBuffer refused = client.roundTrip(flexibleRequest(KafkaSaslFront.SASL_AUTHENTICATE, 2, 7,
                    body.toByteArray()));
            assertEquals(7, refused.getInt());
            assertEquals(0, refused.get(), "response header tagged fields");
            assertEquals(KafkaSaslFront.SASL_AUTHENTICATION_FAILED, refused.getShort());
            byte[] message = new byte[refused.get() - 1];
            refused.get(message);
            assertEquals(KafkaSaslFront.AUTHENTICATION_FAILED, new String(message, StandardCharsets.UTF_8));
            assertEquals(1, refused.get(), "empty compact auth bytes");
            assertEquals(0L, refused.getLong());
            assertEquals(0, refused.get(), "body tagged fields");
            assertEquals(0, refused.remaining());
            assertTrue(client.closed());
        }
    }

    @Test
    void handshakeV0_takesARawTokenAndAnswersAnEmptyFrame() throws IOException {
        try (Client client = connect()) {
            ByteBuffer handshake = client.roundTrip(request(KafkaSaslFront.SASL_HANDSHAKE, 0, 1, string("PLAIN")));
            assertEquals(1, handshake.getInt());
            assertEquals(0, handshake.getShort());
            assertEquals(0, client.roundTrip(plain("", USER, PASSWORD)).remaining());

            byte[] metadata = request(METADATA, 12, 2, new byte[0]);
            assertArrayEquals(metadata, remaining(client.roundTrip(metadata)));
        }
    }

    @Test
    void handshakeV0_wrongPassword_closes() throws IOException {
        try (Client client = connect()) {
            client.roundTrip(request(KafkaSaslFront.SASL_HANDSHAKE, 0, 1, string("PLAIN")));
            client.send(plain("", USER, "wrong"));
            assertTrue(client.closed());
        }
    }

    @Test
    void anotherMechanism_answersUnsupportedSaslMechanismAndCloses() throws IOException {
        try (Client client = connect()) {
            ByteBuffer handshake = client.roundTrip(request(KafkaSaslFront.SASL_HANDSHAKE, 1, 5,
                    string("SCRAM-SHA-256")));
            assertEquals(5, handshake.getInt());
            assertEquals(KafkaSaslFront.UNSUPPORTED_SASL_MECHANISM, handshake.getShort());
            assertEquals(1, handshake.getInt());
            assertEquals("PLAIN", readString(handshake));
            assertTrue(client.closed());
        }
    }

    @Test
    void aRequestBeforeAuthenticating_closesWithoutReachingTheBroker() throws IOException {
        try (Client client = connect()) {
            client.send(request(METADATA, 12, 1, new byte[0]));
            assertTrue(client.closed());
            assertEquals(0, brokerFrames.get());
            assertEquals(0, brokerConnections.get(), "the front connects to the broker only when it needs it");
        }
    }

    @Test
    void readBytes_aLengthBeyondTheFrame_isRejectedBeforeAllocating() {
        ByteBuffer huge = ByteBuffer.allocate(8).putInt(Integer.MAX_VALUE).putInt(0).flip();
        assertThrows(BufferUnderflowException.class, () -> KafkaSaslFront.readBytes(huge));

        ByteBuffer negative = ByteBuffer.allocate(8).putInt(-2).putInt(0).flip();
        assertThrows(BufferUnderflowException.class, () -> KafkaSaslFront.readBytes(negative));

        ByteBuffer nullMarker = ByteBuffer.allocate(4).putInt(-1).flip();
        assertEquals(0, KafkaSaslFront.readBytes(nullMarker).length);
    }

    @Test
    void readCompactBytes_aLengthBeyondTheFrame_isRejectedBeforeAllocating() {
        ByteBuffer huge = ByteBuffer.wrap(new byte[] {(byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, 0x07, 1, 2});
        assertThrows(BufferUnderflowException.class, () -> KafkaSaslFront.readCompactBytes(huge));

        ByteBuffer overflowing = ByteBuffer.wrap(new byte[] {(byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, 0x0f});
        assertThrows(BufferUnderflowException.class, () -> KafkaSaslFront.readCompactBytes(overflowing));

        ByteBuffer nullMarker = ByteBuffer.wrap(new byte[] {0});
        assertEquals(0, KafkaSaslFront.readCompactBytes(nullMarker).length);
    }

    @Test
    void authenticate_aTokenLongerThanTheFrame_closes() throws IOException {
        try (Client client = connect()) {
            client.roundTrip(request(KafkaSaslFront.SASL_HANDSHAKE, 1, 1, string("PLAIN")));
            byte[] declaredHuge = ByteBuffer.allocate(4).putInt(Integer.MAX_VALUE).array();
            client.send(request(KafkaSaslFront.SASL_AUTHENTICATE, 0, 2, declaredHuge));
            assertTrue(client.closed());
        }
    }

    @Test
    void anIdleClient_isClosedAfterTheAuthenticationDeadline() throws IOException {
        try (KafkaSaslFront quick = KafkaSaslFront.open(0, "127.0.0.1", broker.getLocalPort(),
                (username, password) -> true, Duration.ofMillis(300), 8);
             Client client = new Client(new Socket("127.0.0.1", quick.port()))) {
            long started = System.nanoTime();
            assertTrue(client.closed());
            assertTrue(Duration.ofNanos(System.nanoTime() - started).compareTo(Duration.ofSeconds(4)) < 0,
                    "closed by the deadline, not by the client's read timeout");
            assertEquals(0, brokerConnections.get());
        }
    }

    @Test
    void theAuthenticationDeadline_doesNotCloseAnAuthenticatedConnection() throws IOException, InterruptedException {
        try (KafkaSaslFront quick = KafkaSaslFront.open(0, "127.0.0.1", broker.getLocalPort(),
                (username, password) -> USER.equals(username) && PASSWORD.equals(password), Duration.ofMillis(300), 8);
             Client client = new Client(new Socket("127.0.0.1", quick.port()))) {
            client.roundTrip(request(KafkaSaslFront.SASL_HANDSHAKE, 1, 1, string("PLAIN")));
            client.roundTrip(request(KafkaSaslFront.SASL_AUTHENTICATE, 0, 2, bytes(plain("", USER, PASSWORD))));
            Thread.sleep(600);

            byte[] metadata = request(METADATA, 12, 3, new byte[0]);
            assertArrayEquals(metadata, remaining(client.roundTrip(metadata)));
        }
    }

    @Test
    void connectionsBeyondThePendingLoginCap_areTurnedAway() throws IOException {
        try (KafkaSaslFront capped = KafkaSaslFront.open(0, "127.0.0.1", broker.getLocalPort(),
                (username, password) -> USER.equals(username) && PASSWORD.equals(password),
                KafkaSaslFront.DEFAULT_AUTH_TIMEOUT, 1);
             Client first = new Client(new Socket("127.0.0.1", capped.port()))) {
            first.roundTrip(request(KafkaSaslFront.SASL_HANDSHAKE, 1, 1, string("PLAIN")));
            try (Client second = new Client(new Socket("127.0.0.1", capped.port()))) {
                assertTrue(second.closed(), "the only login slot is taken");
            }

            first.roundTrip(request(KafkaSaslFront.SASL_AUTHENTICATE, 0, 2, bytes(plain("", USER, PASSWORD))));
            try (Client third = new Client(new Socket("127.0.0.1", capped.port()))) {
                ByteBuffer handshake = third.roundTrip(request(KafkaSaslFront.SASL_HANDSHAKE, 1, 5, string("PLAIN")));
                assertEquals(5, handshake.getInt());
                assertEquals(0, handshake.getShort(), "an authenticated connection frees its slot");
            }
        }
    }

    @Test
    void anAuthzidOtherThanTheUsername_isRefused() throws IOException {
        try (Client client = connect()) {
            client.roundTrip(request(KafkaSaslFront.SASL_HANDSHAKE, 1, 1, string("PLAIN")));
            ByteBuffer refused = client.roundTrip(request(KafkaSaslFront.SASL_AUTHENTICATE, 0, 2,
                    bytes(plain("admin", USER, PASSWORD))));
            refused.getInt();
            assertEquals(KafkaSaslFront.SASL_AUTHENTICATION_FAILED, refused.getShort());
            assertTrue(client.closed());
        }
    }

    @Test
    void closingTheFront_freesItsPort() throws IOException {
        int port = front.port();
        front.close();
        try (ServerSocket reused = new ServerSocket(port)) {
            assertEquals(port, reused.getLocalPort());
        }
    }

    private Client connect() throws IOException {
        return new Client(new Socket("127.0.0.1", front.port()));
    }

    private void serveBroker() {
        while (!broker.isClosed()) {
            try {
                Socket connection = broker.accept();
                brokerConnections.incrementAndGet();
                Thread.ofVirtual().start(() -> echo(connection));
            } catch (IOException expected) {
                // The test closed the stand-in broker.
                return;
            }
        }
    }

    private void echo(Socket connection) {
        try (connection) {
            DataInputStream in = new DataInputStream(connection.getInputStream());
            DataOutputStream out = new DataOutputStream(connection.getOutputStream());
            while (true) {
                byte[] frame = new byte[in.readInt()];
                in.readFully(frame);
                brokerFrames.incrementAndGet();
                ByteBuffer header = ByteBuffer.wrap(frame);
                byte[] reply = frame;
                if (header.getShort() == KafkaSaslFront.API_VERSIONS) {
                    header.getShort();
                    reply = ByteBuffer.allocate(4 + API_VERSIONS_MARKER.length)
                            .putInt(header.getInt()).put(API_VERSIONS_MARKER).array();
                }
                out.writeInt(reply.length);
                out.write(reply);
                out.flush();
            }
        } catch (IOException expected) {
            // The front or the test hung up.
        }
    }

    /** A request with header v1: api key, version, correlation id and client id "test". */
    private static byte[] request(short apiKey, int version, int correlationId, byte[] body) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeShort(apiKey);
        out.writeShort(version);
        out.writeInt(correlationId);
        out.write(string("test"));
        out.write(body);
        return bytes.toByteArray();
    }

    /** A request with header v2: header v1 followed by an empty tagged-field section. */
    private static byte[] flexibleRequest(short apiKey, int version, int correlationId, byte[] body)
            throws IOException {
        byte[] tagged = new byte[body.length + 1];
        System.arraycopy(body, 0, tagged, 1, body.length);
        return request(apiKey, version, correlationId, tagged);
    }

    private static byte[] string(String value) throws IOException {
        byte[] utf8 = value.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeShort(utf8.length);
        out.write(utf8);
        return bytes.toByteArray();
    }

    private static byte[] bytes(byte[] value) {
        return ByteBuffer.allocate(4 + value.length).putInt(value.length).put(value).array();
    }

    private static byte[] plain(String authzid, String authcid, String password) {
        return (authzid + "\u0000" + authcid + "\u0000" + password).getBytes(StandardCharsets.UTF_8);
    }

    private static String readString(ByteBuffer buffer) {
        byte[] value = new byte[buffer.getShort()];
        buffer.get(value);
        return new String(value, StandardCharsets.UTF_8);
    }

    private static byte[] remaining(ByteBuffer buffer) {
        return Arrays.copyOfRange(buffer.array(), buffer.position(), buffer.limit());
    }

    private static final class Client implements AutoCloseable {

        private final Socket socket;
        private final DataInputStream in;
        private final DataOutputStream out;

        Client(Socket socket) throws IOException {
            this.socket = socket;
            socket.setSoTimeout(5000);
            this.in = new DataInputStream(socket.getInputStream());
            this.out = new DataOutputStream(socket.getOutputStream());
        }

        void send(byte[] frame) throws IOException {
            out.writeInt(frame.length);
            out.write(frame);
            out.flush();
        }

        ByteBuffer roundTrip(byte[] frame) throws IOException {
            send(frame);
            byte[] response = new byte[in.readInt()];
            in.readFully(response);
            return ByteBuffer.wrap(response);
        }

        boolean closed() throws IOException {
            try {
                return in.read() < 0;
            } catch (EOFException | SocketException expected) {
                // A reset is as closed as an orderly shutdown.
                return true;
            }
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }
}
