package io.floci.oci.services.networkloadbalancer;

import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import io.floci.oci.core.common.BouncyCastleInitializer;
import io.floci.oci.core.tls.CertificateGenerator;
import io.floci.oci.core.tls.CertificateGenerator.GeneratedCertificate;
import io.floci.oci.core.tls.KeyAlgorithm;
import io.floci.oci.core.tls.PemMaterial;
import io.floci.oci.services.networkloadbalancer.model.StoredNlbHealthChecker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NetworkLoadBalancerProbeTest {

    private static final int TIMEOUT_MILLIS = 2000;

    private final NetworkLoadBalancerProbe probe = new NetworkLoadBalancerProbe();
    private final List<AutoCloseable> servers = new ArrayList<>();

    @BeforeEach
    void setUp() {
        servers.add(probe::close);
    }

    @AfterEach
    void stopServers() throws Exception {
        for (AutoCloseable server : servers) {
            server.close();
        }
    }

    private static StoredNlbHealthChecker checker(String protocol, String urlPath, String regex, Integer returnCode,
                                                  String request, String response) {
        return new StoredNlbHealthChecker(protocol, 0, 3, TIMEOUT_MILLIS, 10_000, urlPath, regex, returnCode,
                base64(request), base64(response), null);
    }

    private static StoredNlbHealthChecker dns(String transport, String... rcodes) {
        return new StoredNlbHealthChecker("DNS", 0, 3, TIMEOUT_MILLIS, 10_000, null, null, null, null, null,
                new StoredNlbHealthChecker.Dns("www.example.com.", transport, "IN", "AAAA", List.of(rcodes)));
    }

    private static String base64(String text) {
        return text == null ? null : Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }

    private String check(int port, StoredNlbHealthChecker checker) throws InterruptedException {
        return probe.check(() -> new InetSocketAddress(InetAddress.getLoopbackAddress(), port), checker);
    }

    private int http(HttpServer server) {
        server.createContext("/health", exchange -> {
            byte[] body = "Status:OK:42".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        servers.add(() -> server.stop(0));
        return server.getAddress().getPort();
    }

    private static SSLContext selfSigned(String host) throws Exception {
        new BouncyCastleInitializer();
        GeneratedCertificate certificate = new CertificateGenerator().generateSelfSignedCertificate(host, List.of(),
                KeyAlgorithm.EC_prime256v1);
        KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
        store.load(null, null);
        store.setKeyEntry("server", PemMaterial.privateKey(certificate.privateKeyPem(), null), new char[0],
                PemMaterial.certificates(certificate.certificatePem()).toArray(X509Certificate[]::new));
        KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(store, new char[0]);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(keys.getKeyManagers(), null, null);
        return context;
    }

    /** Answers each connection with what {@code answer} makes of the first bytes it reads. */
    private int tcp(UnaryOperator<byte[]> answer) throws IOException {
        ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        servers.add(server);
        Thread.ofVirtual().start(() -> {
            while (!server.isClosed()) {
                try (Socket client = server.accept()) {
                    byte[] buffer = new byte[2048];
                    int read = client.getInputStream().read(buffer);
                    if (read > 0) {
                        client.getOutputStream().write(answer.apply(Arrays.copyOf(buffer, read)));
                    }
                } catch (IOException closing) {
                    assertTrue(server.isClosed() || closing.getMessage() != null);
                }
            }
        });
        return server.getLocalPort();
    }

    private int udp(UnaryOperator<byte[]> answer) throws IOException {
        DatagramSocket server = new DatagramSocket(0, InetAddress.getLoopbackAddress());
        servers.add(server);
        Thread.ofVirtual().start(() -> {
            while (!server.isClosed()) {
                try {
                    DatagramPacket packet = new DatagramPacket(new byte[2048], 2048);
                    server.receive(packet);
                    byte[] sent = answer.apply(Arrays.copyOf(packet.getData(), packet.getLength()));
                    if (sent != null) {
                        server.send(new DatagramPacket(sent, sent.length, packet.getSocketAddress()));
                    }
                } catch (IOException closing) {
                    assertTrue(server.isClosed());
                }
            }
        });
        return server.getLocalPort();
    }

    private static int closedPort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    @Test
    void anHttpCheckLooksAtTheStatusAndTheBody() throws Exception {
        int port = http(HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0));

        assertEquals("OK", check(port, checker("HTTP", "/health", null, 200, null, null)));
        assertEquals("OK", check(port, checker("HTTP", "/health", "Status:OK:.*", 200, null, null)));
        assertEquals("HEALTH_PAYLOAD_MISMATCH", check(port, checker("HTTP", "/health", "DOWN", 200, null, null)));
        assertEquals("INVALID_STATUS_CODE", check(port, checker("HTTP", "/missing", null, 200, null, null)));
        assertEquals("OK", check(port, checker("HTTP", "/missing", null, 404, null, null)));
        assertEquals("CONNECT_FAILED", check(closedPort(), checker("HTTP", "/health", null, 200, null, null)));
    }

    @Test
    void anHttpsCheckAcceptsAnyCertificate() throws Exception {
        HttpsServer server = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(selfSigned("backend.example.com")));
        int port = http(server);

        assertEquals("OK", check(port, checker("HTTPS", "/health", null, 200, null, null)));
        assertEquals("CONNECT_FAILED", check(tcp(bytes -> new byte[] {1, 2, 3}),
                checker("HTTPS", "/health", null, 200, null, null)));
    }

    @Test
    void aTcpCheckWithoutDataNeedsOnlyAConnection() throws Exception {
        assertEquals("OK", check(tcp(UnaryOperator.identity()), checker("TCP", null, null, null, null, null)));
        assertEquals("CONNECT_FAILED", check(closedPort(), checker("TCP", null, null, null, null, null)));
    }

    @Test
    void aTcpCheckComparesTheAnswer() throws Exception {
        int port = tcp(UnaryOperator.identity());

        assertEquals("OK", check(port, checker("TCP", null, null, null, "ping", "ping")));
        assertEquals("HEALTH_PAYLOAD_MISMATCH", check(port, checker("TCP", null, null, null, "ping", "pong")));
    }

    @Test
    void aUdpCheckComparesTheAnswer() throws Exception {
        int port = udp(bytes -> "pong".getBytes(StandardCharsets.UTF_8));

        assertEquals("OK", check(port, checker("UDP", null, null, null, "ping", "pong")));
        assertEquals("HEALTH_PAYLOAD_MISMATCH", check(port, checker("UDP", null, null, null, "ping", "pon")));
    }

    @Test
    void aBackendThatDoesNotAnswerTimesOut() throws Exception {
        assertEquals("TIMED_OUT", check(udp(bytes -> null), checker("UDP", null, null, null, "ping", "pong")));
        int silent = tcp(bytes -> {
            try {
                Thread.sleep(TIMEOUT_MILLIS * 2);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return bytes;
        });
        assertEquals("TIMED_OUT", check(silent, checker("HTTP", "/", null, 200, null, null)));
    }

    @Test
    void aDnsCheckAcceptsTheConfiguredResponseCodes() throws Exception {
        int port = udp(query -> {
            byte[] question = Arrays.copyOfRange(query, 12, query.length);
            assertArrayEquals(new byte[] {3, 'w', 'w', 'w', 7, 'e', 'x', 'a', 'm', 'p', 'l', 'e', 3, 'c', 'o', 'm', 0,
                    0, 28, 0, 1}, question);
            return answer(query, 3);
        });

        assertEquals("OK", check(port, dns("UDP", "NOERROR", "NXDOMAIN")));
        assertEquals("HEALTH_PAYLOAD_MISMATCH", check(port, dns("UDP", "NOERROR")));
        int tcp = tcp(query -> {
            byte[] message = Arrays.copyOf(query, query.length);
            byte[] answered = answer(Arrays.copyOfRange(query, 2, query.length), 0);
            System.arraycopy(answered, 0, message, 2, answered.length);
            return message;
        });
        assertEquals("OK", check(tcp, dns("TCP", "NOERROR")));
    }

    @Test
    void aDnsAnswerThatEndsEarlyDoesNotCount() throws Exception {
        int port = tcp(query -> {
            byte[] answered = answer(Arrays.copyOfRange(query, 2, query.length), 0);
            byte[] cut = Arrays.copyOf(query, 2 + 12);
            System.arraycopy(answered, 0, cut, 2, 12);
            return cut;
        });

        assertEquals("HEALTH_PAYLOAD_MISMATCH", check(port, dns("TCP", "NOERROR")));
    }

    @Test
    void aMatchStopsWithTheCheck() {
        Thread.currentThread().interrupt();
        try {
            assertThrows(CancellationException.class, () -> NetworkLoadBalancerProbe.matches("(x+x+)+y", "x".repeat(64)));
        } finally {
            assertTrue(Thread.interrupted());
        }
    }

    @Test
    void aDnsAnswerToAnotherQueryDoesNotCount() throws Exception {
        int port = udp(query -> {
            byte[] other = answer(query, 0);
            other[0]++;
            return other;
        });

        assertEquals("HEALTH_PAYLOAD_MISMATCH", check(port, dns("UDP", "NOERROR")));
    }

    private static byte[] answer(byte[] query, int rcode) {
        byte[] answer = Arrays.copyOf(query, query.length);
        answer[2] |= (byte) 0x80;
        answer[3] = (byte) (0x80 | rcode);
        return answer;
    }
}
