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
import redis.clients.jedis.ConnectionPool;
import redis.clients.jedis.DefaultJedisClientConfig;
import redis.clients.jedis.HostAndPort;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisClientConfig;
import redis.clients.jedis.JedisCluster;
import redis.clients.jedis.exceptions.JedisMovedDataException;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManagerFactory;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Clusters backed by real Valkey containers, used the way an application would: over TLS,
 * verifying the server against the CA {@code /_floci/sidecar-ca} serves and the host name
 * GetRedisCluster returns, and for a sharded cluster with a cluster-aware client that follows the
 * topology and MOVED redirects. Skipped when Docker is not available. The last test deletes every
 * cluster, so nothing is left running.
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
    private String shardedClusterId;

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
    void thePrimaryEndpointServesTlsVerifiedByTheSidecarCa() throws Exception {
        String host = given().when().get("/20220315/redisClusters/" + clusterId)
            .then().statusCode(200).extract().path("primaryFqdn");
        hostPort = publishedPort(onlyContainer(clusterId));
        SSLSocketFactory tls = trustingSidecarCa().getSocketFactory();

        assertEquals("+PONG", sendTls(tls, host, hostPort, "PING"));
        assertEquals("+OK", sendTls(tls, host, hostPort, "SET greeting hello"));
        assertEquals("$5", sendTls(tls, host, hostPort, "GET greeting"));
    }

    @Test
    @Order(4)
    void plainTcpIsRefusedAsOnOci() {
        String host = given().when().get("/20220315/redisClusters/" + clusterId)
            .then().statusCode(200).extract().path("primaryFqdn");

        String reply;
        try {
            reply = send(host, hostPort, "PING");
        } catch (Exception expected) {
            // OCI documents "connection reset by peer" for a client without TLS; a reset is that.
            reply = null;
        }
        assertNotEquals("+PONG", reply);
    }

    @Test
    @Order(5)
    void deleteRemovesTheContainerAndReleasesItsPort() throws Exception {
        String delete = given().when().delete("/20220315/redisClusters/" + clusterId)
            .then().statusCode(202).extract().header("opc-work-request-id");
        awaitWorkRequest(delete);
        given().when().get("/20220315/redisClusters/" + clusterId).then().statusCode(404);
        assertTrue(dockerPs(clusterId).isEmpty(), "the deleted cluster's container is gone");

        secondClusterId = create("docker-valkey-again").path("id");
        awaitState(secondClusterId, "ACTIVE");
        assertEquals(hostPort, publishedPort(onlyContainer(secondClusterId)), "the released port is handed out again");
    }

    @Test
    @Order(6)
    void aShardedClusterServesAClusterAwareClientAcrossEveryShard() throws Exception {
        Map<String, Object> details = details("docker-valkey-sharded");
        details.put("clusterMode", "SHARDED");
        details.put("shardCount", 3);
        shardedClusterId = given().contentType("application/json").body(details)
            .when().post("/20220315/redisClusters")
            .then().statusCode(200).extract().path("id");
        awaitState(shardedClusterId, "ACTIVE");
        assertEquals(3, dockerPs(shardedClusterId).size(), "one container per shard");

        Response cluster = given().when().get("/20220315/redisClusters/" + shardedClusterId)
            .then().statusCode(200)
                .body("primaryFqdn", equalTo(""))
                .body("nodeCollection.items", hasSize(3))
                .extract().response();
        String discovery = cluster.path("discoveryFqdn");
        String firstShard = dockerPs(shardedClusterId).stream()
                .filter(container -> containerName(container).endsWith("-1"))
                .findFirst().orElseThrow();
        int discoveryPort = publishedPort(firstShard);

        SSLParameters verifyHostName = new SSLParameters();
        verifyHostName.setEndpointIdentificationAlgorithm("HTTPS");
        JedisClientConfig config = DefaultJedisClientConfig.builder()
                .ssl(true)
                .sslSocketFactory(trustingSidecarCa().getSocketFactory())
                .sslParameters(verifyHostName)
                .socketTimeoutMillis(5000)
                .build();
        try (JedisCluster client = new JedisCluster(Set.of(new HostAndPort(discovery, discoveryPort)), config)) {
            for (int i = 0; i < 100; i++) {
                client.set("key-" + i, "value-" + i);
            }
            for (int i = 0; i < 100; i++) {
                assertEquals("value-" + i, client.get("key-" + i));
            }
            Map<String, ConnectionPool> nodes = client.getClusterNodes();
            assertEquals(3, nodes.size(), "the client discovered every shard: " + nodes.keySet());
            for (Map.Entry<String, ConnectionPool> node : nodes.entrySet()) {
                try (Jedis shard = new Jedis(node.getValue().getResource())) {
                    assertTrue(shard.dbSize() > 0, "keys landed on " + node.getKey());
                }
            }
        }

        // A client that ignores the topology is redirected to a shard it can reach.
        try (Jedis single = new Jedis(new HostAndPort(discovery, discoveryPort), config)) {
            JedisMovedDataException moved = assertThrows(
                    JedisMovedDataException.class,
                    () -> {
                        for (int i = 0; i < 100; i++) {
                            single.get("key-" + i);
                        }
                    });
            assertEquals(discovery, moved.getTargetNode().getHost());
        }
    }

    @Test
    @Order(7)
    void cleanup() throws Exception {
        for (String id : new String[]{secondClusterId, shardedClusterId}) {
            if (id != null) {
                String delete = given().when().delete("/20220315/redisClusters/" + id)
                    .then().statusCode(202).extract().header("opc-work-request-id");
                awaitWorkRequest(delete);
                assertTrue(dockerPs(id).isEmpty());
            }
        }
    }

    // ── Helpers ────────────────────────────────────────────────────────────────

    private Response create(String displayName) {
        return given().contentType("application/json").body(details(displayName))
            .when().post("/20220315/redisClusters")
            .then().statusCode(200)
                .header("opc-work-request-id", notNullValue())
                .extract().response();
    }

    private Map<String, Object> details(String displayName) {
        Map<String, Object> details = new HashMap<>();
        details.put("displayName", displayName);
        details.put("compartmentId", compartment);
        details.put("nodeCount", 1);
        details.put("softwareVersion", "VALKEY_8_1");
        details.put("nodeMemoryInGBs", 2);
        details.put("subnetId", network.subnetId());
        return details;
    }

    /** A TLS context that trusts only the CA floci-oci issues sidecar certificates from. */
    private static SSLContext trustingSidecarCa() throws Exception {
        String pem = given().when().get("/_floci/sidecar-ca").then().statusCode(200).extract().asString();
        Certificate ca = CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(pem.getBytes(StandardCharsets.US_ASCII)));
        KeyStore trust = KeyStore.getInstance(KeyStore.getDefaultType());
        trust.load(null, null);
        trust.setCertificateEntry("floci-oci-sidecar-ca", ca);
        TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init(trust);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, factory.getTrustManagers(), null);
        return context;
    }

    /** One inline RESP command over TLS, verifying the server's name; the first line of the reply. */
    private static String sendTls(SSLSocketFactory factory, String host, int port, String command) throws Exception {
        try (Socket plain = new Socket()) {
            plain.connect(new InetSocketAddress(host, port), 5000);
            SSLSocket socket = (SSLSocket) factory.createSocket(plain, host, port, true);
            SSLParameters parameters = socket.getSSLParameters();
            parameters.setEndpointIdentificationAlgorithm("HTTPS");
            socket.setSSLParameters(parameters);
            socket.setSoTimeout(5000);
            socket.startHandshake();
            OutputStream out = socket.getOutputStream();
            out.write((command + "\r\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
            BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            return in.readLine();
        }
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

    private String onlyContainer(String id) throws Exception {
        List<String> containers = dockerPs(id);
        assertEquals(1, containers.size(), "one container per non-sharded cluster");
        return containers.getFirst();
    }

    private static String containerName(String container) {
        try {
            Process inspect = new ProcessBuilder("docker", "inspect", "--format", "{{.Name}}", container)
                    .redirectErrorStream(true).start();
            assertTrue(inspect.waitFor(10, TimeUnit.SECONDS));
            return new String(inspect.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        } catch (Exception e) {
            throw new IllegalStateException("Could not inspect " + container, e);
        }
    }

    /** The host port Docker publishes 6379 of a container on. */
    private int publishedPort(String container) throws Exception {
        Process port = new ProcessBuilder("docker", "port", container, "6379/tcp")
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
