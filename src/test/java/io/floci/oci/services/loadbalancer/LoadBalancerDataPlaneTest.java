package io.floci.oci.services.loadbalancer;

import com.sun.net.httpserver.HttpServer;
import io.floci.oci.testing.TestCompartments;
import io.floci.oci.testing.TestNetworks;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The data plane with {@code mock=false}, against in-process backends: an HTTP listener forwards
 * by round robin, a TCP listener relays bytes, an offline backend is skipped and health turns OK
 * and then CRITICAL once a backend stops. Needs no Docker.
 */
@QuarkusTest
@TestProfile(LoadBalancerDataPlaneTest.LiveDataPlaneProfile.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class LoadBalancerDataPlaneTest {

    private static final String API = "/20170115";
    private static final Duration WAIT = Duration.ofSeconds(20);

    public static class LiveDataPlaneProfile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci-oci.services.loadbalancer.mock", "false");
        }
    }

    @Inject
    LoadBalancerDataPlane dataPlane;

    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private final Map<String, String> forwardedFor = new ConcurrentHashMap<>();
    private HttpServer backendA;
    private HttpServer backendB;
    private ServerSocket echo;
    private String compartment;
    private TestNetworks.Network network;
    private String loadBalancerId;
    private int httpPort;

    @BeforeAll
    void startBackends() throws IOException {
        backendA = backend("a");
        backendB = backend("b");
        echo = new ServerSocket(0);
        Thread echoThread = new Thread(this::echoLoop, "lb-test-echo");
        echoThread.setDaemon(true);
        echoThread.start();
    }

    @BeforeEach
    void createNetwork() {
        if (compartment == null) {
            compartment = TestCompartments.create("lbData");
            network = TestNetworks.create(compartment);
        }
    }

    @AfterAll
    void stopBackends() throws IOException {
        backendA.stop(0);
        backendB.stop(0);
        echo.close();
    }

    private HttpServer backend(String name) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String forwarded = exchange.getRequestHeaders().getFirst("X-Forwarded-For");
            if (forwarded != null) {
                forwardedFor.put(name, forwarded);
            }
            byte[] body = (exchange.getRequestURI().getPath().equals("/health") ? "healthy" : name)
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("X-Backend", name);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        return server;
    }

    private void echoLoop() {
        while (!echo.isClosed()) {
            try {
                Socket socket = echo.accept();
                Thread worker = new Thread(() -> {
                    try (socket; InputStream in = socket.getInputStream(); OutputStream out = socket.getOutputStream()) {
                        in.transferTo(out);
                    } catch (IOException ignored) {
                        // The test closed its side first; nothing to relay any more.
                    }
                }, "lb-test-echo-conn");
                worker.setDaemon(true);
                worker.start();
            } catch (IOException ignored) {
                // The server socket was closed in @AfterAll: the loop ends.
            }
        }
    }

    private static Map<String, Object> backendDetails(int port) {
        return Map.of("ipAddress", "127.0.0.1", "port", port);
    }

    private static Map<String, Object> fastChecker(String protocol) {
        Map<String, Object> checker = new HashMap<>();
        checker.put("protocol", protocol);
        checker.put("retries", 1);
        checker.put("intervalInMillis", 200);
        checker.put("timeoutInMillis", 1000);
        if ("HTTP".equals(protocol)) {
            checker.put("urlPath", "/health");
            checker.put("responseBodyRegex", "healthy");
        }
        return checker;
    }

    private static void mutate(String method, String path, Object body) {
        given().urlEncodingEnabled(false).contentType("application/json").body(body)
            .when().request(method, API + path)
            .then().statusCode(204);
    }

    private String get(int port) throws Exception {
        HttpResponse<String> response = client.send(HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + port + "/hello")).timeout(Duration.ofSeconds(5)).build(),
                HttpResponse.BodyHandlers.ofString());
        return response.statusCode() + ":" + response.body();
    }

    private String backendStatus(String backendSet, int port) {
        return given().urlEncodingEnabled(false).when()
            .get(API + "/loadBalancers/" + loadBalancerId + "/backendSets/" + backendSet + "/backends/127.0.0.1%3A"
                    + port + "/health")
            .then().statusCode(200).extract().path("status");
    }

    @Test
    @Order(1)
    void httpListenerForwardsByRoundRobin() throws Exception {
        Map<String, Object> details = new HashMap<>();
        details.put("compartmentId", compartment);
        details.put("displayName", "lb-data");
        details.put("shapeName", "flexible");
        details.put("shapeDetails", Map.of("minimumBandwidthInMbps", 10, "maximumBandwidthInMbps", 10));
        details.put("subnetIds", List.of(network.subnetId()));
        details.put("backendSets", Map.of("web", Map.of("policy", "ROUND_ROBIN",
                "healthChecker", fastChecker("HTTP"),
                "backends", List.of(backendDetails(backendA.getAddress().getPort()),
                        backendDetails(backendB.getAddress().getPort())))));
        details.put("listeners", Map.of("http", Map.of("defaultBackendSetName", "web", "port", 80,
                "protocol", "HTTP")));
        String workRequestId = given().contentType("application/json").body(details)
            .when().post(API + "/loadBalancers")
            .then().statusCode(204).extract().header("opc-work-request-id");
        loadBalancerId = given().when().get(API + "/loadBalancerWorkRequests/" + workRequestId)
            .then().statusCode(200).extract().path("loadBalancerId");
        httpPort = dataPlane.hostPort(loadBalancerId, "http").orElseThrow();

        await().atMost(WAIT).until(() -> {
            try {
                return get(httpPort).startsWith("200:");
            } catch (IOException e) {
                return false;
            }
        });
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < 6; i++) {
            seen.add(get(httpPort));
        }
        assertEquals(Set.of("200:a", "200:b"), seen);
        assertEquals("127.0.0.1", forwardedFor.get("a"));

        given().when().get(API + "/loadBalancers/" + loadBalancerId)
            .then().statusCode(200)
                .body("listeners.http.port", equalTo(80))
                .body("listeners.http", not(hasKey("hostPort")));
    }

    @Test
    @Order(2)
    void healthReadsOkOnceTheChecksPass() {
        int portA = backendA.getAddress().getPort();
        await().atMost(WAIT).until(() -> "OK".equals(backendStatus("web", portA)));
        given().urlEncodingEnabled(false).when()
            .get(API + "/loadBalancers/" + loadBalancerId + "/backendSets/web/backends/127.0.0.1%3A" + portA + "/health")
            .then().statusCode(200)
                .body("healthCheckResults[0].healthCheckStatus", equalTo("OK"))
                .body("healthCheckResults[0].subnetId", equalTo(network.subnetId()))
                .body("healthCheckResults[0].timestamp", notNullValue());
        await().atMost(WAIT).until(() -> "OK".equals(given().urlEncodingEnabled(false).when()
            .get(API + "/loadBalancers/" + loadBalancerId + "/backendSets/web/health")
            .then().statusCode(200).extract().path("status")));
        given().when().get(API + "/loadBalancers/" + loadBalancerId + "/health")
            .then().statusCode(200)
                .body("status", equalTo("OK"))
                .body("totalBackendSetCount", equalTo(1))
                .body("unknownStateBackendSetNames", empty());
    }

    @Test
    @Order(3)
    void anOfflineBackendGetsNoTraffic() throws Exception {
        int portB = backendB.getAddress().getPort();
        mutate("PUT", "/loadBalancers/" + loadBalancerId + "/backendSets/web/backends/127.0.0.1%3A" + portB,
                Map.of("weight", 1, "backup", false, "drain", false, "offline", true));
        for (int i = 0; i < 6; i++) {
            assertEquals("200:a", get(httpPort));
        }
        assertEquals(httpPort, dataPlane.hostPort(loadBalancerId, "http").orElseThrow(),
                "an update keeps the listener's host port");
    }

    @Test
    @Order(4)
    void healthTurnsCriticalWhenTheBackendStops() throws Exception {
        int portA = backendA.getAddress().getPort();
        backendA.stop(0);
        await().atMost(WAIT).until(() -> "CRITICAL".equals(backendStatus("web", portA)));
        given().urlEncodingEnabled(false).when()
            .get(API + "/loadBalancers/" + loadBalancerId + "/backendSets/web/backends/127.0.0.1%3A" + portA + "/health")
            .then().statusCode(200)
                .body("healthCheckResults[0].healthCheckStatus", equalTo("CONNECT_FAILED"));
        given().when().get(API + "/loadBalancers/" + loadBalancerId + "/backendSets/web/health")
            .then().statusCode(200)
                .body("status", equalTo("CRITICAL"))
                .body("criticalStateBackendNames", hasItem("127.0.0.1:" + portA));
        given().when().get(API + "/loadBalancers/" + loadBalancerId + "/health")
            .then().statusCode(200).body("status", equalTo("CRITICAL"));
        assertEquals("502:", get(httpPort), "no backend can take the request");
    }

    @Test
    @Order(5)
    void tcpListenerRelaysBytes() throws Exception {
        mutate("POST", "/loadBalancers/" + loadBalancerId + "/backendSets", Map.of("name", "echo",
                "policy", "LEAST_CONNECTIONS", "healthChecker", fastChecker("TCP"),
                "backends", List.of(backendDetails(echo.getLocalPort()))));
        mutate("POST", "/loadBalancers/" + loadBalancerId + "/listeners", Map.of("name", "tcp",
                "defaultBackendSetName", "echo", "port", 9000, "protocol", "TCP"));
        int tcpPort = dataPlane.hostPort(loadBalancerId, "tcp").orElseThrow();
        assertNotEquals(httpPort, tcpPort);

        await().atMost(WAIT).until(() -> {
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress("127.0.0.1", tcpPort), 2000);
                socket.setSoTimeout(5000);
                socket.getOutputStream().write("ping\n".getBytes(StandardCharsets.UTF_8));
                socket.getOutputStream().flush();
                byte[] reply = socket.getInputStream().readNBytes(5);
                return "ping\n".equals(new String(reply, StandardCharsets.UTF_8));
            } catch (IOException e) {
                return false;
            }
        });
        await().atMost(WAIT).until(() -> "OK".equals(backendStatus("echo", echo.getLocalPort())));
    }

    @Test
    @Order(6)
    void deletingListenersAndTheLoadBalancerReleasesTheirPorts() {
        mutate("DELETE", "/loadBalancers/" + loadBalancerId + "/listeners/tcp", Map.of());
        assertTrue(dataPlane.hostPort(loadBalancerId, "tcp").isEmpty());

        mutate("DELETE", "/loadBalancers/" + loadBalancerId, Map.of());
        assertTrue(dataPlane.hostPort(loadBalancerId, "http").isEmpty());
        await().atMost(WAIT).until(() -> {
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress("127.0.0.1", httpPort), 1000);
                return false;
            } catch (IOException e) {
                return true;
            }
        });
    }
}
