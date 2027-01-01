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
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

/** Routing policies and path route sets on the traffic of an HTTP listener, against in-process backends. */
@QuarkusTest
@TestProfile(LoadBalancerDataPlaneTest.LiveDataPlaneProfile.class)
class LoadBalancerRoutingDataPlaneTest {

    private static final String API = "/20170115/loadBalancers";
    private static final Duration WAIT = Duration.ofSeconds(20);

    @Inject
    LoadBalancerDataPlane dataPlane;

    private HttpServer defaultBackend;
    private HttpServer apiBackendA;
    private HttpServer apiBackendB;
    private HttpServer staticBackend;
    private String loadBalancerId;

    @BeforeEach
    void createLoadBalancer() throws IOException {
        defaultBackend = startBackend("default");
        apiBackendA = startBackend("api-a");
        apiBackendB = startBackend("api-b");
        staticBackend = startBackend("static");
        loadBalancerId = createLoadBalancer(
                defaultBackend.getAddress().getPort(),
                apiBackendA.getAddress().getPort(),
                apiBackendB.getAddress().getPort(),
                staticBackend.getAddress().getPort());
    }

    @AfterEach
    void stop() {
        defaultBackend.stop(0);
        apiBackendA.stop(0);
        apiBackendB.stop(0);
        staticBackend.stop(0);
        given().when().delete(API + "/" + loadBalancerId).then().statusCode(204);
    }

    private static HttpServer startBackend(String label) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        byte[] body = label.getBytes(StandardCharsets.UTF_8);
        server.createContext("/", exchange -> {
            exchange.getResponseHeaders().add("X-Backend", label);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        return server;
    }

    private static String createLoadBalancer(int defaultPort, int apiPortA, int apiPortB, int staticPort) {
        String compartment = TestCompartments.create("lbRouting");
        Map<String, Object> tcpHealth = Map.of("protocol", "TCP");
        Map<String, Object> backendSets = Map.of(
                "web", Map.of("policy", "ROUND_ROBIN", "healthChecker", tcpHealth,
                        "backends", List.of(Map.of("ipAddress", "127.0.0.1", "port", defaultPort))),
                "api", Map.of("policy", "ROUND_ROBIN", "healthChecker", tcpHealth,
                        "lbCookieSessionPersistenceConfiguration", Map.of("cookieName", "API_ROUTE"),
                        "backends", List.of(
                                Map.of("ipAddress", "127.0.0.1", "port", apiPortA),
                                Map.of("ipAddress", "127.0.0.1", "port", apiPortB))),
                "assets", Map.of("policy", "ROUND_ROBIN", "healthChecker", tcpHealth,
                        "backends", List.of(Map.of("ipAddress", "127.0.0.1", "port", staticPort))));
        Map<String, Object> body = Map.of(
                "compartmentId", compartment, "displayName", "routing", "shapeName", "flexible",
                "shapeDetails", Map.of("minimumBandwidthInMbps", 10, "maximumBandwidthInMbps", 10),
                "subnetIds", List.of(TestNetworks.create(compartment).subnetId()),
                "backendSets", backendSets,
                "ruleSets", Map.of("rules", Map.of("items", List.of())),
                "pathRouteSets", Map.of("prs", Map.of("pathRoutes", List.of())),
                "listeners", Map.of("http", Map.of("defaultBackendSetName", "web", "port", 80, "protocol", "HTTP",
                        "ruleSetNames", List.of("rules"), "pathRouteSetName", "prs")));
        String workRequestId = given().contentType("application/json").body(body)
            .when().post(API)
            .then().statusCode(204).extract().header("opc-work-request-id");
        String id = given().when().get("/20170115/loadBalancerWorkRequests/" + workRequestId)
            .then().statusCode(200).extract().path("loadBalancerId");
        given().contentType("application/json")
            .body(Map.of("name", "rp", "conditionLanguageVersion", "V1", "rules", List.of()))
            .when().post(API + "/" + id + "/routingPolicies").then().statusCode(204);
        given().contentType("application/json").body(Map.of("defaultBackendSetName", "web", "port", 80,
                "protocol", "HTTP", "ruleSetNames", List.of("rules"), "routingPolicyName", "rp",
                "pathRouteSetName", "prs"))
            .when().put(API + "/" + id + "/listeners/http").then().statusCode(204);
        return id;
    }

    private void routingRules(Object... rules) {
        given().contentType("application/json").body(Map.of("conditionLanguageVersion", "V1", "rules", List.of(rules)))
            .when().put(API + "/" + loadBalancerId + "/routingPolicies/rp").then().statusCode(204);
    }

    private void pathRoutes(Object... routes) {
        given().contentType("application/json").body(Map.of("pathRoutes", List.of(routes)))
            .when().put(API + "/" + loadBalancerId + "/pathRouteSets/prs").then().statusCode(204);
    }

    private void ruleSetItems(Object... items) {
        given().contentType("application/json").body(Map.of("items", List.of(items)))
            .when().put(API + "/" + loadBalancerId + "/ruleSets/rules").then().statusCode(204);
    }

    private static Map<String, Object> routingRule(String name, String condition, String backendSetName) {
        return Map.of("name", name, "condition", condition, "actions",
                List.of(Map.of("name", "FORWARD_TO_BACKENDSET", "backendSetName", backendSetName)));
    }

    private static Map<String, Object> pathRoute(String path, String matchType, String backendSetName) {
        return Map.of("path", path, "pathMatchType", Map.of("matchType", matchType),
                "backendSetName", backendSetName);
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
        socket.getOutputStream().write((requestLine + " HTTP/1.1\r\nHost: shop.example:8080\r\nConnection: close\r\n"
                + String.join("", List.of(headers).stream().map(header -> header + "\r\n").toList()) + "\r\n")
                .getBytes(StandardCharsets.UTF_8));
        return new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    }

    private String send(String requestLine, String... headers) throws IOException {
        try (Socket socket = connect()) {
            return exchange(socket, requestLine, headers);
        }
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

    private static String backendHeader(String response) {
        for (String line : response.split("\r\n")) {
            if (line.toLowerCase().startsWith("x-backend:")) {
                return line.substring("x-backend:".length()).trim();
            }
        }
        return "";
    }

    private static String routeCookie(String response) {
        for (String line : response.split("\r\n")) {
            if (line.toLowerCase().startsWith("set-cookie:")) {
                String cookie = line.substring("set-cookie:".length()).trim();
                int semi = cookie.indexOf(';');
                return semi < 0 ? cookie : cookie.substring(0, semi);
            }
        }
        return null;
    }

    @Test
    void requestsRouteByPolicyThenPathRouteSetThenDefaultWithoutRestart() throws IOException {
        int port = dataPlane.hostPort(loadBalancerId, "http").orElseThrow();

        routingRules(
                routingRule("headerRule", "http.request.headers[(i 'X-Target')] eq 'api'", "api"),
                routingRule("queryRule", "http.request.url.query['kind'] eq (i 'asset')", "assets"));
        pathRoutes(
                pathRoute("/assets/exact", "EXACT_MATCH", "api"),
                pathRoute("/assets", "PREFIX_MATCH", "assets"));

        assertTrue(backendHeader(send("GET /anything", "X-Target: api")).startsWith("api-"));
        assertEquals("static", backendHeader(send("GET /other?kind=ASSET")));
        assertTrue(backendHeader(send("GET /ASSETS/EXACT")).startsWith("api-"));
        assertEquals("static", backendHeader(send("GET /Assets/logo.png")));
        assertEquals("default", backendHeader(send("GET /home")));

        routingRules(routingRule("allAssets", "http.request.url.path sw '/home'", "assets"));
        assertEquals("static", backendHeader(send("GET /home")));
        assertEquals(port, dataPlane.hostPort(loadBalancerId, "http").orElseThrow());
    }

    @Test
    void ruleSetRulesRunBeforeRoutingPolicies() throws IOException {
        routingRules(routingRule("toApi", "http.request.url.path sw '/old'", "api"));
        ruleSetItems(Map.of("action", "REDIRECT", "responseCode", 301,
                "conditions", List.of(Map.of("attributeName", "PATH", "attributeValue", "/old",
                        "operator", "PREFIX_MATCH")),
                "redirectUri", Map.of("path", "/new")));

        String response = send("GET /old/page");
        assertTrue(response.startsWith("HTTP/1.1 301 "), response);
        assertTrue(response.toLowerCase().contains("location: http://shop.example:8080/new\r\n"), response);
    }

    @Test
    void sessionCookiesStickOnARoutedBackendSet() throws IOException {
        routingRules(routingRule("toApi", "http.request.url.path sw '/api'", "api"));

        String first = send("GET /api/items");
        String firstBackend = backendHeader(first);
        String cookie = routeCookie(first);
        assertNotNull(cookie, first);
        assertTrue(cookie.startsWith("API_ROUTE="), cookie);

        for (int i = 0; i < 6; i++) {
            assertEquals(firstBackend, backendHeader(send("GET /api/items", "Cookie: " + cookie)));
        }
    }

    @Test
    void webSocketOnARoutedSetStaysOpenUntilItsRouteChanges() throws IOException {
        try (ServerSocket wsBackend = new ServerSocket(0)) {
            Thread.ofVirtual().start(() -> acceptWebSockets(wsBackend));
            given().contentType("application/json").body(Map.of("name", "ws", "policy", "ROUND_ROBIN",
                    "healthChecker", Map.of("protocol", "TCP"),
                    "backends", List.of(Map.of("ipAddress", "127.0.0.1", "port", wsBackend.getLocalPort()))))
                .when().post(API + "/" + loadBalancerId + "/backendSets").then().statusCode(204);
            routingRules(routingRule("wsRule", "http.request.url.path sw '/ws'", "ws"));

            try (Socket socket = connect()) {
                socket.getOutputStream().write(("GET /ws/chat HTTP/1.1\r\nHost: shop.example:8080\r\n"
                        + "Connection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Version: 13\r\n"
                        + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                String upgrade = head(socket.getInputStream());
                assertTrue(upgrade.startsWith("HTTP/1.1 101 "), upgrade);

                routingRules(
                        routingRule("wsRule", "http.request.url.path sw '/ws'", "ws"),
                        routingRule("otherRule", "http.request.url.path sw '/api'", "api"));
                socket.getOutputStream().write("ping".getBytes(StandardCharsets.UTF_8));
                byte[] echo = new byte[4];
                assertEquals(4, socket.getInputStream().readNBytes(echo, 0, 4));
                assertEquals("ping", new String(echo, StandardCharsets.UTF_8));

                routingRules(routingRule("wsRule", "http.request.url.path sw '/ws'", "web"));
                assertEquals(-1, socket.getInputStream().read());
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
                            socket.getOutputStream().write(("HTTP/1.1 101 Switching Protocols\r\n"
                                    + "Connection: Upgrade\r\nUpgrade: websocket\r\n"
                                    + "Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=\r\n\r\n")
                                    .getBytes(StandardCharsets.UTF_8));
                            socket.getInputStream().transferTo(socket.getOutputStream());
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
