package io.floci.oci.services.networkloadbalancer;

import io.floci.oci.services.networkloadbalancer.model.StoredNlbBackend;
import io.floci.oci.services.networkloadbalancer.model.StoredNlbBackendSet;
import io.floci.oci.services.networkloadbalancer.model.StoredNlbListener;
import org.jboss.logging.Logger;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.PortUnreachableException;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/**
 * One listener on its host port. Each TCP connection is relayed to a backend, and so are the datagrams of each
 * UDP client, until the listener's idle timeout passes with no traffic either way. Runs in virtual threads, as
 * the streaming service's Kafka front does, so each side of a connection can end on its own.
 *
 * <p>Like a network load balancer, which does not answer clients itself, it resets a connection its backend
 * refuses, and loses a datagram nothing takes.
 */
final class NetworkLoadBalancerListener implements Closeable {

    private static final Logger LOG = Logger.getLogger(NetworkLoadBalancerListener.class);

    private static final int CONNECT_TIMEOUT_MILLIS = 10_000;
    private static final int ACCEPT_BACKLOG = 1024;
    private static final int TCP_BUFFER_BYTES = 16 * 1024;
    private static final int MAX_DATAGRAM_BYTES = 65_535;
    /** Datagrams of one client that wait for its backend's address; more are lost, as on a full link. */
    private static final int MAX_WAITING_DATAGRAMS = 256;
    private static final Duration CLOSE_TIMEOUT = Duration.ofSeconds(2);
    /** How long idle traffic waits before it looks at the idle timeout again, which an update can shorten. */
    private static final long IDLE_RECHECK_NANOS = TimeUnit.SECONDS.toNanos(1);
    private static final byte[] PROXY_V2_SIGNATURE =
            {0x0D, 0x0A, 0x0D, 0x0A, 0x00, 0x0D, 0x0A, 0x51, 0x55, 0x49, 0x54, 0x0A};

    /** What the listener forwards to, swapped whole on every change of its network load balancer. */
    record Route(String networkLoadBalancerId, StoredNlbListener listener, StoredNlbBackendSet backendSet) {

        /** Whether what goes to {@code backendName} under this route may go on under {@code current}. */
        private boolean keeps(Route current, String backendName) {
            StoredNlbBackend backend = current.backendSet.backends().get(backendName);
            return backendSet.name().equals(current.backendSet.name()) && backend != null && !backend.offline();
        }
    }

    /** What the listener asks the data plane. */
    interface Backends {
        Optional<StoredNlbBackend> choose(Route route, NetworkLoadBalancerFlow flow);

        InetSocketAddress address(Route route, StoredNlbBackend backend) throws IOException;
    }

    private final int port;
    private final Backends backends;
    private final Set<TcpConnection> connections = ConcurrentHashMap.newKeySet();
    private final Map<SocketAddress, UdpSession> sessions = new ConcurrentHashMap<>();
    private volatile Route route;
    private volatile boolean closed;
    private ServerSocket tcp;
    private DatagramSocket udp;
    private Thread tcpThread;
    private Thread udpThread;

    /** Binds {@code port} for the protocols of the listener, all of them or none. */
    NetworkLoadBalancerListener(int port, Route route, Backends backends) throws IOException {
        this.port = port;
        this.route = route;
        this.backends = backends;
        try {
            listen(route.listener());
        } catch (IOException e) {
            close();
            throw e;
        }
    }

    int port() {
        return port;
    }

    Route route() {
        return route;
    }

    /**
     * Forwards to {@code changed} from now on, for which {@link #listen} has bound what was missing. What still goes
     * to a backend that left or went offline is cut off, and so is everything of a protocol no longer taken.
     */
    void update(Route changed) {
        route = changed;
        if (!changed.listener().takesTcp() && tcp != null) {
            closeQuietly(tcp);
            join(tcpThread);
            tcp = null;
            connections.forEach(TcpConnection::reset);
        }
        if (!changed.listener().takesUdp() && udp != null) {
            closeQuietly(udp);
            join(udpThread);
            udp = null;
            sessions.values().forEach(UdpSession::close);
        }
        connections.stream().filter(connection -> !connection.route.keeps(changed, connection.backend.name()))
                .forEach(TcpConnection::reset);
        sessions.values().stream().filter(session -> !session.route.keeps(changed, session.backend.name()))
                .forEach(UdpSession::close);
    }

    /** Binds the host port for the protocols of {@code listener} it is not bound for yet, all of them or none. */
    void listen(StoredNlbListener listener) throws IOException {
        ServerSocket newTcp = null;
        if (listener.takesTcp() && tcp == null) {
            newTcp = new ServerSocket();
            try {
                newTcp.setReuseAddress(true);
                newTcp.bind(new InetSocketAddress(port), ACCEPT_BACKLOG);
            } catch (IOException e) {
                closeQuietly(newTcp);
                throw e;
            }
        }
        if (listener.takesUdp() && udp == null) {
            try {
                udp = new DatagramSocket(port);
            } catch (IOException e) {
                closeQuietly(newTcp);
                throw e;
            }
            DatagramSocket bound = udp;
            udpThread = Thread.ofVirtual().name("nlb-udp-" + port).start(() -> receive(bound));
        }
        if (newTcp != null) {
            tcp = newTcp;
            ServerSocket bound = newTcp;
            tcpThread = Thread.ofVirtual().name("nlb-tcp-" + port).start(() -> accept(bound));
        }
    }

    /** Instant failover: the clients of {@code backendName} get another backend, by a reset for a TCP connection. */
    void leaveBackend(String backendName) {
        sessions.values().stream().filter(session -> session.backend.name().equals(backendName))
                .forEach(UdpSession::close);
        if (route.backendSet().instantFailoverTcpReset()) {
            connections.stream().filter(connection -> connection.backend.name().equals(backendName))
                    .forEach(TcpConnection::reset);
        }
    }

    /** Returns once the host port is free again: a socket is released when the thread blocked on it wakes up. */
    @Override
    public void close() {
        closed = true;
        closeQuietly(tcp);
        closeQuietly(udp);
        connections.forEach(TcpConnection::reset);
        sessions.values().forEach(UdpSession::close);
        join(tcpThread);
        join(udpThread);
    }

    private static void join(Thread thread) {
        try {
            if (thread != null && !thread.join(CLOSE_TIMEOUT)) {
                LOG.warnv("{0} did not stop within {1}", thread.getName(), CLOSE_TIMEOUT);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void closeQuietly(Closeable closeable) {
        if (closeable != null) {
            try {
                closeable.close();
            } catch (IOException e) {
                LOG.debugv("Could not close a socket: {0}", e.getMessage());
            }
        }
    }

    private static InetAddress addressOf(SocketAddress address) {
        return ((InetSocketAddress) address).getAddress();
    }

    private static int portOf(SocketAddress address) {
        return ((InetSocketAddress) address).getPort();
    }

    private static NetworkLoadBalancerFlow flow(Route route, String protocol, SocketAddress client) {
        return new NetworkLoadBalancerFlow(protocol, addressOf(client).getHostAddress(), portOf(client),
                route.networkLoadBalancerId(), route.listener().port());
    }

    /**
     * Nanoseconds to wait for traffic before asking again; none once the timeout in seconds has passed, or when the
     * listener no longer has one for the protocol.
     */
    private static long untilIdle(Integer idleTimeout, long lastTraffic) {
        return idleTimeout == null ? 0 : Math.min(IDLE_RECHECK_NANOS,
                TimeUnit.SECONDS.toNanos(idleTimeout) - (System.nanoTime() - lastTraffic));
    }

    private void accept(ServerSocket server) {
        while (!server.isClosed()) {
            try {
                Socket client = server.accept();
                Thread.ofVirtual().name("nlb-tcp-" + port + "-client").start(() -> serve(client));
            } catch (IOException e) {
                if (!server.isClosed()) {
                    LOG.warnv("Network load balancer listener on host port {0} could not accept a connection: {1}",
                            String.valueOf(port), e.getMessage());
                    pause();
                }
            }
        }
    }

    /** Too many open files is the usual reason: the next accept would fail at once as well. */
    private static void pause() {
        try {
            Thread.sleep(100);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void serve(Socket client) {
        Route current = route;
        Optional<StoredNlbBackend> backend = backends.choose(current, flow(current, "TCP",
                client.getRemoteSocketAddress()));
        if (backend.isEmpty()) {
            reset(client);
            return;
        }
        TcpConnection connection = new TcpConnection(current, backend.get(), client);
        connections.add(connection);
        try {
            if (closed || !current.keeps(route, backend.get().name())) {
                return;
            }
            connection.relay();
        } catch (IOException e) {
            LOG.debugv("Connection to backend {0} failed: {1}", backend.get().name(), e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            connection.reset();
            connections.remove(connection);
        }
    }

    /** A close with no linger time sends a reset. */
    private static void reset(Socket socket) {
        try {
            socket.setSoLinger(true, 0);
        } catch (IOException alreadyClosed) {
            LOG.tracev("Socket closed before its reset: {0}", alreadyClosed.getMessage());
        }
        closeQuietly(socket);
    }

    private final class TcpConnection {
        private final Route route;
        private final StoredNlbBackend backend;
        private final Socket client;
        private final Socket upstream = new Socket();
        private final CountDownLatch open = new CountDownLatch(2);
        private volatile long lastTraffic = System.nanoTime();

        private TcpConnection(Route route, StoredNlbBackend backend, Socket client) {
            this.route = route;
            this.backend = backend;
            this.client = client;
        }

        /** Returns when both sides have ended, or when nothing was sent for the idle timeout. */
        private void relay() throws IOException, InterruptedException {
            client.setTcpNoDelay(true);
            upstream.setTcpNoDelay(true);
            upstream.connect(backends.address(route, backend), CONNECT_TIMEOUT_MILLIS);
            if (route.listener().ppv2()) {
                upstream.getOutputStream().write(proxyHeader(client, route.listener().port()));
            }
            Thread.ofVirtual().name("nlb-to-backend").start(() -> copy(client, upstream));
            Thread.ofVirtual().name("nlb-to-client").start(() -> copy(upstream, client));
            long idle;
            do {
                idle = untilIdle(NetworkLoadBalancerListener.this.route.listener().tcpIdleTimeout(), lastTraffic);
            } while (idle > 0 && !open.await(idle, TimeUnit.NANOSECONDS));
            if (open.getCount() == 0) {
                closeQuietly(client);
                closeQuietly(upstream);
            }
        }

        /** Copies one way and passes the end of the stream on, which leaves the other way open. */
        private void copy(Socket from, Socket to) {
            try {
                InputStream in = from.getInputStream();
                OutputStream out = to.getOutputStream();
                byte[] buffer = new byte[TCP_BUFFER_BYTES];
                for (int read = in.read(buffer); read >= 0; read = in.read(buffer)) {
                    lastTraffic = System.nanoTime();
                    out.write(buffer, 0, read);
                    lastTraffic = System.nanoTime();
                }
                to.shutdownOutput();
            } catch (IOException e) {
                LOG.tracev("Connection to backend {0} ended: {1}", backend.name(), e.getMessage());
                reset();
            } finally {
                open.countDown();
            }
        }

        /** Does nothing to a connection that is closed already. */
        private void reset() {
            NetworkLoadBalancerListener.reset(client);
            NetworkLoadBalancerListener.reset(upstream);
        }
    }

    /**
     * The PROXY protocol v2 header of a TCP connection, with the client and the listener as its two ends
     * (https://www.haproxy.org/download/3.2/doc/proxy-protocol.txt, section 2.2).
     */
    static byte[] proxyHeader(Socket client, int listenerPort) {
        InetAddress source = addressOf(client.getRemoteSocketAddress());
        byte[] from = source.getAddress();
        byte[] to = client.getLocalAddress().getAddress();
        return ByteBuffer.allocate(PROXY_V2_SIGNATURE.length + 2 * Short.BYTES + 2 * from.length + 2 * Short.BYTES)
                .put(PROXY_V2_SIGNATURE)
                .put((byte) 0x21)
                .put((byte) (from.length == 4 ? 0x11 : 0x21))
                .putShort((short) (2 * from.length + 2 * Short.BYTES))
                .put(from)
                .put(to)
                .putShort((short) client.getPort())
                .putShort((short) listenerPort)
                .array();
    }

    private void receive(DatagramSocket socket) {
        DatagramPacket packet = new DatagramPacket(new byte[MAX_DATAGRAM_BYTES], MAX_DATAGRAM_BYTES);
        while (!socket.isClosed()) {
            try {
                packet.setLength(MAX_DATAGRAM_BYTES);
                socket.receive(packet);
                byte[] datagram = Arrays.copyOf(packet.getData(), packet.getLength());
                session(socket, packet.getSocketAddress()).ifPresent(session -> session.offer(datagram));
            } catch (IOException e) {
                if (!socket.isClosed()) {
                    LOG.debugv("Network load balancer listener on host port {0} could not receive a datagram: {1}",
                            String.valueOf(port), e.getMessage());
                }
            }
        }
    }

    /**
     * The client's session, or a new one: "For UDP flows, a later packet is considered as a new flow". None when an
     * {@link #update} took the backend away meanwhile: it may have looked through the sessions before this one.
     */
    private Optional<UdpSession> session(DatagramSocket socket, SocketAddress client) {
        UdpSession session = sessions.get(client);
        if (session != null) {
            return Optional.of(session);
        }
        Route current = route;
        return backends.choose(current, flow(current, "UDP", client)).map(backend -> {
            UdpSession opened = new UdpSession(current, backend, socket, client);
            sessions.put(client, opened);
            if (socket.isClosed() || !current.keeps(route, backend.name())) {
                opened.close();
                return null;
            }
            Thread.ofVirtual().name("nlb-udp-" + port + "-client").start(opened::forward);
            return opened;
        });
    }

    private final class UdpSession {
        private final Route route;
        private final StoredNlbBackend backend;
        private final DatagramSocket listener;
        private final SocketAddress client;
        private final BlockingQueue<byte[]> waiting = new ArrayBlockingQueue<>(MAX_WAITING_DATAGRAMS);
        private volatile long lastTraffic = System.nanoTime();
        private volatile boolean ended;
        private volatile Thread thread;

        private UdpSession(Route route, StoredNlbBackend backend, DatagramSocket listener, SocketAddress client) {
            this.route = route;
            this.backend = backend;
            this.listener = listener;
            this.client = client;
        }

        private void offer(byte[] datagram) {
            if (!waiting.offer(datagram)) {
                LOG.debugv("Lost a datagram for backend {0}: too many are waiting", backend.name());
            }
        }

        /** Sends what the client sends until the session is closed or idle. */
        private void forward() {
            thread = Thread.currentThread();
            try (DatagramSocket upstream = new DatagramSocket()) {
                upstream.connect(backends.address(route, backend));
                Thread.ofVirtual().name("nlb-udp-to-client").start(() -> answer(upstream));
                while (!ended && !closed) {
                    long idle = untilIdle(NetworkLoadBalancerListener.this.route.listener().udpIdleTimeout(),
                            lastTraffic);
                    byte[] datagram = idle > 0 ? waiting.poll(idle, TimeUnit.NANOSECONDS) : null;
                    if (datagram != null) {
                        lastTraffic = System.nanoTime();
                        send(upstream, datagram);
                    } else if (idle <= 0) {
                        return;
                    }
                }
            } catch (IOException e) {
                LOG.debugv("Cannot reach backend {0}: {1}", backend.name(), e.getMessage());
            } catch (InterruptedException closing) {
                LOG.tracev("Session with backend {0} closed", backend.name());
            } finally {
                sessions.remove(client, this);
            }
        }

        private void send(DatagramSocket upstream, byte[] datagram) throws IOException {
            try {
                upstream.send(new DatagramPacket(datagram, datagram.length));
            } catch (PortUnreachableException e) {
                LOG.debugv("Backend {0} took no datagram: {1}", backend.name(), e.getMessage());
            }
        }

        private void answer(DatagramSocket upstream) {
            DatagramPacket packet = new DatagramPacket(new byte[MAX_DATAGRAM_BYTES], MAX_DATAGRAM_BYTES);
            while (!upstream.isClosed()) {
                try {
                    packet.setLength(MAX_DATAGRAM_BYTES);
                    upstream.receive(packet);
                    lastTraffic = System.nanoTime();
                    listener.send(new DatagramPacket(packet.getData(), packet.getLength(), client));
                } catch (IOException e) {
                    LOG.tracev("No answer from backend {0}: {1}", backend.name(), e.getMessage());
                }
            }
        }

        private void close() {
            ended = true;
            sessions.remove(client, this);
            Thread running = thread;
            if (running != null) {
                running.interrupt();
            }
        }
    }
}
