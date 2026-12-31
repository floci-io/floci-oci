package io.floci.oci.services.loadbalancer;

import com.sun.net.httpserver.HttpServer;
import io.floci.oci.testing.TestCompartments;
import io.floci.oci.testing.TestNetworks;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

/** Rule sets on the traffic of a listener, over raw sockets and against an in-process backend. Needs no Docker. */
@QuarkusTest
@TestProfile(LoadBalancerDataPlaneTest.LiveDataPlaneProfile.class)
class LoadBalancerRuleSetDataPlaneTest {

    private static final String API = "/20170115/loadBalancers";
    private static final Duration WAIT = Duration.ofSeconds(20);

    @Inject
    LoadBalancerDataPlane dataPlane;

    private HttpServer backend;
    private final AtomicInteger requests = new AtomicInteger();
    private volatile Map<String, List<String>> received = Map.of();
    private String loadBalancerId;

    @BeforeEach
    void createLoadBalancer() throws IOException {
        backend = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        backend.createContext("/", exchange -> {
            requests.incrementAndGet();
            Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            headers.putAll(exchange.getRequestHeaders());
            received = headers;
            exchange.getResponseHeaders().add("X-Powered-By", "origin");
            exchange.getResponseHeaders().add("X-Zone", "a");
            exchange.sendResponseHeaders(200, 2);
            exchange.getResponseBody().write("ok".getBytes(StandardCharsets.UTF_8));
            exchange.close();
        });
        backend.start();
        loadBalancerId = createLoadBalancer(backend.getAddress().getPort());
    }

    @AfterEach
    void stop() {
        backend.stop(0);
        given().when().delete(API + "/" + loadBalancerId).then().statusCode(204);
    }

    private static String createLoadBalancer(int backendPort) {
        String compartment = TestCompartments.create("lbRules");
        String workRequestId = given().contentType("application/json").body(Map.of(
                "compartmentId", compartment, "displayName", "rules", "shapeName", "flexible",
                "shapeDetails", Map.of("minimumBandwidthInMbps", 10, "maximumBandwidthInMbps", 10),
                "subnetIds", List.of(TestNetworks.create(compartment).subnetId()),
                "backendSets", Map.of("web", Map.of("policy", "ROUND_ROBIN", "healthChecker",
                        Map.of("protocol", "TCP"), "backends", List.of(Map.of("ipAddress", "127.0.0.1",
                                "port", backendPort)))),
                "ruleSets", Map.of("rules", Map.of("items", List.of())),
                "listeners", Map.of("http", Map.of("defaultBackendSetName", "web", "port", 80, "protocol", "HTTP",
                        "ruleSetNames", List.of("rules")))))
            .when().post(API)
            .then().statusCode(204).extract().header("opc-work-request-id");
        return given().when().get("/20170115/loadBalancerWorkRequests/" + workRequestId)
            .then().statusCode(200).extract().path("loadBalancerId");
    }

    private void rules(Object... rules) {
        given().contentType("application/json").body(Map.of("items", List.of(rules)))
            .when().put(API + "/" + loadBalancerId + "/ruleSets/rules").then().statusCode(204);
    }

    private Socket connect() {
        return await().atMost(WAIT).ignoreExceptionsInstanceOf(IOException.class).until(() -> {
            Socket socket = new Socket();
            socket.setSoTimeout(10_000);
            socket.connect(new InetSocketAddress("127.0.0.1", dataPlane.hostPort(loadBalancerId, "http").orElseThrow()),
                    2000);
            return socket;
        }, socket -> true);
    }

    private static String exchange(Socket socket, String requestLine, String... headers) throws IOException {
        socket.getOutputStream().write((requestLine + " HTTP/1.1\r\nHost: shop.example:8080\r\n"
                + String.join("", List.of(headers).stream().map(header -> header + "\r\n").toList()) + "\r\n")
                .getBytes(StandardCharsets.UTF_8));
        return head(socket.getInputStream());
    }

    private static String head(InputStream in) throws IOException {
        StringBuilder head = new StringBuilder();
        while (head.indexOf("\r\n\r\n") < 0) {
            int b = in.read();
            if (b < 0) {
                break;
            }
            head.append((char) b);
        }
        return head.toString();
    }

    private String send(String requestLine, String... headers) throws IOException {
        try (Socket socket = connect()) {
            return exchange(socket, requestLine, headers);
        }
    }

    private static Map<String, Object> redirect(String path, Map<String, Object> uri) {
        return Map.of("action", "REDIRECT", "redirectUri", uri, "responseCode", 301, "conditions",
                List.of(Map.of("attributeName", "PATH", "attributeValue", path, "operator", "PREFIX_MATCH")));
    }

    private static Map<String, Object> allow(String cidr) {
        return Map.of("action", "ALLOW", "conditions",
                List.of(Map.of("attributeName", "SOURCE_IP_ADDRESS", "attributeValue", cidr)));
    }

    @Test
    void aRedirectAnswersWithoutTheBackend() throws IOException {
        rules(redirect("/old", Map.of("protocol", "HTTPS", "port", 8443, "path", "/new{path}")));

        String head = send("GET /old/a%20b?x=1");

        assertTrue(head.startsWith("HTTP/1.1 301 "), head);
        assertTrue(head.toLowerCase().contains("location: https://shop.example:8443/new/old/a%20b?x=1\r\n"), head);
        assertEquals(0, requests.get());
        assertTrue(send("GET /other").startsWith("HTTP/1.1 200 "));
    }

    @Test
    void methodAndAccessRulesKeepRequestsFromTheBackend() throws IOException {
        rules(Map.of("action", "CONTROL_ACCESS_USING_HTTP_METHODS", "allowedMethods", List.of("GET")));
        String head = send("POST /", "Content-Length: 0");
        assertTrue(head.startsWith("HTTP/1.1 405 ") && head.toLowerCase().contains("allow: get\r\n"), head);

        rules(allow("10.0.0.0/8"));
        assertTrue(send("GET /").startsWith("HTTP/1.1 403 "));
        assertEquals(0, requests.get());

        rules(allow("10.0.0.0/8"), allow("127.0.0.0/8"));
        assertTrue(send("GET /").startsWith("HTTP/1.1 200 "));
    }

    @Test
    void headerRulesChangeWhatTheBackendAndTheClientGet() throws IOException {
        rules(Map.of("action", "ADD_HTTP_REQUEST_HEADER", "header", "WL-Proxy-SSL", "value", "true"),
                Map.of("action", "REMOVE_HTTP_REQUEST_HEADER", "header", "X-Debug"),
                Map.of("action", "REMOVE_HTTP_REQUEST_HEADER", "header", "X-Forwarded-For"),
                Map.of("action", "ADD_HTTP_REQUEST_HEADER", "header", "X-Forwarded-Proto", "value", "gopher"),
                Map.of("action", "REMOVE_HTTP_RESPONSE_HEADER", "header", "X-Powered-By"),
                Map.of("action", "EXTEND_HTTP_RESPONSE_HEADER_VALUE", "header", "X-Zone", "prefix", "zone-"),
                Map.of("action", "ADD_HTTP_RESPONSE_HEADER", "header", "Strict-Transport-Security",
                        "value", "max-age=60"));

        String head = send("GET /", "X-Debug: 1", "WL-Proxy-SSL: false").toLowerCase();

        assertEquals(List.of("true"), received.get("WL-Proxy-SSL"));
        assertNull(received.get("X-Debug"));
        assertEquals(List.of("127.0.0.1"), received.get("X-Forwarded-For"));
        assertEquals(List.of("http"), received.get("X-Forwarded-Proto"));
        assertFalse(head.contains("x-powered-by"), head);
        assertTrue(head.contains("x-zone: zone-a\r\n"), head);
        assertTrue(head.contains("strict-transport-security: max-age=60\r\n"), head);
    }

    @Test
    void aHeaderRuleMakesRoomForLargeHeadersOnTheSamePort() throws IOException {
        int port = dataPlane.hostPort(loadBalancerId, "http").orElseThrow();
        String large = "X-Large: " + "a".repeat(20_000);
        assertFalse(send("GET /", large).startsWith("HTTP/1.1 200 "));

        rules(Map.of("action", "HTTP_HEADER", "httpLargeHeaderSizeInKB", 32));

        await().atMost(WAIT).ignoreExceptionsInstanceOf(IOException.class)
                .until(() -> send("GET /", large).startsWith("HTTP/1.1 200 "));
        assertEquals(20_000, received.get("X-Large").getFirst().length());
        assertEquals(port, dataPlane.hostPort(loadBalancerId, "http").orElseThrow());
    }

    @Test
    void connectionsOverTheLimitOfAClientAreRefusedUntilOneCloses() throws IOException {
        rules(Map.of("action", "IP_BASED_MAX_CONNECTIONS", "defaultMaxConnections", 2));
        try (Socket first = connect(); Socket second = connect()) {
            assertTrue(exchange(first, "GET /").startsWith("HTTP/1.1 200 "));
            assertTrue(exchange(second, "GET /").startsWith("HTTP/1.1 200 "));
            try (Socket third = connect()) {
                assertTrue(exchange(third, "GET /").startsWith("HTTP/1.1 503 "));
                assertEquals(-1, third.getInputStream().read());
            }
        }
        await().atMost(WAIT).until(() -> send("GET /").startsWith("HTTP/1.1 200 "));
    }

    /** A connection leaves its HTTP handler when it becomes a WebSocket, and still has to be counted down. */
    @Test
    void aClosedWebSocketCountsNoMore() throws IOException {
        try (ServerSocket sockets = new ServerSocket(0)) {
            Thread.ofVirtual().start(() -> acceptWebSockets(sockets));
            Map<String, Object> webSocketBackend = new HashMap<>(Map.of("policy", "ROUND_ROBIN",
                    "healthChecker", Map.of("protocol", "TCP"),
                    "backends", List.of(Map.of("ipAddress", "127.0.0.1", "port", sockets.getLocalPort()))));
            given().contentType("application/json").body(webSocketBackend)
                .when().put(API + "/" + loadBalancerId + "/backendSets/web").then().statusCode(204);
            rules(Map.of("action", "IP_BASED_MAX_CONNECTIONS", "defaultMaxConnections", 1));
            for (int i = 0; i < 3; i++) {
                await().atMost(WAIT).until(() -> {
                    try (Socket socket = connect()) {
                        if (!exchange(socket, "GET /ws", "Connection: Upgrade", "Upgrade: websocket",
                                "Sec-WebSocket-Version: 13", "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==")
                                .startsWith("HTTP/1.1 101 ")) {
                            return false;
                        }
                        assertTrue(send("GET /").startsWith("HTTP/1.1 503 "), "the open WebSocket counts");
                        return true;
                    }
                });
            }
        }
    }

    private static void acceptWebSockets(ServerSocket sockets) {
        while (!sockets.isClosed()) {
            try {
                Socket socket = sockets.accept();
                Thread.ofVirtual().start(() -> {
                    try (socket) {
                        if (!head(socket.getInputStream()).isEmpty()) {
                            socket.getOutputStream().write(("HTTP/1.1 101 Switching Protocols\r\nConnection: Upgrade\r\n"
                                    + "Upgrade: websocket\r\nSec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=\r\n\r\n")
                                    .getBytes(StandardCharsets.UTF_8));
                            socket.getInputStream().read();
                        }
                    } catch (IOException ignored) {
                        return;
                    }
                });
            } catch (IOException ignored) {
                return;
            }
        }
    }
}
