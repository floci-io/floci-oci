package io.floci.oci.services.loadbalancer;

import com.sun.net.httpserver.HttpServer;
import io.floci.oci.core.tls.CertificateGenerator.GeneratedCertificate;
import io.floci.oci.testing.TestCompartments;
import io.floci.oci.testing.TestNetworks;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Listeners with an SSL configuration, reached by clients that verify the certificate. The backend answers with
 * the request headers it got, in plain text. Needs no Docker.
 */
@QuarkusTest
@TestProfile(LoadBalancerDataPlaneTest.LiveDataPlaneProfile.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LoadBalancerTlsDataPlaneTest {

    private static final String API = "/20170115";
    private static final Duration WAIT = Duration.ofSeconds(20);

    @Inject
    LoadBalancerDataPlane dataPlane;

    private GeneratedCertificate authority;
    private GeneratedCertificate server;
    private HttpServer backend;
    private String compartment;
    private TestNetworks.Network network;

    @BeforeAll
    void startBackend() throws IOException {
        authority = LoadBalancerTestCertificates.authority("lb-ca");
        server = LoadBalancerTestCertificates.issue("lb-server", authority);
        backend = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        backend.createContext("/", exchange -> {
            StringBuilder headers = new StringBuilder(exchange.getProtocol()).append('\n');
            exchange.getRequestHeaders().forEach((name, values) ->
                    values.forEach(value -> headers.append(name).append(": ").append(value).append('\n')));
            exchange.getRequestBody().transferTo(OutputStream.nullOutputStream());
            exchange.getResponseHeaders().add("X-Backend", "a");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(headers.toString().getBytes(StandardCharsets.UTF_8));
            }
        });
        backend.start();
    }

    @BeforeEach
    void createNetwork() {
        if (compartment == null) {
            compartment = TestCompartments.create("lbTls");
            network = TestNetworks.create(compartment);
        }
    }

    @AfterAll
    void stopBackend() {
        backend.stop(0);
    }

    private static Map<String, Object> listener(String protocol, Map<String, Object> ssl) {
        Map<String, Object> listener = new HashMap<>();
        listener.put("defaultBackendSetName", "web");
        listener.put("port", 443);
        listener.put("protocol", protocol);
        if (ssl != null) {
            listener.put("sslConfiguration", ssl);
        }
        return listener;
    }

    /** A load balancer whose listener {@code tls} uses certificate {@code cert}, itself verified by the CA of the test. */
    private String create(int backendPort, Map<String, Object> listener) {
        Map<String, Object> details = new HashMap<>();
        details.put("compartmentId", compartment);
        details.put("displayName", "lb-tls");
        details.put("shapeName", "100Mbps");
        details.put("subnetIds", List.of(network.subnetId()));
        details.put("certificates", Map.of("cert", LoadBalancerTestCertificates.bundle("cert", server,
                authority.certificatePem())));
        details.put("backendSets", Map.of("web", Map.of("policy", "ROUND_ROBIN",
                "healthChecker", Map.of("protocol", "TCP"),
                "backends", List.of(Map.of("ipAddress", "127.0.0.1", "port", backendPort)))));
        details.put("listeners", Map.of("tls", listener));
        String workRequestId = given().contentType("application/json").body(details)
            .when().post(API + "/loadBalancers")
            .then().statusCode(204).extract().header("opc-work-request-id");
        String id = given().when().get(API + "/loadBalancerWorkRequests/" + workRequestId)
            .then().statusCode(200).extract().path("loadBalancerId");
        awaitListening(id);
        return id;
    }

    private String create(Map<String, Object> listener) {
        return create(backend.getAddress().getPort(), listener);
    }

    private static void mutate(String method, String path, Object body) {
        given().contentType("application/json").body(body)
            .when().request(method, API + "/loadBalancers/" + path)
            .then().statusCode(204);
    }

    private static void delete(String id) {
        given().when().delete(API + "/loadBalancers/" + id).then().statusCode(204);
    }

    private int port(String id) {
        return dataPlane.hostPort(id, "tls").orElseThrow();
    }

    private void awaitListening(String id) {
        await().atMost(WAIT).until(() -> {
            try (Socket ignored = new Socket(InetAddress.getLoopbackAddress(), port(id))) {
                return true;
            } catch (IOException e) {
                return false;
            }
        });
    }

    private HttpResponse<String> get(SSLContext context, HttpClient.Version version, String id, String... headers)
            throws Exception {
        try (HttpClient client = HttpClient.newBuilder().version(version).sslContext(context).build()) {
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("https://localhost:" + port(id) + "/"))
                    .timeout(Duration.ofSeconds(10));
            if (headers.length > 0) {
                request.headers(headers);
            }
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    private HttpResponse<String> get(SSLContext context, String id) throws Exception {
        return get(context, HttpClient.Version.HTTP_1_1, id);
    }

    private SSLContext trusting() throws Exception {
        return LoadBalancerTestCertificates.clientContext(authority, null);
    }

    private static String subject(HttpResponse<String> response) throws Exception {
        return ((X509Certificate) response.sslSession().orElseThrow().getPeerCertificates()[0])
                .getSubjectX500Principal().getName();
    }

    @Test
    void anHttpListenerTerminatesTls() throws Exception {
        String id = create(listener("HTTP", Map.of("certificateName", "cert")));

        HttpResponse<String> response = get(trusting(), id);

        assertEquals(200, response.statusCode());
        assertEquals("a", response.headers().firstValue("X-Backend").orElseThrow());
        assertEquals("CN=lb-server", subject(response));
        assertEquals("TLSv1.2", response.sslSession().orElseThrow().getProtocol());
        String seen = response.body().toLowerCase();
        assertTrue(seen.contains("x-forwarded-proto: https\n"), seen);
        assertTrue(seen.contains("x-forwarded-port: 443\n"), seen);
        try (Socket plain = new Socket(InetAddress.getLoopbackAddress(), port(id))) {
            plain.setSoTimeout(5000);
            plain.getOutputStream().write("GET / HTTP/1.1\r\nHost: a\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            assertFalse(new String(plain.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1)
                    .startsWith("HTTP/"), "the listener no longer speaks plain text");
        }
        delete(id);
    }

    @Test
    void anUpdateSwapsTheCertificateAndTurnsTlsOff() throws Exception {
        String id = create(listener("HTTP", Map.of("certificateName", "cert")));
        int port = port(id);
        mutate("POST", id + "/certificates", LoadBalancerTestCertificates.bundle("next",
                LoadBalancerTestCertificates.issue("lb-next", authority), null));

        mutate("PUT", id + "/listeners/tls", listener("HTTP", Map.of("certificateName", "next")));
        await().atMost(WAIT).ignoreExceptionsInstanceOf(IOException.class)
                .until(() -> "CN=lb-next".equals(subject(get(trusting(), id))));
        mutate("DELETE", id + "/certificates/cert", Map.of());

        mutate("PUT", id + "/listeners/tls", listener("HTTP", null));
        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/")).build();
            String seen = await().atMost(WAIT).ignoreExceptionsInstanceOf(IOException.class)
                    .until(() -> client.send(request, HttpResponse.BodyHandlers.ofString()).body(), body -> true);
            assertTrue(seen.toLowerCase().contains("x-forwarded-proto: http\n"), seen);
        }
        assertEquals(port, port(id), "the listener keeps its host port");
        delete(id);
    }

    @Test
    void onlyTheProtocolsAndCiphersOfTheListenerAreServed() throws Exception {
        String id = create(listener("HTTP", Map.of("certificateName", "cert", "protocols", List.of("TLSv1.3"),
                "cipherSuiteName", "oci-tls-13-ssl-cipher-suite-v3")));

        HttpResponse<String> response = get(trusting(), id);
        assertEquals("TLSv1.3", response.sslSession().orElseThrow().getProtocol());
        assertEquals("TLS_CHACHA20_POLY1305_SHA256", response.sslSession().orElseThrow().getCipherSuite(),
                "the order of the suite wins over the order of the client");
        try (SSLSocket socket = (SSLSocket) trusting().getSocketFactory().createSocket("localhost", port(id))) {
            socket.setSoTimeout(5000);
            socket.setEnabledProtocols(new String[]{"TLSv1.2"});
            assertThrows(SSLException.class, socket::startHandshake);
        }
        delete(id);
    }

    @Test
    void anHttp2ListenerNegotiatesHttp2AndProxiesHttp11() throws Exception {
        String id = create(listener("HTTP2", Map.of("certificateName", "cert",
                "cipherSuiteName", "oci-default-http2-ssl-cipher-suite-v1")));

        HttpResponse<String> response = get(trusting(), HttpClient.Version.HTTP_2, id, "Cookie", "a=1",
                "Cookie", "b=2");

        assertEquals(200, response.statusCode());
        assertEquals(HttpClient.Version.HTTP_2, response.version());
        String seen = response.body().toLowerCase();
        assertTrue(seen.startsWith("http/1.1\n"), seen);
        assertTrue(seen.contains("\nhost: localhost:" + port(id) + "\n"), seen);
        assertTrue(seen.contains("x-forwarded-host: localhost:" + port(id) + "\n"), seen);
        assertTrue(seen.contains("cookie: a=1; b=2\n"), seen);
        assertEquals(HttpClient.Version.HTTP_1_1, get(trusting(), id).version(), "HTTP/1.1 clients still work");
        mutate("PUT", id + "/listeners/tls", listener("HTTP", Map.of("certificateName", "cert")));
        await().atMost(WAIT).ignoreExceptionsInstanceOf(IOException.class).until(() ->
                get(trusting(), HttpClient.Version.HTTP_2, id).version() == HttpClient.Version.HTTP_1_1);
        delete(id);
    }

    @Test
    void aTcpListenerRelaysWhatItDecrypts() throws Exception {
        try (ServerSocket echo = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            Thread worker = new Thread(() -> echoLoop(echo), "lb-tls-echo");
            worker.setDaemon(true);
            worker.start();
            String id = create(echo.getLocalPort(), listener("TCP", Map.of("certificateName", "cert")));

            try (SSLSocket socket = (SSLSocket) trusting().getSocketFactory().createSocket("localhost", port(id))) {
                socket.setSoTimeout(5000);
                socket.getOutputStream().write("ping".getBytes(StandardCharsets.US_ASCII));
                assertEquals("ping", new String(socket.getInputStream().readNBytes(4), StandardCharsets.US_ASCII));
            }
            delete(id);
        }
    }

    private static void echoLoop(ServerSocket server) {
        while (!server.isClosed()) {
            try (Socket socket = server.accept(); InputStream in = socket.getInputStream();
                 OutputStream out = socket.getOutputStream()) {
                in.transferTo(out);
            } catch (IOException ignored) {
                Thread.onSpinWait();
            }
        }
    }

    @Test
    void peerVerificationTakesOnlyCertificatesOfTheCaWithinTheDepth() throws Exception {
        Map<String, Object> verifying = Map.of("certificateName", "cert", "verifyPeerCertificate", true,
                "verifyDepth", 1);
        String id = create(listener("HTTP", verifying));
        GeneratedCertificate other = LoadBalancerTestCertificates.authority("other-ca");
        SSLContext known = LoadBalancerTestCertificates.clientContext(authority,
                LoadBalancerTestCertificates.issue("client", authority));
        SSLContext unknown = LoadBalancerTestCertificates.clientContext(authority,
                LoadBalancerTestCertificates.issue("client", other));

        assertEquals(200, get(known, id).statusCode());
        assertThrows(IOException.class, () -> get(trusting(), id), "no client certificate");
        assertThrows(IOException.class, () -> get(unknown, id), "a client certificate of another CA");

        mutate("PUT", id + "/listeners/tls", listener("HTTP", Map.of("certificateName", "cert",
                "verifyPeerCertificate", true, "verifyDepth", 0)));
        awaitListening(id);
        assertThrows(IOException.class, () -> get(known, id), "the chain is longer than verifyDepth");
        delete(id);
    }
}
