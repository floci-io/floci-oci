package io.floci.oci.services.apigateway;

import io.floci.oci.testing.TestCompartments;
import io.floci.oci.testing.TestNetworks;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.config.HttpClientConfig;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Real-sidecar lane for an ORACLE_FUNCTIONS_BACKEND route: flips Functions to {@code mock=false},
 * so a request to the gateway's hostname runs a real FDK image in fnserver. The function reads the
 * HTTP context the gateway sends and answers 201 with a header of its own, which proves the
 * {@code Fn-Http-*} encoding both ways. The same function then serves as a CUSTOM_AUTHENTICATION
 * authorizer for a second deployment. Skips when no Docker engine answers.
 */
@QuarkusTest
@TestProfile(ApiGatewayFunctionsDockerTest.RealFunctionsProfile.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ApiGatewayFunctionsDockerTest {

    private static final String IMAGE = "floci-oci-fn-gateway:latest";

    private String compartment;
    private TestNetworks.Network network;
    private String applicationId;
    private String functionId;
    private String gatewayId;
    private String deploymentId;
    private String secureDeploymentId;
    private String host;

    @BeforeAll
    void requireDockerAndBuildFixture() throws Exception {
        boolean dockerAvailable = false;
        try {
            Process ping = new ProcessBuilder("docker", "info").redirectErrorStream(true).start();
            dockerAvailable = ping.waitFor(5, TimeUnit.SECONDS) && ping.exitValue() == 0;
        } catch (Exception ignored) {
            // No docker CLI or engine: dockerAvailable stays false and the class is skipped.
        }
        assumeTrue(dockerAvailable, "Docker engine not responding, skipping the real fnserver gateway tests");

        Path context = Path.of(getClass().getResource("/fn-gateway/Dockerfile").toURI()).getParent();
        Process build = new ProcessBuilder("docker", "build", "--load", "-t", IMAGE, context.toString())
                .redirectErrorStream(true).start();
        String output = new String(build.getInputStream().readAllBytes());
        assumeTrue(build.waitFor() == 0, "fixture image build failed: " + output);

        RestAssured.config = RestAssured.config().httpClient(HttpClientConfig.httpClientConfig()
                .setParam("http.socket.timeout", 120000)
                .setParam("http.connection.timeout", 120000));
    }

    @Test
    @Order(1)
    void createTheFunctionAndAGatewayInFrontOfIt() {
        compartment = TestCompartments.create("dockerapigw");
        network = TestNetworks.create(compartment);
        applicationId = given().contentType("application/json")
                .body(Map.of("compartmentId", compartment, "displayName", "apigw-docker-app-" + System.nanoTime(),
                        "subnetIds", List.of(network.subnetId())))
            .when().post("/20181201/applications")
            .then().statusCode(200).extract().path("id");
        functionId = given().contentType("application/json")
                .body(Map.of("applicationId", applicationId, "displayName", "apigw-docker-fn-" + System.nanoTime(),
                        "image", IMAGE, "memoryInMBs", 128, "timeoutInSeconds", 60))
            .when().post("/20181201/functions")
            .then().statusCode(200).extract().path("id");
        Response gateway = given().contentType("application/json")
                .body(Map.of("compartmentId", compartment, "endpointType", "PUBLIC",
                        "subnetId", network.subnetId()))
            .when().post("/20190501/gateways")
            .then().statusCode(200).extract().response();
        gatewayId = gateway.path("id");
        host = gateway.path("hostname");
        deploymentId = given().contentType("application/json")
                .body(Map.of("gatewayId", gatewayId, "compartmentId", compartment, "pathPrefix", "/api",
                        "specification", Map.of("routes", List.of(Map.of("path", "/greet/{name}",
                                "methods", List.of("POST"),
                                "backend", Map.of("type", "ORACLE_FUNCTIONS_BACKEND",
                                        "functionId", functionId))))))
            .when().post("/20190501/deployments")
            .then().statusCode(200).extract().path("id");
    }

    @Test
    @Order(2)
    void aRequestToTheGatewayRunsTheFunctionWithItsHttpContext() {
        given().header("Host", host)
                .header("X-Tenant", "acme")
                .contentType("text/plain")
                .body("hello")
            .when().post("/api/greet/floci?lang=en")
            .then()
                .statusCode(201)
                .header("X-Fn", "gateway")
                .body("method", equalTo("POST"))
                .body("url", containsString("/api/greet/floci?lang=en"))
                .body("tenant", containsString("acme"))
                .body("payload", equalTo("hello"));
    }

    @Test
    @Order(3)
    void theFunctionAuthorizesRequestsToASecuredDeployment() {
        secureDeploymentId = given().contentType("application/json")
                .body(Map.of("gatewayId", gatewayId, "compartmentId", compartment, "pathPrefix", "/secure",
                        "specification", Map.of(
                                "requestPolicies", Map.of("authentication", Map.of("type", "CUSTOM_AUTHENTICATION",
                                        "functionId", functionId, "tokenHeader", "X-Api-Key")),
                                "routes", List.of(
                                        Map.of("path", "/greet", "methods", List.of("POST"),
                                                "backend", Map.of("type", "ORACLE_FUNCTIONS_BACKEND",
                                                        "functionId", functionId),
                                                "requestPolicies", Map.of("authorization", Map.of("type", "ANY_OF",
                                                        "allowedScope", List.of("read:greet")))),
                                        Map.of("path", "/admin", "methods", List.of("GET"),
                                                "backend", Map.of("type", "STOCK_RESPONSE_BACKEND", "status", 200),
                                                "requestPolicies", Map.of("authorization", Map.of("type", "ANY_OF",
                                                        "allowedScope", List.of("admin"))))))))
            .when().post("/20190501/deployments")
            .then().statusCode(200).extract().path("id");

        given().header("Host", host).contentType("text/plain").body("hello")
            .when().post("/secure/greet")
            .then().statusCode(401);
        given().header("Host", host).header("X-Api-Key", "wrong").contentType("text/plain").body("hello")
            .when().post("/secure/greet")
            .then().statusCode(401).header("WWW-Authenticate", "Bearer realm=\"fn-gateway\"");
        given().header("Host", host).header("X-Api-Key", "let-me-in").contentType("text/plain").body("hello")
            .when().post("/secure/greet")
            .then().statusCode(201).header("X-Fn", "gateway").body("payload", equalTo("hello"));
        given().header("Host", host).header("X-Api-Key", "let-me-in")
            .when().get("/secure/admin")
            .then().statusCode(403);
    }

    @Test
    @Order(4)
    void cleanUpStateAndSidecar() {
        given().delete("/20190501/deployments/" + secureDeploymentId).then().statusCode(202);
        given().delete("/20190501/deployments/" + deploymentId).then().statusCode(202);
        given().delete("/20190501/gateways/" + gatewayId).then().statusCode(202);
        given().delete("/20181201/functions/" + functionId).then().statusCode(204);
        given().delete("/20181201/applications/" + applicationId).then().statusCode(204);
        // Stops the fnserver sidecar via Resettable.
        given().post("/_floci-oci/state/reset").then().statusCode(200);
    }

    public static class RealFunctionsProfile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci-oci.services.functions.mock", "false");
        }

        @Override
        public String getConfigProfile() {
            return "functions-docker";
        }
    }
}
