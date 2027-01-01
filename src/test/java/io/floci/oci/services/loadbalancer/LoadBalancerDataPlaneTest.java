package io.floci.oci.services.loadbalancer;

import com.sun.net.httpserver.HttpServer;
import io.floci.oci.core.common.docker.PortAllocator;
import io.floci.oci.testing.TestCompartments;
import io.floci.oci.testing.TestNetworks;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.junit.mockito.InjectSpy;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doReturn;

/**
 * The data plane with {@code mock=false}, against in-process backends: an HTTP listener forwards
 * by round robin, a TCP listener relays bytes, an offline backend is skipped and health turns OK
 * and then CRITICAL once a backend stops. WebSockets are tunnelled until either side or the
 * listener goes, and session cookies keep a client on its backend. Needs no Docker.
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

    @Inject
    LoadBalancerService service;

    @InjectSpy
    PortAllocator portAllocator;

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
        return backendHealth(loadBalancerId, backendSet, port, "status");
    }

    private static String backendHealth(String lbId, String backendSet, int port, String field) {
        return given().urlEncodingEnabled(false).when()
            .get(API + "/loadBalancers/" + lbId + "/backendSets/" + backendSet + "/backends/127.0.0.1%3A"
                    + port + "/health")
            .then().statusCode(200).extract().path(field);
    }

    private String createLoadBalancer(String name, Map<String, Object> backendSets, Map<String, Object> listeners) {
        Map<String, Object> details = new HashMap<>();
        details.put("compartmentId", compartment);
        details.put("displayName", name);
        details.put("shapeName", "flexible");
        details.put("shapeDetails", Map.of("minimumBandwidthInMbps", 10, "maximumBandwidthInMbps", 10));
        details.put("subnetIds", List.of(network.subnetId()));
        details.put("backendSets", backendSets);
        details.put("listeners", listeners);
        String workRequestId = given().contentType("application/json").body(details)
            .when().post(API + "/loadBalancers")
            .then().statusCode(204).extract().header("opc-work-request-id");
        return given().when().get(API + "/loadBalancerWorkRequests/" + workRequestId)
            .then().statusCode(200).extract().path("loadBalancerId");
    }

    private static Map<String, Object> checker(String protocol, String urlPath, int timeoutMillis) {
        Map<String, Object> checker = new HashMap<>();
        checker.put("protocol", protocol);
        checker.put("retries", 1);
        checker.put("intervalInMillis", 200);
        checker.put("timeoutInMillis", timeoutMillis);
        if (urlPath != null) {
            checker.put("urlPath", urlPath);
            checker.put("responseBodyRegex", "healthy");
        }
        return checker;
    }

    /** Raw HTTP/1.1 over a socket, returning the response head: java.net.http refuses to send a Connection header. */
    private static String rawGetHead(int port, String headers) throws IOException {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 2000);
            socket.setSoTimeout(5000);
            OutputStream out = socket.getOutputStream();
            out.write(("GET /hop HTTP/1.1\r\nHost: 127.0.0.1\r\n" + headers + "\r\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
            return readHead(socket.getInputStream());
        }
    }

    private static String readHead(InputStream in) throws IOException {
        StringBuilder head = new StringBuilder();
        int b;
        while ((b = in.read()) != -1) {
            head.append((char) b);
            if (head.length() >= 4 && head.lastIndexOf("\r\n\r\n") == head.length() - 4) {
                break;
            }
        }
        return head.toString();
    }

    /**
     * A health endpoint that answers 200 and then never finishes its body: {@code /endless} sends
     * "healthy" and then bytes as fast as it can, {@code /slow} one byte every 50 ms. Counts how
     * many check connections are open at once and how many the checker aborted.
     */
    private static final class EndlessBodyBackend implements AutoCloseable {
        private final ServerSocket server = new ServerSocket(0);
        private final AtomicInteger open = new AtomicInteger();
        private final AtomicInteger maxOpen = new AtomicInteger();
        private final AtomicInteger aborted = new AtomicInteger();

        private EndlessBodyBackend() throws IOException {
            Thread acceptor = new Thread(this::acceptLoop, "lb-test-endless");
            acceptor.setDaemon(true);
            acceptor.start();
        }

        private int port() {
            return server.getLocalPort();
        }

        private void acceptLoop() {
            while (!server.isClosed()) {
                try {
                    Socket socket = server.accept();
                    Thread worker = new Thread(() -> serve(socket), "lb-test-endless-conn");
                    worker.setDaemon(true);
                    worker.start();
                } catch (IOException ignored) {
                    // The server socket was closed by the test: the loop ends.
                }
            }
        }

        private void serve(Socket socket) {
            int now = open.incrementAndGet();
            maxOpen.accumulateAndGet(now, Math::max);
            try (socket; InputStream in = socket.getInputStream(); OutputStream out = socket.getOutputStream()) {
                String request = readHead(in);
                boolean slow = request.startsWith("GET /slow");
                out.write("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\n\r\nhealthy".getBytes(StandardCharsets.UTF_8));
                out.flush();
                byte[] filler = new byte[slow ? 1 : 8192];
                long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
                while (System.nanoTime() < deadline) {
                    out.write(filler);
                    out.flush();
                    if (slow) {
                        Thread.sleep(50);
                    }
                }
            } catch (IOException e) {
                aborted.incrementAndGet();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                open.decrementAndGet();
            }
        }

        @Override
        public void close() throws IOException {
            server.close();
        }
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

    @Test
    @Order(7)
    void aTimedOutHealthCheckIsAbortedAndTheNextOneWaitsForIt() throws Exception {
        try (EndlessBodyBackend backend = new EndlessBodyBackend()) {
            String lbId = createLoadBalancer("lb-slow", Map.of("slow", Map.of("policy", "ROUND_ROBIN",
                    "healthChecker", checker("HTTP", "/slow", 300),
                    "backends", List.of(backendDetails(backend.port())))), Map.of());

            await().atMost(WAIT).until(() -> backend.aborted.get() >= 3);
            assertEquals("CRITICAL", backendHealth(lbId, "slow", backend.port(), "status"));
            assertEquals("TIMED_OUT", backendHealth(lbId, "slow", backend.port(),
                    "healthCheckResults[0].healthCheckStatus"));
            assertTrue(backend.maxOpen.get() <= 2,
                    "a check starts only once the previous one's connection is gone, saw " + backend.maxOpen.get());
            mutate("DELETE", "/loadBalancers/" + lbId, Map.of());
        }
    }

    @Test
    @Order(8)
    void aHealthCheckMatchesTheFirst64KiBOfAnEndlessBody() throws Exception {
        try (EndlessBodyBackend backend = new EndlessBodyBackend()) {
            String lbId = createLoadBalancer("lb-endless", Map.of("endless", Map.of("policy", "ROUND_ROBIN",
                    "healthChecker", checker("HTTP", "/endless", 2000),
                    "backends", List.of(backendDetails(backend.port())))), Map.of());

            await().atMost(WAIT).until(() -> "OK".equals(backendHealth(lbId, "endless", backend.port(), "status")));
            assertEquals("OK", backendHealth(lbId, "endless", backend.port(), "healthCheckResults[0].healthCheckStatus"));
            await().atMost(WAIT).until(() -> backend.aborted.get() >= 1);
            mutate("DELETE", "/loadBalancers/" + lbId, Map.of());
        }
    }

    @Test
    @Order(9)
    void headersNamedByConnectionAreNotForwardedEitherWay() throws Exception {
        Map<String, String> seen = new ConcurrentHashMap<>();
        HttpServer hopBackend = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        hopBackend.createContext("/", exchange -> {
            exchange.getRequestHeaders().forEach((name, values) -> seen.put(name.toLowerCase(Locale.ROOT), values.get(0)));
            exchange.getResponseHeaders().add("Connection", "X-Backend-Hop");
            exchange.getResponseHeaders().add("X-Backend-Hop", "secret");
            exchange.getResponseHeaders().add("X-Backend-Kept", "yes");
            byte[] body = "hop".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        hopBackend.start();
        try {
            String lbId = createLoadBalancer("lb-hop", Map.of("hop", Map.of("policy", "ROUND_ROBIN",
                            "healthChecker", checker("TCP", null, 1000),
                            "backends", List.of(backendDetails(hopBackend.getAddress().getPort())))),
                    Map.of("http", Map.of("defaultBackendSetName", "hop", "port", 80, "protocol", "HTTP")));
            int port = dataPlane.hostPort(lbId, "http").orElseThrow();

            String response = await().atMost(WAIT).until(() -> {
                try {
                    return rawGetHead(port, "Connection: keep-alive, X-Client-Hop\r\n"
                            + "X-Client-Hop: secret\r\nX-Client-Kept: yes\r\n");
                } catch (IOException e) {
                    return "";
                }
            }, reply -> reply.startsWith("HTTP/1.1 200"));

            assertEquals("yes", seen.get("x-client-kept"));
            assertFalse(seen.containsKey("x-client-hop"), "the backend got a header the client's Connection named");
            String head = response.toLowerCase(Locale.ROOT);
            assertTrue(head.contains("x-backend-kept: yes"), head);
            assertFalse(head.contains("x-backend-hop"), "the client got a header the backend's Connection named: " + head);
            mutate("DELETE", "/loadBalancers/" + lbId, Map.of());
        } finally {
            hopBackend.stop(0);
        }
    }

    @Test
    @Order(10)
    void aListenerThatMovesToAnotherPortStoresIt() throws Exception {
        try (ServerSocket held = new ServerSocket()) {
            held.bind(new InetSocketAddress("0.0.0.0", 0));
            int heldPort = held.getLocalPort();
            doReturn(heldPort).doCallRealMethod()
                    .when(portAllocator).allocate(anyInt(), anyInt(), any());
            HttpServer moveBackend = backend("moved");
            try {
                String lbId = createLoadBalancer("lb-moved", Map.of("moved", Map.of("policy", "ROUND_ROBIN",
                                "healthChecker", checker("TCP", null, 1000),
                                "backends", List.of(backendDetails(moveBackend.getAddress().getPort())))),
                        Map.of("http", Map.of("defaultBackendSetName", "moved", "port", 80, "protocol", "HTTP")));

                await().atMost(WAIT).until(() -> dataPlane.hostPort(lbId, "http").orElseThrow() != heldPort);
                int moved = dataPlane.hostPort(lbId, "http").orElseThrow();
                await().atMost(WAIT).until(() -> {
                    try {
                        return get(moved).equals("200:moved");
                    } catch (IOException e) {
                        return false;
                    }
                });
                await().atMost(WAIT).until(() -> Integer.valueOf(moved).equals(
                        service.getLoadBalancer(lbId).getListeners().get("http").getHostPort()));
                mutate("DELETE", "/loadBalancers/" + lbId, Map.of());
            } finally {
                moveBackend.stop(0);
            }
        }
    }

    // ── WebSocket ──────────────────────────────────────────────────────────────

    private static final String HANDSHAKE = "Connection: keep-alive, Upgrade, X-Client-Hop\r\nUpgrade: websocket\r\n"
            + "X-Client-Hop: secret\r\nSec-WebSocket-Version: 13\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n";
    private static final int BURST = 8 * 1024 * 1024;

    /**
     * A raw backend, one request per connection. {@code /chat} speaks WebSocket and answers one short
     * text message with "echo:" and that message. {@code /ws} switches protocols, sends "hello" in the same
     * write and echoes; {@code /burst} switches, sends {@link #BURST} bytes and closes; {@code /refuse}
     * answers 403; {@code /silent} never answers; anything else is 200 with the backend's name.
     */
    private static final class RawBackend implements AutoCloseable {
        private final ServerSocket server = new ServerSocket(0);
        private final String name;
        private final AtomicInteger open = new AtomicInteger();
        private volatile String setCookies = "";
        private volatile String lastHead = "";
        private volatile String lastBody = "";

        private RawBackend(String name) throws IOException {
            this.name = name;
            Thread acceptor = new Thread(this::acceptLoop, "lb-test-raw");
            acceptor.setDaemon(true);
            acceptor.start();
        }

        private int port() {
            return server.getLocalPort();
        }

        private void acceptLoop() {
            while (!server.isClosed()) {
                try {
                    Socket socket = server.accept();
                    Thread worker = new Thread(() -> serve(socket), "lb-test-raw-conn");
                    worker.setDaemon(true);
                    worker.start();
                } catch (IOException ignored) {
                    // The server socket was closed by the test: the loop ends.
                }
            }
        }

        private void serve(Socket socket) {
            try (socket; InputStream in = socket.getInputStream(); OutputStream out = socket.getOutputStream()) {
                String head = readHead(in);
                if (head.isEmpty()) {
                    return;
                }
                lastHead = head;
                lastBody = readBody(head, in);
                open.incrementAndGet();
                try {
                    answer(head.split(" ")[1], in, out);
                } finally {
                    open.decrementAndGet();
                }
            } catch (IOException ignored) {
                // The load balancer closed the connection, which is what several tests wait for.
            }
        }

        private static String readBody(String head, InputStream in) throws IOException {
            String transfer = header(head, "Transfer-Encoding");
            if (transfer != null && transfer.toLowerCase(Locale.ROOT).contains("chunked")) {
                ByteArrayOutputStream body = new ByteArrayOutputStream();
                while (true) {
                    String sizeLine = readLine(in);
                    int size = Integer.parseInt(sizeLine.split(";", 2)[0].trim(), 16);
                    if (size == 0) {
                        while (!readLine(in).isEmpty()) {
                            // Skip trailers.
                        }
                        break;
                    }
                    body.write(in.readNBytes(size));
                    readLine(in);
                }
                return body.toString(StandardCharsets.UTF_8);
            }
            String length = header(head, "Content-Length");
            if (length != null) {
                return new String(in.readNBytes(Integer.parseInt(length)), StandardCharsets.UTF_8);
            }
            return "";
        }

        private static String header(String head, String name) {
            for (String line : head.split("\r\n")) {
                int colon = line.indexOf(':');
                if (colon > 0 && line.substring(0, colon).trim().equalsIgnoreCase(name)) {
                    return line.substring(colon + 1).trim();
                }
            }
            return null;
        }

        private static String readLine(InputStream in) throws IOException {
            ByteArrayOutputStream line = new ByteArrayOutputStream();
            int b;
            while ((b = in.read()) != -1) {
                if (b == '\n') {
                    break;
                }
                if (b != '\r') {
                    line.write(b);
                }
            }
            return line.toString(StandardCharsets.UTF_8);
        }

        private void answer(String path, InputStream in, OutputStream out) throws IOException {
            String switching = "HTTP/1.1 101 Switching Protocols\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n"
                    + "Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=\r\n" + setCookies + "\r\n";
            switch (path) {
                case "/ws" -> {
                    out.write((switching + "hello").getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    in.transferTo(out);
                }
                case "/chat" -> {
                    String key = lastHead.lines().filter(line -> line.toLowerCase(Locale.ROOT)
                            .startsWith("sec-websocket-key:")).findFirst().orElseThrow().split(":", 2)[1].trim();
                    out.write(switching.replace("s3pPLMBiTxaQ9kYGzzhZRbK+xOo=", accept(key))
                            .getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    int length = in.readNBytes(2)[1] & 0x7f;
                    byte[] mask = in.readNBytes(4);
                    byte[] text = in.readNBytes(length);
                    for (int i = 0; i < length; i++) {
                        text[i] ^= mask[i % 4];
                    }
                    byte[] reply = ("echo:" + new String(text, StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8);
                    out.write(new byte[] {(byte) 0x81, (byte) reply.length});
                    out.write(reply);
                    out.flush();
                    in.transferTo(OutputStream.nullOutputStream());
                }
                case "/burst" -> {
                    out.write(switching.getBytes(StandardCharsets.UTF_8));
                    out.write(new byte[BURST]);
                    out.flush();
                }
                case "/silent" -> in.transferTo(OutputStream.nullOutputStream());
                case "/refuse" -> out.write(("HTTP/1.1 403 Forbidden\r\nX-Why: origin\r\nContent-Length: 6\r\n\r\n"
                        + "denied").getBytes(StandardCharsets.UTF_8));
                default -> out.write(("HTTP/1.1 200 OK\r\nConnection: close\r\n" + setCookies + "Content-Length: "
                        + name.length() + "\r\n\r\n" + name).getBytes(StandardCharsets.UTF_8));
            }
        }

        private static String accept(String key) {
            try {
                return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1")
                        .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.UTF_8)));
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public void close() throws IOException {
            server.close();
        }
    }

    private String createHttpLoadBalancer(String policy, Map<String, Object> persistence, Integer idleTimeout,
                                          RawBackend... backends) {
        Map<String, Object> listener = new HashMap<>(Map.of("defaultBackendSetName", "web", "port", 80,
                "protocol", "HTTP"));
        if (idleTimeout != null) {
            listener.put("connectionConfiguration", Map.of("idleTimeout", idleTimeout));
        }
        String lbId = createLoadBalancer("lb-raw", Map.of("web", backendSet(policy, persistence, backends)),
                Map.of("http", listener));
        int port = dataPlane.hostPort(lbId, "http").orElseThrow();
        await().atMost(WAIT).until(() -> {
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress("127.0.0.1", port), 1000);
                return true;
            } catch (IOException e) {
                return false;
            }
        });
        return lbId;
    }

    private static Map<String, Object> backendSet(String policy, Map<String, Object> persistence,
                                                  RawBackend... backends) {
        Map<String, Object> set = new HashMap<>(persistence);
        set.put("policy", policy);
        set.put("healthChecker", checker("TCP", null, 1000));
        set.put("backends", List.of(backends).stream().map(backend -> backendDetails(backend.port())).toList());
        return set;
    }

    private static void updateBackend(String lbId, RawBackend backend, boolean drain, boolean offline) {
        mutate("PUT", "/loadBalancers/" + lbId + "/backendSets/web/backends/127.0.0.1%3A" + backend.port(),
                Map.of("weight", 1, "backup", false, "drain", drain, "offline", offline));
    }

    private Socket upgrade(String lbId, String path, String headers) throws IOException {
        Socket socket = new Socket();
        socket.connect(new InetSocketAddress("127.0.0.1", dataPlane.hostPort(lbId, "http").orElseThrow()), 2000);
        socket.setSoTimeout(10_000);
        socket.getOutputStream().write(("GET " + path + " HTTP/1.1\r\nHost: 127.0.0.1\r\n" + HANDSHAKE + headers
                + "\r\n").getBytes(StandardCharsets.UTF_8));
        socket.getOutputStream().flush();
        return socket;
    }

    /** A WebSocket through the listener that has already read the backend's "hello". */
    private Socket openWebSocket(String lbId) throws IOException {
        Socket socket = upgrade(lbId, "/ws", "");
        assertTrue(readHead(socket.getInputStream()).startsWith("HTTP/1.1 101 "));
        assertEquals("hello", read(socket, 5));
        return socket;
    }

    private static String read(Socket socket, int length) throws IOException {
        return new String(socket.getInputStream().readNBytes(length), StandardCharsets.UTF_8);
    }

    private static void assertClosed(Socket socket, RawBackend backend) throws IOException {
        try {
            assertEquals(-1, socket.getInputStream().read(), "the client's connection is closed");
        } catch (SocketTimeoutException e) {
            fail("the client's connection is still open");
        } catch (SocketException ignored) {
            // A reset closes the connection as well.
        }
        await().atMost(WAIT).until(() -> backend.open.get() == 0);
    }

    @Test
    @Order(11)
    void aWebSocketClientTalksToItsBackendThroughAnHttpListener() throws Exception {
        try (RawBackend backend = new RawBackend("a")) {
            String lbId = createHttpLoadBalancer("ROUND_ROBIN", Map.of(), null, backend);
            CompletableFuture<String> reply = new CompletableFuture<>();
            WebSocket socket = client.newWebSocketBuilder().buildAsync(
                    URI.create("ws://127.0.0.1:" + dataPlane.hostPort(lbId, "http").orElseThrow() + "/chat"),
                    new WebSocket.Listener() {
                        @Override
                        public CompletionStage<?> onText(WebSocket from, CharSequence data, boolean last) {
                            reply.complete(data.toString());
                            return null;
                        }
                    }).get(10, TimeUnit.SECONDS);
            socket.sendText("ping", true).get(5, TimeUnit.SECONDS);
            assertEquals("echo:ping", reply.get(10, TimeUnit.SECONDS));
            socket.abort();
            mutate("DELETE", "/loadBalancers/" + lbId, Map.of());
        }
    }

    @Test
    @Order(12)
    void aTunnelKeepsTheBytesOfTheHandshakeAndClosesWithEitherSide() throws Exception {
        try (RawBackend backend = new RawBackend("a")) {
            String lbId = createHttpLoadBalancer("ROUND_ROBIN", Map.of(), null, backend);
            try (Socket socket = openWebSocket(lbId)) {
                String head = backend.lastHead.toLowerCase(Locale.ROOT);
                assertTrue(head.contains("\r\nconnection: upgrade\r\n"), head);
                assertTrue(head.contains("\r\nupgrade: websocket\r\n"), head);
                assertTrue(head.contains("\r\nsec-websocket-key: "), head);
                assertTrue(head.contains("\r\nx-forwarded-for: 127.0.0.1\r\n"), head);
                assertFalse(head.contains("x-client-hop"), head);

                socket.getOutputStream().write("ping".getBytes(StandardCharsets.UTF_8));
                assertEquals("ping", read(socket, 4));
                assertEquals(1, backend.open.get());
            }
            await().atMost(WAIT).until(() -> backend.open.get() == 0);

            for (int i = 0; i < 20; i++) {
                try (Socket socket = upgrade(lbId, "/burst", "")) {
                    assertTrue(readHead(socket.getInputStream()).startsWith("HTTP/1.1 101 "));
                    Thread.sleep(20);
                    assertEquals(BURST, socket.getInputStream().readNBytes(BURST).length,
                            "a slow client still gets all the backend sent before it closed");
                    assertClosed(socket, backend);
                }
            }
            mutate("DELETE", "/loadBalancers/" + lbId, Map.of());
        }
    }

    @Test
    @Order(13)
    void aRefusedUpgradeIsRelayedAndLeavesTheConnectionUsable() throws Exception {
        try (RawBackend backend = new RawBackend("a")) {
            String lbId = createHttpLoadBalancer("ROUND_ROBIN", Map.of(), null, backend);
            try (Socket socket = upgrade(lbId, "/refuse", "")) {
                String head = readHead(socket.getInputStream());
                assertTrue(head.startsWith("HTTP/1.1 403 "), head);
                assertTrue(head.toLowerCase(Locale.ROOT).contains("x-why: origin"), head);
                assertEquals("denied", read(socket, 6));
                socket.getOutputStream().write("GET / HTTP/1.1\r\nHost: a\r\n\r\n".getBytes(StandardCharsets.UTF_8));
                assertTrue(readHead(socket.getInputStream()).startsWith("HTTP/1.1 200 "));
            }
            await().atMost(WAIT).until(() -> backend.open.get() == 0);

            String plain = rawGetHead(dataPlane.hostPort(lbId, "http").orElseThrow(),
                    "Connection: Upgrade\r\nUpgrade: h2c-something\r\n");
            assertTrue(plain.startsWith("HTTP/1.1 200 "), plain);
            assertFalse(backend.lastHead.toLowerCase(Locale.ROOT).contains("upgrade"), backend.lastHead);
            mutate("DELETE", "/loadBalancers/" + lbId, Map.of());
        }
    }

    @Test
    @Order(14)
    void aTunnelClosesWhenWhatItRunsThroughIsChangedOrDeleted() throws Exception {
        try (RawBackend a = new RawBackend("a"); RawBackend b = new RawBackend("b")) {
            String lbId = createHttpLoadBalancer("ROUND_ROBIN", Map.of(), null, a);
            try (Socket socket = openWebSocket(lbId)) {
                mutate("POST", "/loadBalancers/" + lbId + "/backendSets/web/backends", backendDetails(b.port()));
                updateBackend(lbId, a, true, false);
                socket.getOutputStream().write("kept".getBytes(StandardCharsets.UTF_8));
                assertEquals("kept", read(socket, 4), "another backend and a drain leave the tunnel alone");
                updateBackend(lbId, a, false, true);
                assertClosed(socket, a);
            }
            mutate("PUT", "/loadBalancers/" + lbId + "/backendSets/web", backendSet("ROUND_ROBIN", Map.of(), a));
            await().atMost(WAIT).until(() -> "OK".equals(backendHealth(lbId, "web", a.port(), "status")));
            try (Socket socket = openWebSocket(lbId)) {
                mutate("PUT", "/loadBalancers/" + lbId + "/backendSets/web", backendSet("IP_HASH", Map.of(), a));
                assertClosed(socket, a);
            }
            try (Socket socket = openWebSocket(lbId); Socket pending = upgrade(lbId, "/silent", "")) {
                await().atMost(WAIT).until(() -> a.open.get() == 2);
                mutate("DELETE", "/loadBalancers/" + lbId + "/listeners/http", Map.of());
                assertClosed(socket, a);
                assertClosed(pending, a);
            }
            mutate("POST", "/loadBalancers/" + lbId + "/listeners", Map.of("name", "http",
                    "defaultBackendSetName", "web", "port", 80, "protocol", "HTTP"));
            await().atMost(WAIT).ignoreExceptions().until(() -> "a".equals(send(lbId, "").body()));
            try (Socket socket = openWebSocket(lbId)) {
                mutate("DELETE", "/loadBalancers/" + lbId, Map.of());
                assertClosed(socket, a);
            }
        }
    }

    @Test
    @Order(15)
    void aTunnelClosesWhenOneDirectionIsIdleForTheListenersTimeout() throws Exception {
        try (RawBackend backend = new RawBackend("a")) {
            String lbId = createHttpLoadBalancer("ROUND_ROBIN", Map.of(), 2, backend);
            try (Socket socket = openWebSocket(lbId)) {
                for (int i = 0; i < 6; i++) {
                    Thread.sleep(500);
                    socket.getOutputStream().write("beat".getBytes(StandardCharsets.UTF_8));
                    assertEquals("beat", read(socket, 4), "traffic both ways keeps it open past the timeout");
                }
                long quiet = System.nanoTime();
                assertClosed(socket, backend);
                assertTrue(System.nanoTime() - quiet >= Duration.ofMillis(1500).toNanos());
            }
            mutate("DELETE", "/loadBalancers/" + lbId, Map.of());
        }
    }

    @Test
    @Order(16)
    void anOpenTunnelCountsAsAConnectionOfItsBackend() throws Exception {
        try (RawBackend a = new RawBackend("a"); RawBackend b = new RawBackend("b")) {
            String lbId = createHttpLoadBalancer("LEAST_CONNECTIONS", Map.of(), null, a, b);
            Socket socket = openWebSocket(lbId);
            RawBackend busy = a.open.get() == 1 ? a : b;
            RawBackend idle = busy == a ? b : a;
            for (int i = 0; i < 6; i++) {
                assertEquals(idle.name, send(lbId, "").body());
            }
            socket.close();
            await().atMost(WAIT).until(() -> busy.name.equals(send(lbId, "").body()));
            for (int i = 0; i < 4; i++) {
                try (Socket refused = upgrade(lbId, "/refuse", "")) {
                    assertTrue(readHead(refused.getInputStream()).startsWith("HTTP/1.1 403 "));
                }
            }
            await().atMost(WAIT).until(() -> {
                Set<String> seen = new HashSet<>();
                for (int i = 0; i < 4; i++) {
                    seen.add(send(lbId, "").body());
                }
                return seen.size() == 2;
            });
            mutate("DELETE", "/loadBalancers/" + lbId, Map.of());
        }
    }

    // ── Session persistence ────────────────────────────────────────────────────

    private HttpResponse<String> send(String lbId, String cookie) throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:"
                + dataPlane.hostPort(lbId, "http").orElseThrow() + "/")).timeout(Duration.ofSeconds(5));
        if (!cookie.isEmpty()) {
            request.header("Cookie", cookie);
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String routeCookie(HttpResponse<String> response, String name) {
        return response.headers().allValues("Set-Cookie").stream().filter(cookie -> cookie.startsWith(name + "="))
                .map(cookie -> cookie.split(";")[0]).findFirst().orElse(null);
    }

    private Set<String> bodies(String lbId, String cookie) throws IOException, InterruptedException {
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < 6; i++) {
            HttpResponse<String> response = send(lbId, cookie);
            seen.add(response.statusCode() + ":" + response.body());
        }
        return seen;
    }

    @Test
    @Order(17)
    void aLoadBalancerCookieKeepsTheClientOnItsBackend() throws Exception {
        try (RawBackend a = new RawBackend("a"); RawBackend b = new RawBackend("b")) {
            a.setCookies = "Set-Cookie: one=1\r\nSet-Cookie: two=2\r\n";
            b.setCookies = a.setCookies;
            Map<String, Object> own = Map.of("lbCookieSessionPersistenceConfiguration",
                    Map.of("cookieName", "X-Oracle-OCI-lb", "maxAgeInSeconds", 60));
            String lbId = createHttpLoadBalancer("ROUND_ROBIN", own, null, a, b);

            HttpResponse<String> first = send(lbId, "");
            assertEquals(3, first.headers().allValues("Set-Cookie").size(), "the backend's cookies are kept");
            String cookie = routeCookie(first, "X-Oracle-OCI-lb");
            RawBackend mine = first.body().equals("a") ? a : b;
            RawBackend other = mine == a ? b : a;
            assertEquals(Set.of("200:" + mine.name), bodies(lbId, "x=y; " + cookie));
            assertEquals(Set.of("200:a", "200:b"), bodies(lbId, ""), "clients without it follow the policy");
            assertEquals(Set.of("200:a", "200:b"), bodies(lbId, "X-Oracle-OCI-lb=127.0.0.1:" + mine.port()));

            for (int i = 0; i < 3; i++) {
                try (Socket socket = upgrade(lbId, "/ws", "Cookie: " + cookie + "\r\n")) {
                    assertTrue(readHead(socket.getInputStream()).contains("X-Oracle-OCI-lb="));
                    assertEquals(1, mine.open.get(), "a WebSocket goes to the session's backend");
                }
                await().atMost(WAIT).until(() -> mine.open.get() == 0);
            }

            updateBackend(lbId, mine, true, false);
            assertEquals(Set.of("200:" + mine.name), bodies(lbId, cookie), "a drained backend keeps its sessions");
            assertEquals(Set.of("200:" + other.name), bodies(lbId, ""));
            updateBackend(lbId, mine, false, true);
            assertEquals(Set.of("200:" + other.name), bodies(lbId, cookie), "falls back to the policy");

            mutate("PUT", "/loadBalancers/" + lbId + "/backendSets/web", backendSet("ROUND_ROBIN", Map.of(), a, b));
            await().atMost(WAIT).until(() -> "OK".equals(backendHealth(lbId, "web", mine.port(), "status")));
            assertEquals(Set.of("200:a", "200:b"), bodies(lbId, cookie), "clearing the configuration ends stickiness");
            assertNull(routeCookie(send(lbId, ""), "X-Oracle-OCI-lb"));
            mutate("DELETE", "/loadBalancers/" + lbId, Map.of());
        }
    }

    @Test
    @Order(18)
    void anApplicationCookieKeepsTheClientOnItsBackendAndDisableFallbackFails() throws Exception {
        try (RawBackend a = new RawBackend("a"); RawBackend b = new RawBackend("b")) {
            Map<String, Object> application = Map.of("sessionPersistenceConfiguration",
                    Map.of("cookieName", "JSESSIONID", "disableFallback", true));
            String lbId = createHttpLoadBalancer("ROUND_ROBIN", application, null, a, b);
            String route = LoadBalancerSessionCookies.DEFAULT_COOKIE_NAME;
            assertNull(routeCookie(send(lbId, ""), route), "no backend cookie, no session");

            a.setCookies = "Set-Cookie: JSESSIONID=1; Path=/\r\n";
            b.setCookies = a.setCookies;
            HttpResponse<String> first = send(lbId, "");
            RawBackend mine = first.body().equals("a") ? a : b;
            RawBackend other = mine == a ? b : a;
            String cookie = "JSESSIONID=1; " + routeCookie(first, route);
            assertEquals(Set.of("200:" + mine.name), bodies(lbId, cookie));
            assertEquals(Set.of("200:a", "200:b"), bodies(lbId, "JSESSIONID=1; " + route + "=tampered"));

            updateBackend(lbId, mine, false, true);
            assertEquals(Set.of("502:"), bodies(lbId, cookie), "offline and no fallback");
            assertEquals(Set.of("200:" + other.name), bodies(lbId, ""), "without the cookie the policy decides");
            mutate("DELETE", "/loadBalancers/" + lbId + "/backendSets/web/backends/127.0.0.1%3A" + mine.port(),
                    Map.of());
            assertEquals(Set.of("502:"), bodies(lbId, cookie), "removed and no fallback");
            mutate("DELETE", "/loadBalancers/" + lbId, Map.of());
        }
    }

    @Test
    @Order(19)
    void aFailedHealthCheckEndsTheSessionsOfABackend() throws Exception {
        try (RawBackend a = new RawBackend("a"); RawBackend b = new RawBackend("b")) {
            Map<String, Object> own = Map.of("lbCookieSessionPersistenceConfiguration", Map.of());
            String lbId = createHttpLoadBalancer("ROUND_ROBIN", own, null, a, b);
            HttpResponse<String> first = send(lbId, "");
            String cookie = routeCookie(first, LoadBalancerSessionCookies.DEFAULT_COOKIE_NAME);
            RawBackend mine = first.body().equals("a") ? a : b;
            mine.close();
            await().atMost(WAIT).until(() -> "CRITICAL".equals(backendHealth(lbId, "web", mine.port(), "status")));
            assertEquals(Set.of("200:" + (mine == a ? "b" : "a")), bodies(lbId, cookie));
            mutate("DELETE", "/loadBalancers/" + lbId, Map.of());
        }
    }

    @Test
    @Order(20)
    void aStateResetClosesTunnels() throws Exception {
        try (RawBackend backend = new RawBackend("a")) {
            String lbId = createHttpLoadBalancer("ROUND_ROBIN", Map.of(), null, backend);
            try (Socket socket = openWebSocket(lbId)) {
                service.clear();
                assertClosed(socket, backend);
            }
        }
    }

    // ── TCP connections that end with bytes on their way ───────────────────────

    @FunctionalInterface
    private interface Conversation {
        void hold(Socket socket) throws Exception;
    }

    /** A TCP backend that runs {@code conversation} on every connection and then closes it. */
    private static ServerSocket tcpBackend(Conversation conversation) throws IOException {
        ServerSocket server = new ServerSocket(0);
        Thread.ofVirtual().start(() -> {
            while (!server.isClosed()) {
                try {
                    Socket accepted = server.accept();
                    Thread.ofVirtual().start(() -> {
                        try (Socket socket = accepted) {
                            conversation.hold(socket);
                        } catch (Exception ignored) {
                            // Health checks connect and leave; what the clients got is checked by the tests.
                        }
                    });
                } catch (IOException ignored) {
                    // The test closed the server.
                }
            }
        });
        return server;
    }

    private String createTcpLoadBalancer(ServerSocket backend) {
        return createLoadBalancer("lb-tcp", Map.of("raw", Map.of("policy", "ROUND_ROBIN",
                        "healthChecker", fastChecker("TCP"), "backends", List.of(backendDetails(backend.getLocalPort())))),
                Map.of("tcp", Map.of("defaultBackendSetName", "raw", "port", 9000, "protocol", "TCP")));
    }

    /** A connection to the listener, once it accepts them. */
    private Socket connectTcp(String lbId) {
        int port = dataPlane.hostPort(lbId, "tcp").orElseThrow();
        return await().atMost(WAIT).ignoreExceptions().until(() -> new Socket("127.0.0.1", port), Socket::isConnected);
    }

    /** Whether bytes are still queued when the backend closes depends on the size, so this tries many. */
    @Test
    @Order(21)
    void aSlowTcpClientGetsAllTheBackendSentBeforeItClosed() throws Exception {
        try (ServerSocket backend = tcpBackend(socket -> {
            int size = new DataInputStream(socket.getInputStream()).readInt();
            socket.getOutputStream().write(new byte[size]);
        })) {
            String lbId = createTcpLoadBalancer(backend);
            connectTcp(lbId).close();
            int port = dataPlane.hostPort(lbId, "tcp").orElseThrow();
            Map<Integer, Long> cutShort = new TreeMap<>();
            for (int size = 1_500_000; size < 4_500_000; size += 50_021) {
                try (Socket socket = new Socket()) {
                    socket.setReceiveBufferSize(8192);
                    socket.connect(new InetSocketAddress("127.0.0.1", port), 2000);
                    socket.setSoTimeout(10_000);
                    new DataOutputStream(socket.getOutputStream()).writeInt(size);
                    Thread.sleep(20);
                    long received = socket.getInputStream().transferTo(OutputStream.nullOutputStream());
                    if (received != size) {
                        cutShort.put(size, received);
                    }
                }
            }
            assertEquals(Map.of(), cutShort);
            mutate("DELETE", "/loadBalancers/" + lbId, Map.of());
        }
    }

    @Test
    @Order(23)
    void aBodylessGetReachesTheBackendWithoutChunkedEncodingAndBodiesStillArrive() throws Exception {
        try (RawBackend backend = new RawBackend("a")) {
            String lbId = createHttpLoadBalancer("ROUND_ROBIN", Map.of(), null, backend);
            int port = dataPlane.hostPort(lbId, "http").orElseThrow();

            rawExchange(port, "GET /hello HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n");
            await().atMost(WAIT).until(() -> backend.lastHead.contains("GET /hello"));
            assertFalse(backend.lastHead.toLowerCase(Locale.ROOT).contains("transfer-encoding"), backend.lastHead);
            assertEquals("", backend.lastBody);

            rawExchange(port, "POST /hello HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Length: 5\r\n"
                    + "Connection: close\r\n\r\nhello");
            await().atMost(WAIT).until(() -> backend.lastHead.contains("POST /hello"));
            assertTrue(backend.lastHead.toLowerCase(Locale.ROOT).contains("content-length: 5"), backend.lastHead);
            assertEquals("hello", backend.lastBody);

            rawExchange(port, "POST /hello HTTP/1.1\r\nHost: 127.0.0.1\r\nTransfer-Encoding: chunked\r\n"
                    + "Connection: close\r\n\r\n5\r\nhello\r\n0\r\n\r\n");
            await().atMost(WAIT).until(() -> backend.lastHead.toLowerCase(Locale.ROOT).contains("transfer-encoding"));
            assertTrue(backend.lastHead.toLowerCase(Locale.ROOT).contains("transfer-encoding: chunked"), backend.lastHead);
            assertEquals("hello", backend.lastBody);
            mutate("DELETE", "/loadBalancers/" + lbId, Map.of());
        }
    }

    private static void rawExchange(int port, String request) throws IOException {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 2000);
            socket.setSoTimeout(5000);
            socket.getOutputStream().write(request.getBytes(StandardCharsets.UTF_8));
            socket.getOutputStream().flush();
            assertTrue(readHead(socket.getInputStream()).startsWith("HTTP/1.1 200 "));
            socket.getInputStream().readNBytes(1);
        }
    }

    @Test
    @Order(22)
    void aSlowTcpBackendGetsAllTheClientSentBeforeItClosed() throws Exception {
        BlockingQueue<Long> received = new LinkedBlockingQueue<>();
        try (ServerSocket backend = tcpBackend(socket -> {
            Thread.sleep(100);
            long count = socket.getInputStream().transferTo(OutputStream.nullOutputStream());
            if (count > 0) {
                received.add(count);
            }
        })) {
            String lbId = createTcpLoadBalancer(backend);
            for (int size : new int[] {5, BURST}) {
                for (int i = 0; i < 20; i++) {
                    try (Socket socket = connectTcp(lbId)) {
                        socket.getOutputStream().write(new byte[size]);
                    }
                    assertEquals((long) size, received.poll(10, TimeUnit.SECONDS), "connection " + i);
                }
            }
            mutate("DELETE", "/loadBalancers/" + lbId, Map.of());
        }
    }
}
