package io.floci.oci.services.functions;

import io.floci.oci.testing.TestCompartments;
import io.floci.oci.testing.TestNetworks;
import io.floci.oci.testing.TestServiceLogs;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.*;

import org.junit.jupiter.api.BeforeEach;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Real-sidecar lane: flips {@code mock=false}, starts the shared fnproject/fnserver
 * container and invokes an actual FDK image through it. Skips cleanly when no Docker
 * socket is available (CI without Docker, restricted laptops).
 */
@QuarkusTest
@TestProfile(FunctionsDockerTest.RealFunctionsProfile.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class FunctionsDockerTest {

    private static String compartment;
    private static TestNetworks.Network network;

    private String appId;
    private String fnId;
    private String principalFnId;

    @BeforeEach
    void createTestCompartment() {
        if (compartment == null) {
            compartment = TestCompartments.create("dockerfncompartment");
            network = TestNetworks.create(compartment);
        }
    }

    @BeforeAll
    void requireDockerAndBuildFixture() throws Exception {
        boolean dockerAvailable = false;
        try {
            Process ping = new ProcessBuilder("docker", "info").redirectErrorStream(true).start();
            dockerAvailable = ping.waitFor(5, TimeUnit.SECONDS) && ping.exitValue() == 0;
        } catch (Exception ignored) {
            // No docker CLI or engine: dockerAvailable stays false and the class is skipped.
        }
        assumeTrue(dockerAvailable, "Docker engine / Podman machine not responding — skipping real fnserver tests");

        // Build the FDK fixture image (a current python FDK — old fnproject/hello images
        // predate the http-stream contract and fail against modern fnserver).
        Path context = Path.of(
                getClass().getResource("/fn-hello/Dockerfile").toURI()).getParent();
        Process build = new ProcessBuilder("docker", "build", "--load",
                "-t", "floci-oci-fn-hello:latest", context.toString())
                .redirectErrorStream(true).start();
        String output = new String(build.getInputStream().readAllBytes());
        assumeTrue(build.waitFor() == 0, "fixture image build failed: " + output);
        // A second tag of the same image, for the image update case.
        Process tag = new ProcessBuilder("docker", "tag", "floci-oci-fn-hello:latest", "floci-oci-fn-hello:v2")
                .redirectErrorStream(true).start();
        String tagOutput = new String(tag.getInputStream().readAllBytes());
        assumeTrue(tag.waitFor() == 0, "fixture image tag failed: " + tagOutput);
        // A function that calls Identity with the OCI Python SDK as its resource principal.
        Path principalContext = Path.of(
                getClass().getResource("/fn-resource-principal/Dockerfile").toURI()).getParent();
        Process principalBuild = new ProcessBuilder("docker", "build", "--load",
                "-t", "floci-oci-fn-resource-principal:latest", principalContext.toString())
                .redirectErrorStream(true).start();
        String principalOutput = new String(principalBuild.getInputStream().readAllBytes());
        assumeTrue(principalBuild.waitFor() == 0, "fixture image build failed: " + principalOutput);

        io.restassured.RestAssured.config = io.restassured.RestAssured.config()
                .httpClient(io.restassured.config.HttpClientConfig.httpClientConfig()
                        .setParam("http.socket.timeout", 90000)
                        .setParam("http.connection.timeout", 90000));
    }

    @Test
    @Order(6)
    void aFunctionCallsIdentityAsItsResourcePrincipalInStrictMode() throws Exception {
        principalFnId = given()
                .contentType("application/json")
                .body(Map.of("applicationId", appId,
                        "displayName", "docker-rp-fn-" + System.nanoTime(),
                        "image", "floci-oci-fn-resource-principal:latest",
                        "memoryInMBs", 256, "timeoutInSeconds", 120,
                        "config", Map.of("FLOCI_ENDPOINT", "http://" + hostFromFunctions() + ":" + RestAssured.port)))
            .when().post("/20181201/functions")
            .then().statusCode(200).extract().path("id");

        String body = given()
                .contentType("application/json")
                .body("{}".getBytes())
            .when().post("/20181201/functions/" + principalFnId + "/actions/invoke")
            .then().statusCode(200)
                .extract().asString();

        assertTrue(body.contains("\"compartment\": \"" + compartment + "\""),
                "the function reads its own compartment as its resource principal, got: " + body);
        assertTrue(body.contains("\"tenancy\": \"ocid1.tenancy."), "the token names the tenancy, got: " + body);
    }

    /**
     * Where a function container reaches this test's server. fnserver starts it on Docker's default
     * bridge and adds no host alias: Docker Desktop resolves host.docker.internal by itself, native
     * Linux Docker reaches the host at the bridge gateway.
     */
    private static String hostFromFunctions() throws Exception {
        if (!System.getProperty("os.name", "").toLowerCase().contains("linux")) {
            return "host.docker.internal";
        }
        Process inspect = new ProcessBuilder("docker", "network", "inspect", "bridge",
                "-f", "{{(index .IPAM.Config 0).Gateway}}").redirectErrorStream(true).start();
        String gateway = new String(inspect.getInputStream().readAllBytes()).trim();
        return inspect.waitFor() == 0 && !gateway.isBlank() ? gateway : "172.17.0.1";
    }

    @Test
    @Order(7)
    void cleanUpStateAndSidecar() {
        if (principalFnId != null) {
            given().delete("/20181201/functions/" + principalFnId).then().statusCode(204);
        }
        given().delete("/20181201/functions/" + fnId).then().statusCode(204);
        given().delete("/20181201/applications/" + appId).then().statusCode(204);
        // Stops the fnserver sidecar via Resettable.
        given().post("/_floci-oci/state/reset").then().statusCode(200);
    }

    @Test
    @Order(1)
    void createApplicationAndFunction() {
        appId = given()
                .contentType("application/json")
                .body(Map.of("compartmentId", compartment,
                        "displayName", "docker-app-" + System.nanoTime(),
                        "subnetIds", List.of(network.subnetId())))
            .when().post("/20181201/applications")
            .then().statusCode(200).extract().path("id");

        fnId = given()
                .contentType("application/json")
                .body(Map.of("applicationId", appId,
                        "displayName", "docker-fn-" + System.nanoTime(),
                        // Built in @BeforeAll from src/test/resources/fn-hello (current python FDK).
                        "image", "floci-oci-fn-hello:latest",
                        "memoryInMBs", 128, "timeoutInSeconds", 60))
            .when().post("/20181201/functions")
            .then().statusCode(200).extract().path("id");
    }

    @Test
    @Order(2)
    void whatTheFunctionPrintsReachesTheInvokeLogOfItsApplication() throws Exception {
        TestServiceLogs log = TestServiceLogs.create(compartment, "functions", "invoke", appId);

        given().contentType("application/json").body("{\"name\":\"log\"}".getBytes())
            .when().post("/20181201/functions/" + fnId + "/actions/invoke")
            .then().statusCode(200);

        List<Object> messages = List.of();
        for (int i = 0; i < 40 && !messages.contains("greeting log"); i++) {
            Thread.sleep(500);
            messages = log.entries().stream().map(e -> TestServiceLogs.data(e).get("message")).toList();
        }
        assertTrue(messages.contains("Received function invocation request"), "got: " + messages);
        assertTrue(messages.contains("greeting log"), "got: " + messages);
    }

    @Test
    @Order(2)
    void invokeRunsTheRealImageThroughFnServer() {
        String body = given()
                .contentType("application/json")
                .body("{\"name\":\"floci\"}".getBytes())
            .when().post("/20181201/functions/" + fnId + "/actions/invoke")
            .then().statusCode(200)
                .header("opc-request-id", notNullValue())
                .extract().asString();
        assertTrue(body.contains("Hello floci"),
                "the FDK function should greet the caller by name, got: " + body);
    }

    @Test
    @Order(3)
    void invokeRunsThroughTheNewApiVersionToo() {
        String body = given()
                .contentType("application/json")
                .body("{\"name\":\"v2\"}".getBytes())
            .when().post("/20260325/functions/" + fnId + "/actions/invoke")
            .then().statusCode(200)
                .extract().asString();
        assertTrue(body.contains("Hello v2"), "the FDK function should greet the caller by name, got: " + body);
    }

    @Test
    @Order(4)
    void dryRunNeverExecutes() {
        given()
            .header("is-dry-run", "true")
            .when().post("/20181201/functions/" + fnId + "/actions/invoke")
            .then().statusCode(200);
    }

    @Test
    @Order(5)
    void invokeRunsTheUpdatedImage() {
        given()
                .contentType("application/json")
                .body(Map.of("image", "floci-oci-fn-hello:v2"))
            .when().put("/20181201/functions/" + fnId)
            .then().statusCode(200);

        String body = given()
                .contentType("application/json")
                .body("{\"name\":\"updated\"}".getBytes())
            .when().post("/20181201/functions/" + fnId + "/actions/invoke")
            .then().statusCode(200)
                .extract().asString();
        assertTrue(body.contains("Hello updated"), "the updated function should still run, got: " + body);
    }

    public static class RealFunctionsProfile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            // strict: a resource principal request passes only with a token floci-oci issued.
            return Map.of("floci-oci.services.functions.mock", "false",
                    "floci-oci.auth.signature-verification", "strict");
        }

        @Override
        public String getConfigProfile() {
            return "functions-docker";
        }
    }
}
