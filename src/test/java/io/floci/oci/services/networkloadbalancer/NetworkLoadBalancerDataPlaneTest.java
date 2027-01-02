package io.floci.oci.services.networkloadbalancer;

import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import io.floci.oci.services.networkloadbalancer.model.StoredNetworkLoadBalancer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The data plane against backends in this process: what clients send and get back through a listener's host port. */
@Timeout(60)
class NetworkLoadBalancerDataPlaneTest {

    private static final int BASE_PORT = 24_200;
    private static final int MAX_PORT = 24_219;
    private static final Duration WAIT = Duration.ofSeconds(15);
    private static final Map<String, Object> FAST_CHECKS = Map.of("healthChecker",
            Map.of("protocol", "TCP", "intervalInMillis", 100, "retries", 1));

    private final StorageBackend<String, StoredNetworkLoadBalancer> storage = new InMemoryStorage<>();
    private final List<AutoCloseable> closeables = new ArrayList<>();
    private NetworkLoadBalancerFixture nlbs;

    @BeforeEach
    void start() {
        nlbs = NetworkLoadBalancerFixture.live(storage, BASE_PORT, MAX_PORT);
    }

    @AfterEach
    void stop() throws Exception {
        nlbs.close();
        for (AutoCloseable closeable : closeables) {
            closeable.close();
        }
    }

    /** A backend on TCP and UDP of the same port that answers with its name and what it got. */
    private final class Echo implements AutoCloseable {
        private final String name;
        private final ServerSocket tcp;
        private final DatagramSocket udp;
        private final List<Socket> accepted = new ArrayList<>();

        private Echo(String name) throws IOException {
            this(name, 0);
        }

        private Echo(String name, int port) throws IOException {
            this.name = name;
            tcp = new ServerSocket();
            tcp.setReuseAddress(true);
            tcp.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), port));
            udp = new DatagramSocket(tcp.getLocalPort(), InetAddress.getLoopbackAddress());
            closeables.add(this);
            Thread.ofVirtual().start(this::accept);
            Thread.ofVirtual().start(this::receive);
        }

        private int port() {
            return tcp.getLocalPort();
        }

        private void accept() {
            while (!tcp.isClosed()) {
                try {
                    Socket client = tcp.accept();
                    synchronized (accepted) {
                        accepted.add(client);
                    }
                    Thread.ofVirtual().start(() -> echo(client));
                } catch (IOException closing) {
                    assertTrue(tcp.isClosed());
                }
            }
        }

        private void echo(Socket client) {
            byte[] buffer = new byte[2048];
            try {
                for (int read = client.getInputStream().read(buffer); read >= 0;
                     read = client.getInputStream().read(buffer)) {
                    client.getOutputStream().write((name + ":").getBytes(StandardCharsets.UTF_8));
                    client.getOutputStream().write(buffer, 0, read);
                }
                client.getOutputStream().write("end".getBytes(StandardCharsets.UTF_8));
                client.close();
            } catch (IOException reset) {
                assertTrue(client.isClosed() || reset.getMessage() != null);
            }
        }

        private void receive() {
            while (!udp.isClosed()) {
                try {
                    DatagramPacket packet = new DatagramPacket(new byte[2048], 2048);
                    udp.receive(packet);
                    byte[] answer = (name + ":" + new String(packet.getData(), 0, packet.getLength(),
                            StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8);
                    udp.send(new DatagramPacket(answer, answer.length, packet.getSocketAddress()));
                } catch (IOException closing) {
                    assertTrue(udp.isClosed());
                }
            }
        }

        @Override
        public void close() throws IOException {
            tcp.close();
            udp.close();
            synchronized (accepted) {
                for (Socket client : accepted) {
                    client.close();
                }
            }
        }
    }

    private Socket connect(int port) throws IOException {
        Socket socket = new Socket(InetAddress.getLoopbackAddress(), port);
        socket.setSoTimeout(5000);
        closeables.add(socket);
        return socket;
    }

    private DatagramSocket udpClient() throws IOException {
        DatagramSocket socket = new DatagramSocket(0, InetAddress.getLoopbackAddress());
        socket.setSoTimeout(5000);
        closeables.add(socket);
        return socket;
    }

    private static String ask(Socket socket, String text) throws IOException {
        byte[] sent = text.getBytes(StandardCharsets.UTF_8);
        socket.getOutputStream().write(sent);
        StringBuilder answer = new StringBuilder();
        do {
            int read = socket.getInputStream().read();
            if (read < 0) {
                throw new SocketException("The connection ended");
            }
            answer.append((char) read);
        } while (answer.charAt(answer.length() - 1) != ':');
        return answer + new String(socket.getInputStream().readNBytes(sent.length), StandardCharsets.UTF_8);
    }

    private static String ask(DatagramSocket socket, int port, String text) throws IOException {
        byte[] data = text.getBytes(StandardCharsets.UTF_8);
        socket.send(new DatagramPacket(data, data.length, InetAddress.getLoopbackAddress(), port));
        DatagramPacket answer = new DatagramPacket(new byte[2048], 2048);
        socket.receive(answer);
        return new String(answer.getData(), 0, answer.getLength(), StandardCharsets.UTF_8);
    }

    private String withBackends(Map<String, Object> setChanges, Echo... backends) {
        String id = nlbs.create(Map.of());
        nlbs.addBackendSet(id, "set", setChanges);
        for (Echo backend : backends) {
            nlbs.addBackend(id, "set", backend.name, backend.port(), Map.of());
        }
        return id;
    }

    private void awaitStatus(String id, String backend, String status) {
        await().atMost(WAIT).pollInterval(Duration.ofMillis(50)).until(
                () -> status.equals(nlbs.service.backendHealth(id, "set", backend).get("status")));
    }

    /** Whether a connection still works; a reset shows on a read, not always on the first write. */
    private static boolean works(Socket socket) {
        try {
            return ask(socket, "x").endsWith(":x");
        } catch (SocketTimeoutException e) {
            throw new AssertionError("neither an answer nor a reset", e);
        } catch (IOException reset) {
            return false;
        }
    }

    private static void assertUnreachable(int port) {
        assertThrows(IOException.class, () -> new Socket(InetAddress.getLoopbackAddress(), port).close());
    }

    @Test
    void aTcpListenerRelaysBothWaysAndKeepsAHalfClosedConnectionOpen() throws Exception {
        String id = withBackends(Map.of(), new Echo("a"));
        Integer port = nlbs.addListener(id, "tcp", "set", "TCP", 443, Map.of());

        Socket client = connect(port);
        assertEquals("a:one", ask(client, "one"));
        assertEquals("a:two", ask(client, "two"));
        client.shutdownOutput();

        assertEquals("end", new String(client.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
    }

    @Test
    void aTcpListenerCarriesMoreThanItsBuffersHold() throws Exception {
        ServerSocket sink = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        closeables.add(sink);
        byte[] sent = new byte[20_000_000];
        for (int i = 0; i < sent.length; i++) {
            sent[i] = (byte) (i * 31 + i / 251);
        }
        Thread.ofVirtual().start(() -> {
            try (Socket client = sink.accept()) {
                client.getOutputStream().write(client.getInputStream().readAllBytes());
            } catch (IOException e) {
                throw new AssertionError(e);
            }
        });
        String id = withBackends(Map.of("healthChecker", Map.of("protocol", "TCP", "port", sharedHealthPort())));
        nlbs.addBackend(id, "set", "sink", sink.getLocalPort(), Map.of());
        Integer port = nlbs.addListener(id, "tcp", "set", "TCP", 443, Map.of());

        Socket client = connect(port);
        Thread.ofVirtual().start(() -> {
            try {
                client.getOutputStream().write(sent);
                client.shutdownOutput();
            } catch (IOException e) {
                throw new AssertionError(e);
            }
        });

        assertArrayEquals(sent, client.getInputStream().readAllBytes());
    }

    private int sharedHealthPort() throws IOException {
        return new Echo("health").port();
    }

    @Test
    void oneHostPortServesTcpAndUdpOfAListenerForBoth() throws Exception {
        String id = withBackends(Map.of("policy", "TWO_TUPLE"), new Echo("a"), new Echo("b"), new Echo("c"));
        Integer port = nlbs.addListener(id, "both", "set", "TCP_AND_UDP", 53, Map.of());

        String overTcp = ask(connect(port), "q");
        String overUdp = ask(udpClient(), port, "q");

        assertTrue(overTcp.endsWith(":q"), overTcp);
        assertEquals(overTcp, overUdp, "a 2-tuple has no protocol, so a client gets one backend for both");
    }

    @Test
    void aUdpClientKeepsItsBackendUntilTheIdleTimeout() throws Exception {
        Echo first = new Echo("a");
        String id = withBackends(Map.of(), first);
        Integer port = nlbs.addListener(id, "udp", "set", "UDP", 53, Map.of("udpIdleTimeout", 1));
        DatagramSocket client = udpClient();
        assertEquals("a:1", ask(client, port, "1"));

        nlbs.addBackend(id, "set", "b", new Echo("b").port(), Map.of());
        nlbs.service.updateBackend(id, "set", "a", Map.of("isDrain", true), null);

        assertEquals("a:2", ask(client, port, "2"));
        await().atMost(WAIT).pollInterval(Duration.ofMillis(1500)).pollDelay(Duration.ofMillis(1500))
                .until(() -> "b:3".equals(ask(client, port, "3")));
    }

    @Test
    void anIdleTcpConnectionIsReset() throws Exception {
        String id = withBackends(Map.of(), new Echo("a"));
        Integer port = nlbs.addListener(id, "tcp", "set", "TCP", 443, Map.of("tcpIdleTimeout", 1));
        Socket client = connect(port);
        assertEquals("a:1", ask(client, "1"));

        assertThrows(SocketException.class, () -> client.getInputStream().read());
    }

    @Test
    void aShorterIdleTimeoutCountsForTrafficThatIsIdleAlready() throws Exception {
        String id = withBackends(Map.of(), new Echo("a"));
        Integer port = nlbs.addListener(id, "both", "set", "TCP_AND_UDP", 443, Map.of());
        Socket connection = connect(port);
        DatagramSocket client = udpClient();
        assertEquals("a:1", ask(connection, "1"));
        assertEquals("a:1", ask(client, port, "1"));
        nlbs.addBackend(id, "set", "b", new Echo("b").port(), Map.of());
        nlbs.service.updateBackend(id, "set", "a", Map.of("isDrain", true), null);

        nlbs.service.updateListener(id, "both", Map.of("tcpIdleTimeout", 1, "udpIdleTimeout", 1), null);

        assertThrows(SocketException.class, () -> connection.getInputStream().read());
        await().atMost(WAIT).pollInterval(Duration.ofMillis(2500)).pollDelay(Duration.ofMillis(2500))
                .until(() -> "b:2".equals(ask(client, port, "2")));
    }

    @Test
    void fiveTupleSpreadsTheConnectionsOfOneClient() throws Exception {
        String id = withBackends(Map.of(), new Echo("a"), new Echo("b"));
        Integer port = nlbs.addListener(id, "tcp", "set", "TCP", 443, Map.of());

        Set<String> answers = new TreeSet<>();
        for (int i = 0; i < 40; i++) {
            answers.add(ask(connect(port), "x"));
        }

        assertEquals(Set.of("a:x", "b:x"), answers);
    }

    @Test
    void aBackendForAnyPortGetsTheListenersPort() throws Exception {
        Echo backend = new Echo("a");
        String id = nlbs.create(Map.of());
        nlbs.addBackendSet(id, "set", Map.of("healthChecker", Map.of("protocol", "TCP", "port", backend.port())));
        nlbs.addBackend(id, "set", "any", 0, Map.of());
        Integer port = nlbs.addListener(id, "tcp", "set", "TCP", backend.port(), Map.of());

        assertEquals("a:x", ask(connect(port), "x"));
    }

    @Test
    void aTargetIsReachedWhereItsWorkloadIsNow() throws Exception {
        nlbs.targets.put("ocid1.instance.oc1.iad.web", "127.0.0.1");
        Echo backend = new Echo("a");
        String id = nlbs.create(Map.of());
        nlbs.addBackendSet(id, "set", Map.of());
        nlbs.service.createBackend(id, "set", Map.of("targetId", "ocid1.instance.oc1.iad.web", "port",
                backend.port()), null);
        Integer port = nlbs.addListener(id, "tcp", "set", "TCP", 443, Map.of());

        assertEquals("a:x", ask(connect(port), "x"));
        nlbs.targets.put("ocid1.instance.oc1.iad.web", "169.254.169.254");
        assertThrows(IOException.class, () -> ask(connect(port), "x"));
    }

    @Test
    void proxyProtocolTellsTheBackendWhoTheClientIs() throws Exception {
        ServerSocket backend = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
        closeables.add(backend);
        String id = withBackends(Map.of("healthChecker", Map.of("protocol", "TCP", "port", sharedHealthPort())));
        nlbs.addBackend(id, "set", "raw", backend.getLocalPort(), Map.of());
        Integer port = nlbs.addListener(id, "tcp", "set", "TCP", 443, Map.of("isPpv2Enabled", true));

        Socket client = new Socket("127.0.0.1", port);
        closeables.add(client);
        client.getOutputStream().write('x');
        byte[] header;
        try (Socket accepted = backend.accept()) {
            header = accepted.getInputStream().readNBytes(29);
        }

        byte[] expected = {0x0D, 0x0A, 0x0D, 0x0A, 0, 0x0D, 0x0A, 'Q', 'U', 'I', 'T', 0x0A, 0x21, 0x11, 0, 12,
                127, 0, 0, 1, 127, 0, 0, 1, (byte) (client.getLocalPort() >> 8), (byte) client.getLocalPort(),
                443 >> 8, (byte) 443, 'x'};
        assertArrayEquals(expected, header);
    }

    @Test
    void drainingKeepsConnectionsAndOfflineEndsThem() throws Exception {
        String id = withBackends(Map.of(), new Echo("a"));
        Integer port = nlbs.addListener(id, "tcp", "set", "TCP", 443, Map.of());
        Socket client = connect(port);
        assertTrue(works(client));

        nlbs.service.updateBackend(id, "set", "a", Map.of("isDrain", true), null);
        assertTrue(works(client), "a drained backend keeps its connections");
        Socket refused = connect(port);
        assertThrows(IOException.class, () -> ask(refused, "x"));

        nlbs.service.updateBackend(id, "set", "a", Map.of("isOffline", true), null);
        assertFalse(works(client), "an offline backend gets no traffic");
    }

    @Test
    void anUnhealthyBackendGetsNoNewConnections() throws Exception {
        Echo failing = new Echo("a");
        String id = withBackends(FAST_CHECKS, failing, new Echo("b"));
        Integer port = nlbs.addListener(id, "tcp", "set", "TCP", 443, Map.of());
        awaitStatus(id, "a", "OK");
        assertEquals("OK", nlbs.service.health(id).get("status"));

        failing.close();
        awaitStatus(id, "a", "CRITICAL");

        for (int i = 0; i < 20; i++) {
            assertEquals("b:x", ask(connect(port), "x"));
        }
        assertEquals("WARNING", nlbs.service.backendSetHealth(id, "set").get("status"));
        assertEquals("STANDBY", nlbs.service.operationalStatus(id, "set", "a").get("status"));
        assertEquals("ACTIVE", nlbs.service.operationalStatus(id, "set", "b").get("status"));
    }

    @Test
    void instantFailoverMovesExistingTraffic() throws Exception {
        Echo primary = new Echo("a");
        String id = withBackends(Map.of("isInstantFailoverEnabled", true, "healthChecker",
                FAST_CHECKS.get("healthChecker")), primary);
        nlbs.addBackend(id, "set", "b", new Echo("b").port(), Map.of("isBackup", true));
        Integer port = nlbs.addListener(id, "both", "set", "TCP_AND_UDP", 443, Map.of());
        awaitStatus(id, "a", "OK");
        awaitStatus(id, "b", "OK");
        Socket connection = connect(port);
        DatagramSocket client = udpClient();
        assertEquals("a:x", ask(connection, "x"));
        assertEquals("a:x", ask(client, port, "x"));

        primary.tcp.close();
        awaitStatus(id, "a", "CRITICAL");

        assertFalse(works(connection), "the client is told to connect again");
        assertEquals("b:x", ask(client, port, "x"));
    }

    @Test
    void withoutInstantFailoverExistingTrafficStays() throws Exception {
        Echo primary = new Echo("a");
        String id = withBackends(FAST_CHECKS, primary);
        nlbs.addBackend(id, "set", "b", new Echo("b").port(), Map.of("isBackup", true));
        Integer port = nlbs.addListener(id, "both", "set", "TCP_AND_UDP", 443, Map.of());
        awaitStatus(id, "a", "OK");
        Socket connection = connect(port);
        DatagramSocket client = udpClient();
        assertEquals("a:x", ask(connection, "x"));
        assertEquals("a:x", ask(client, port, "x"));

        primary.tcp.close();
        awaitStatus(id, "a", "CRITICAL");

        assertTrue(works(connection));
        assertEquals("a:x", ask(client, port, "x"));
    }

    @Test
    void instantFailoverKeepsTrafficWhenNoBackendIsHealthy() throws Exception {
        Echo only = new Echo("a");
        String id = withBackends(Map.of("isInstantFailoverEnabled", true, "isFailOpen", true, "healthChecker",
                FAST_CHECKS.get("healthChecker")), only);
        Integer port = nlbs.addListener(id, "tcp", "set", "TCP", 443, Map.of());
        awaitStatus(id, "a", "OK");
        Socket connection = connect(port);
        assertTrue(works(connection));

        only.tcp.close();
        awaitStatus(id, "a", "CRITICAL");

        assertTrue(works(connection));
    }

    @Test
    void theStandbyBackendStaysActiveAfterAFailover() throws Exception {
        Echo primary = new Echo("a");
        int primaryPort = primary.port();
        String id = withBackends(Map.of("areOperationallyActiveBackendsPreferred", true, "healthChecker",
                FAST_CHECKS.get("healthChecker")), primary);
        nlbs.addBackend(id, "set", "b", new Echo("b").port(), Map.of("isBackup", true));
        Integer port = nlbs.addListener(id, "tcp", "set", "TCP", 443, Map.of());
        awaitStatus(id, "a", "OK");
        awaitStatus(id, "b", "OK");
        assertEquals("STANDBY", nlbs.service.operationalStatus(id, "set", "b").get("status"));
        assertEquals("a:x", ask(connect(port), "x"));

        primary.close();
        awaitStatus(id, "a", "CRITICAL");
        new Echo("a", primaryPort);
        awaitStatus(id, "a", "OK");

        assertEquals("b:x", ask(connect(port), "x"));
        assertEquals("STANDBY", nlbs.service.operationalStatus(id, "set", "a").get("status"));
    }

    @Test
    void aListenerKeepsItsHostPortWhenItsProtocolChanges() throws Exception {
        String id = withBackends(Map.of(), new Echo("a"));
        Integer port = nlbs.addListener(id, "l", "set", "TCP", 443, Map.of());
        Socket connection = connect(port);
        assertTrue(works(connection));

        nlbs.service.updateListener(id, "l", Map.of("protocol", "UDP"), null);

        assertEquals(port, nlbs.hostPort(id, "l"));
        assertEquals("a:x", ask(udpClient(), port, "x"));
        assertFalse(works(connection));
        assertUnreachable(port);
    }

    @Test
    void aListenerMovesWhenAProtocolIsTakenOnItsHostPort() throws Exception {
        String id = withBackends(Map.of(), new Echo("a"));
        Integer port = nlbs.addListener(id, "l", "set", "TCP", 443, Map.of());
        closeables.add(new DatagramSocket(port));

        nlbs.service.updateListener(id, "l", Map.of("protocol", "TCP_AND_UDP"), null);

        Integer moved = nlbs.hostPort(id, "l");
        assertNotEquals(port, moved);
        assertEquals("a:x", ask(connect(moved), "x"));
        assertEquals("a:x", ask(udpClient(), moved, "x"));
        assertUnreachable(port);
    }

    @Test
    void aFullPortRangeRefusesTheListenerAndChangesNothing() throws Exception {
        nlbs.close();
        nlbs = NetworkLoadBalancerFixture.live(storage, BASE_PORT, BASE_PORT + 1);
        String id = withBackends(Map.of(), new Echo("a"));
        Integer port = nlbs.addListener(id, "one", "set", "TCP", 1, Map.of());
        nlbs.addListener(id, "two", "set", "TCP", 2, Map.of());

        NetworkLoadBalancerFixture.assertRefused(400, "LimitExceeded",
                () -> nlbs.addListener(id, "three", "set", "TCP", 3, Map.of()));

        assertEquals(Set.of("one", "two"), nlbs.service.get(id).getListeners().keySet());
        assertEquals("a:x", ask(connect(port), "x"));
        nlbs.service.deleteListener(id, "one", null);
        assertEquals(port, nlbs.addListener(id, "three", "set", "TCP", 3, Map.of()));
    }

    @Test
    void listenersWithoutAPortOfTheirOwnBindNothing() {
        String id = nlbs.create(Map.of());
        nlbs.addBackendSet(id, "set", Map.of());

        assertNull(nlbs.addListener(id, "any", "set", "ANY", 0, Map.of()));
    }

    @Test
    void aRestartServesTheListenersOnTheirHostPorts() throws Exception {
        String id = withBackends(Map.of(), new Echo("a"));
        nlbs.addListener(id, "first", "set", "TCP", 1, Map.of());
        Integer port = nlbs.addListener(id, "second", "set", "TCP_AND_UDP", 2, Map.of());
        nlbs.service.deleteListener(id, "first", null);
        String deleted = withBackends(Map.of(), new Echo("b"));
        nlbs.addListener(deleted, "gone", "set", "TCP", 1, Map.of());
        nlbs.service.delete(deleted, null);
        nlbs.close();
        assertUnreachable(port);

        nlbs = NetworkLoadBalancerFixture.live(storage, BASE_PORT, MAX_PORT);
        nlbs.service.restorePersistedListeners();

        assertEquals(port, nlbs.hostPort(id, "second"));
        assertEquals("a:x", ask(connect(port), "x"));
        assertEquals("a:x", ask(udpClient(), port, "x"));
        assertUnreachable(BASE_PORT);
    }

    @Test
    void aRestartMovesAListenerWhoseHostPortIsTaken() throws Exception {
        String id = withBackends(Map.of(), new Echo("a"));
        Integer port = nlbs.addListener(id, "l", "set", "TCP", 1, Map.of());
        nlbs.close();
        closeables.add(new ServerSocket(port));

        nlbs = NetworkLoadBalancerFixture.live(storage, BASE_PORT, MAX_PORT);
        nlbs.service.restorePersistedListeners();

        Integer moved = nlbs.hostPort(id, "l");
        assertNotEquals(port, moved);
        assertEquals("a:x", ask(connect(moved), "x"));
    }

    @Test
    void aRestartMovesOnlyTheListenerWhoseHostPortIsTaken() throws Exception {
        String id = withBackends(Map.of(), new Echo("a"));
        Integer taken = nlbs.addListener(id, "one", "set", "TCP", 1, Map.of());
        Integer free = nlbs.addListener(id, "two", "set", "TCP", 2, Map.of());
        nlbs.close();
        closeables.add(new ServerSocket(taken));

        nlbs = NetworkLoadBalancerFixture.live(storage, BASE_PORT, MAX_PORT);
        nlbs.service.restorePersistedListeners();

        assertEquals(free, nlbs.hostPort(id, "two"));
        assertEquals("a:x", ask(connect(nlbs.hostPort(id, "one")), "x"));
        assertEquals("a:x", ask(connect(free), "x"));
    }

    @Test
    void aListenerServesAfterTrafficThatCameWhileItWasPublished() throws Exception {
        Echo backend = new Echo("a");
        DatagramSocket early = udpClient();
        Thread flood = Thread.ofVirtual().start(() -> {
            try {
                while (!Thread.currentThread().isInterrupted()) {
                    early.send(new DatagramPacket(new byte[1], 1, InetAddress.getLoopbackAddress(), BASE_PORT));
                }
            } catch (IOException closing) {
                assertTrue(early.isClosed() || Thread.currentThread().isInterrupted());
            }
        });

        String id = nlbs.create(Map.of(
                "backendSets", Map.of("set", Map.of("policy", "FIVE_TUPLE", "healthChecker", Map.of("protocol", "TCP"),
                        "backends", List.of(Map.of("ipAddress", "127.0.0.1", "port", backend.port())))),
                "listeners", Map.of("udp", Map.of("defaultBackendSetName", "set", "protocol", "UDP", "port", 53))));
        flood.interrupt();
        flood.join();

        assertEquals("a:x", ask(udpClient(), nlbs.hostPort(id, "udp"), "x"));
    }

    @Test
    void aFailedWriteLeavesTheTrafficAsItIsStored() throws Exception {
        AtomicBoolean full = new AtomicBoolean();
        nlbs.close();
        nlbs = NetworkLoadBalancerFixture.live(new InMemoryStorage<>() {
            @Override
            public void put(String key, StoredNetworkLoadBalancer value) {
                if (full.get()) {
                    throw new IllegalStateException("No space left on device");
                }
                super.put(key, value);
            }
        }, BASE_PORT, MAX_PORT);
        Echo backend = new Echo("a");
        String id = withBackends(Map.of(), backend);
        Integer port = nlbs.addListener(id, "l", "set", "TCP", 443, Map.of());
        full.set(true);

        assertThrows(IllegalStateException.class, () -> nlbs.service.delete(id, null));
        assertThrows(IllegalStateException.class,
                () -> nlbs.service.updateBackend(id, "set", "a", Map.of("isOffline", true), null));
        assertThrows(IllegalStateException.class, () -> nlbs.addListener(id, "more", "set", "TCP", 80, Map.of()));
        assertThrows(IllegalStateException.class, () -> nlbs.create(Map.of(
                "backendSets", Map.of("set", Map.of("policy", "FIVE_TUPLE", "healthChecker",
                        Map.of("protocol", "TCP"))),
                "listeners", Map.of("l", Map.of("defaultBackendSetName", "set", "protocol", "TCP", "port", 80)))));

        assertEquals("a:x", ask(connect(port), "x"));
        assertUnreachable(BASE_PORT + 1);
    }

    @Test
    void deletingAndResettingReleaseTheHostPorts() throws Exception {
        String id = withBackends(Map.of(), new Echo("a"));
        Integer port = nlbs.addListener(id, "l", "set", "TCP_AND_UDP", 443, Map.of());
        Socket connection = connect(port);
        assertTrue(works(connection));

        nlbs.service.delete(id, null);

        assertFalse(works(connection));
        assertUnreachable(port);
        String next = withBackends(Map.of(), new Echo("b"));
        assertEquals(port, nlbs.addListener(next, "l", "set", "TCP_AND_UDP", 443, Map.of()));

        nlbs.service.clear();

        assertUnreachable(port);
        assertTrue(storage.scan(key -> true).isEmpty());
        assertTrue(nlbs.ports.allocateIfFree(port).isPresent());
    }
}
