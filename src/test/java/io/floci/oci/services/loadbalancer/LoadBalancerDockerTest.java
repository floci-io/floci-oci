package io.floci.oci.services.loadbalancer;

import io.floci.oci.testing.TestCompartments;
import io.floci.oci.testing.TestNetworks;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A listener in front of a real container: busybox httpd publishes its port on the host loopback,
 * the backend points at it, and the listener's host port serves the container's page. Skips
 * cleanly when no Docker engine answers.
 */
@QuarkusTest
@TestProfile(LoadBalancerDockerTest.RealLoadBalancerProfile.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class LoadBalancerDockerTest {

    private static final String API = "/20170115";
    private static final Duration WAIT = Duration.ofSeconds(60);

    public static class RealLoadBalancerProfile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci-oci.services.loadbalancer.mock", "false");
        }
    }

    @Inject
    LoadBalancerDataPlane dataPlane;

    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private final String containerName = "floci-oci-lb-test-" + UUID.randomUUID().toString().substring(0, 8);
    private String compartment;
    private TestNetworks.Network network;
    private String loadBalancerId;
    private int backendPort;

    @BeforeAll
    void requireDocker() throws Exception {
        boolean dockerAvailable = false;
        try {
            Process ping = new ProcessBuilder("docker", "info").redirectErrorStream(true).start();
            dockerAvailable = ping.waitFor(5, TimeUnit.SECONDS) && ping.exitValue() == 0;
        } catch (Exception ignored) {
            // No docker CLI or engine: dockerAvailable stays false and the class is skipped.
        }
        assumeTrue(dockerAvailable, "Docker engine not responding: skipping the real-container load balancer test");
    }

    @BeforeEach
    void createNetwork() {
        if (compartment == null) {
            compartment = TestCompartments.create("lbDocker");
            network = TestNetworks.create(compartment);
        }
    }

    private static String docker(String... args) throws Exception {
        List<String> command = new ArrayList<>(List.of("docker"));
        command.addAll(List.of(args));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(process.waitFor(180, TimeUnit.SECONDS), "docker " + String.join(" ", args) + " timed out");
        return output;
    }

    @Test
    @Order(1)
    void aListenerServesTheContainersPage() throws Exception {
        docker("run", "-d", "--name", containerName, "-p", "127.0.0.1::8080", "busybox:1.36", "sh", "-c",
                "mkdir -p /www && echo from-the-container > /www/index.html && exec httpd -f -p 8080 -h /www");
        String mapping = docker("port", containerName, "8080/tcp").lines().findFirst().orElse("").trim();
        assertTrue(mapping.contains(":"), "docker port: " + mapping);
        backendPort = Integer.parseInt(mapping.substring(mapping.lastIndexOf(':') + 1));

        Map<String, Object> details = new HashMap<>();
        details.put("compartmentId", compartment);
        details.put("displayName", "lb-docker");
        details.put("shapeName", "flexible");
        details.put("shapeDetails", Map.of("minimumBandwidthInMbps", 10, "maximumBandwidthInMbps", 10));
        details.put("subnetIds", List.of(network.subnetId()));
        details.put("backendSets", Map.of("web", Map.of("policy", "ROUND_ROBIN",
                "healthChecker", Map.of("protocol", "HTTP", "urlPath", "/index.html", "retries", 1,
                        "intervalInMillis", 500),
                "backends", List.of(Map.of("ipAddress", "127.0.0.1", "port", backendPort)))));
        details.put("listeners", Map.of("http", Map.of("defaultBackendSetName", "web", "port", 80,
                "protocol", "HTTP")));
        String workRequestId = given().contentType("application/json").body(details)
            .when().post(API + "/loadBalancers")
            .then().statusCode(204).extract().header("opc-work-request-id");
        loadBalancerId = given().when().get(API + "/loadBalancerWorkRequests/" + workRequestId)
            .then().statusCode(200).extract().path("loadBalancerId");
        int hostPort = dataPlane.hostPort(loadBalancerId, "http").orElseThrow();

        await().atMost(WAIT).until(() -> {
            try {
                HttpResponse<String> response = client.send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + hostPort + "/index.html"))
                        .timeout(Duration.ofSeconds(5)).build(), HttpResponse.BodyHandlers.ofString());
                return response.statusCode() == 200 && response.body().contains("from-the-container");
            } catch (IOException e) {
                return false;
            }
        });
    }

    @Test
    @Order(2)
    void theContainerReadsHealthy() {
        await().atMost(WAIT).until(() -> "OK".equals(given().urlEncodingEnabled(false).when()
            .get(API + "/loadBalancers/" + loadBalancerId + "/backendSets/web/backends/127.0.0.1%3A" + backendPort
                    + "/health")
            .then().statusCode(200).extract().path("status")));
        await().atMost(WAIT).until(() -> "OK".equals(given().when()
            .get(API + "/loadBalancers/" + loadBalancerId + "/health")
            .then().statusCode(200).extract().path("status")));
    }

    @Test
    @Order(3)
    void cleanup() throws Exception {
        if (loadBalancerId != null) {
            given().contentType("application/json").body(Map.of())
                .when().delete(API + "/loadBalancers/" + loadBalancerId)
                .then().statusCode(204);
            assertTrue(dataPlane.hostPort(loadBalancerId, "http").isEmpty());
        }
        docker("rm", "-f", containerName);
    }
}
