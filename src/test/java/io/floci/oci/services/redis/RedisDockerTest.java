package io.floci.oci.services.redis;

import io.floci.oci.testing.TestCompartments;
import io.floci.oci.testing.TestNetworks;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A cluster backed by a real Valkey container, used the way an application would: over RESP, at
 * the primary endpoint GetRedisCluster returns. Skipped when Docker is not available. The last
 * test deletes every cluster, so nothing is left running.
 */
@QuarkusTest
@TestProfile(RedisDockerTest.RealRedisProfile.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class RedisDockerTest {

    private static final Duration READY_TIMEOUT = Duration.ofSeconds(180);

    private static String compartment;
    private static TestNetworks.Network network;

    private String clusterId;
    private String workRequestId;
    private int hostPort;
    private String secondClusterId;

    @BeforeAll
    void requireDocker() {
        boolean dockerAvailable = false;
        try {
            Process ping = new ProcessBuilder("docker", "info").redirectErrorStream(true).start();
            dockerAvailable = ping.waitFor(5, TimeUnit.SECONDS) && ping.exitValue() == 0;
        } catch (Exception expected) {
            // No docker CLI or engine: dockerAvailable stays false and the class is skipped.
        }
        assumeTrue(dockerAvailable, "Docker engine not responding, skipping the real OCI Cache test");
    }

    @BeforeEach
    void createTestCompartment() {
        if (compartment == null) {
            compartment = TestCompartments.create("redisdockercompartment");
            network = TestNetworks.create(compartment);
        }
    }

    @Test
    @Order(1)
    void createReturnsCreatingWithAnInProgressWorkRequest() {
        Response created = create("docker-valkey");
        clusterId = created.path("id");
        workRequestId = created.header("opc-work-request-id");
        assertEquals("CREATING", created.path("lifecycleState"));

        given().when().get("/20220315/workRequests/" + workRequestId)
            .then().statusCode(200)
                .body("status", equalTo("IN_PROGRESS"))
                .body("resources[0].entityType", equalTo("redisCluster"))
                .body("resources[0].identifier", equalTo(clusterId));
    }

    @Test
    @Order(2)
    void theClusterBecomesActiveOnceValkeyAnswers() throws InterruptedException {
        awaitState(clusterId, "ACTIVE");

        given().when().get("/20220315/workRequests/" + workRequestId)
            .then().statusCode(200)
                .body("status", equalTo("SUCCEEDED"))
                .body("timeFinished", notNullValue());
    }

    @Test
    @Order(3)
    void thePrimaryEndpointAnswersPing() throws Exception {
        String host = given().when().get("/20220315/redisClusters/" + clusterId)
            .then().statusCode(200).extract().path("primaryFqdn");
        hostPort = publishedPort(clusterId);

        assertEquals("+PONG", send(host, hostPort, "PING"));
        assertEquals("+OK", send(host, hostPort, "SET greeting hello"));
        assertEquals("$5", send(host, hostPort, "GET greeting"));
    }

    @Test
    @Order(4)
    void deleteRemovesTheContainerAndReleasesItsPort() throws Exception {
        String delete = given().when().delete("/20220315/redisClusters/" + clusterId)
            .then().statusCode(202).extract().header("opc-work-request-id");
        awaitWorkRequest(delete);
        given().when().get("/20220315/redisClusters/" + clusterId).then().statusCode(404);
        assertTrue(dockerPs(clusterId).isEmpty(), "the deleted cluster's container is gone");

        secondClusterId = create("docker-valkey-again").path("id");
        awaitState(secondClusterId, "ACTIVE");
        assertEquals(hostPort, publishedPort(secondClusterId), "the released port is handed out again");
    }

    @Test
    @Order(5)
    void cleanup() throws Exception {
        if (secondClusterId != null) {
            String delete = given().when().delete("/20220315/redisClusters/" + secondClusterId)
                .then().statusCode(202).extract().header("opc-work-request-id");
            awaitWorkRequest(delete);
            assertTrue(dockerPs(secondClusterId).isEmpty());
        }
    }

    // ── Helpers ────────────────────────────────────────────────────────────────

    private Response create(String displayName) {
        Map<String, Object> details = new HashMap<>();
        details.put("displayName", displayName);
        details.put("compartmentId", compartment);
        details.put("nodeCount", 1);
        details.put("softwareVersion", "VALKEY_8_1");
        details.put("nodeMemoryInGBs", 2);
        details.put("subnetId", network.subnetId());
        return given().contentType("application/json").body(details)
            .when().post("/20220315/redisClusters")
            .then().statusCode(200)
                .header("opc-work-request-id", notNullValue())
                .extract().response();
    }

    /** One inline RESP command, returning the first line of the reply. */
    private static String send(String host, int port, String command) throws Exception {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), 5000);
            socket.setSoTimeout(5000);
            OutputStream out = socket.getOutputStream();
            out.write((command + "\r\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
            BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            return in.readLine();
        }
    }

    /** The host port Docker publishes 6379 of the cluster's container on. */
    private int publishedPort(String id) throws Exception {
        List<String> containers = dockerPs(id);
        assertEquals(1, containers.size(), "one container per cluster");
        Process port = new ProcessBuilder("docker", "port", containers.getFirst(), "6379/tcp")
                .redirectErrorStream(true).start();
        assertTrue(port.waitFor(10, TimeUnit.SECONDS));
        String output = new String(port.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        String first = output.lines().findFirst().orElseThrow();
        return Integer.parseInt(first.substring(first.lastIndexOf(':') + 1));
    }

    /** The containers labelled with this cluster's OCID. */
    private List<String> dockerPs(String id) throws Exception {
        Process ps = new ProcessBuilder("docker", "ps", "-aq", "--filter", "label=io.floci.resource-id=" + id)
                .redirectErrorStream(true).start();
        assertTrue(ps.waitFor(10, TimeUnit.SECONDS));
        String output = new String(ps.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        return output.isEmpty() ? List.of() : List.of(output.split("\\s+"));
    }

    private void awaitState(String id, String expected) throws InterruptedException {
        Instant deadline = Instant.now().plus(READY_TIMEOUT);
        String state = null;
        String details = null;
        while (Instant.now().isBefore(deadline)) {
            Response cluster = given().when().get("/20220315/redisClusters/" + id)
                .then().statusCode(200).extract().response();
            state = cluster.path("lifecycleState");
            details = cluster.path("lifecycleDetails");
            if (expected.equals(state) || "FAILED".equals(state)) {
                break;
            }
            Thread.sleep(500);
        }
        assertEquals(expected, state, "lifecycleDetails: " + details);
        assertFalse("FAILED".equals(state) && !"FAILED".equals(expected));
    }

    private void awaitWorkRequest(String id) throws InterruptedException {
        Instant deadline = Instant.now().plus(READY_TIMEOUT);
        String status = null;
        while (Instant.now().isBefore(deadline)) {
            status = given().when().get("/20220315/workRequests/" + id)
                .then().statusCode(200).extract().path("status");
            if (!"IN_PROGRESS".equals(status)) {
                break;
            }
            Thread.sleep(500);
        }
        assertEquals("SUCCEEDED", status);
    }

    public static class RealRedisProfile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci-oci.services.redis.mock", "false");
        }
    }
}
