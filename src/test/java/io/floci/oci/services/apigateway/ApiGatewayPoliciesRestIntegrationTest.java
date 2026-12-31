package io.floci.oci.services.apigateway;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import io.floci.oci.testing.TestCompartments;
import io.floci.oci.testing.TestNetworks;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** The request and response policies of a deployment, checked by what an HTTP backend receives and a client gets. */
@QuarkusTest
class ApiGatewayPoliciesRestIntegrationTest {

    private static final AtomicReference<URI> SEEN_URI = new AtomicReference<>();
    private static final AtomicReference<Headers> SEEN_HEADERS = new AtomicReference<>();
    private static HttpServer backend;

    private static String compartment;
    private static String host;
    private static String gatewayId;

    @BeforeAll
    static void startBackend() throws IOException {
        backend = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        backend.createContext("/", exchange -> {
            SEEN_URI.set(exchange.getRequestURI());
            SEEN_HEADERS.set(exchange.getRequestHeaders());
            exchange.getResponseHeaders().add("X-Powered-By", "stub/1.0");
            exchange.getResponseHeaders().add("X-Trace", "7");
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        backend.start();
    }

    @AfterAll
    static void stopBackend() {
        backend.stop(0);
    }

    @BeforeEach
    void createGateway() {
        SEEN_URI.set(null);
        if (compartment != null) {
            return;
        }
        compartment = TestCompartments.create("itapigwpolicies");
        Response gateway = given().contentType("application/json")
                .body(Map.of("compartmentId", compartment, "endpointType", "PUBLIC",
                        "subnetId", TestNetworks.create(compartment).subnetId()))
            .when().post("/20190501/gateways")
            .then().statusCode(200).extract().response();
        gatewayId = gateway.path("id");
        host = gateway.path("hostname");
    }

    private static void deploy(String pathPrefix, Map<String, Object> requestPolicies, Map<String, Object> route) {
        given().contentType("application/json")
                .body(Map.of("gatewayId", gatewayId, "compartmentId", compartment, "pathPrefix", pathPrefix,
                        "specification", Map.of("requestPolicies", requestPolicies, "routes", List.of(route))))
            .when().post("/20190501/deployments")
            .then().statusCode(200);
    }

    private static Map<String, Object> route(Map<String, Object> requestPolicies, Map<String, Object> responsePolicies) {
        return Map.of("path", "/r/{region}", "methods", List.of("ANY"),
                "backend", Map.of("type", "HTTP_BACKEND",
                        "url", "http://127.0.0.1:" + backend.getAddress().getPort() + "/api"),
                "requestPolicies", requestPolicies, "responsePolicies", responsePolicies);
    }

    private static RequestSpecification call() {
        return given().header("Host", host).urlEncodingEnabled(false);
    }

    private static Map<String, Object> items(Object... items) {
        return Map.of("items", List.of(items));
    }

    @Test
    void theBackendGetsTheTransformedRequestAndTheClientTheTransformedResponse() {
        deploy("/transform", Map.of(), route(
                Map.of("headerTransformations", Map.of(
                                "setHeaders", items(Map.of("name", "X-Region",
                                        "values", List.of("${request.path[region]}-${request.headers[X-Tenant]}"))),
                                "renameHeaders", items(Map.of("from", "X-Username", "to", "X-User-ID")),
                                "filterHeaders", Map.of("type", "BLOCK",
                                        "items", List.of(Map.of("name", "X-Tenant")))),
                        "queryParameterTransformations", Map.of(
                                "setQueryParameters", items(
                                        Map.of("name", "tenant", "values", List.of("${request.headers[X-Tenant]}")),
                                        Map.of("name", "copy", "values", List.of("${request.query[city]}")),
                                        Map.of("name", "place", "values", List.of("${request.path[region]}"))),
                                "renameQueryParameters", items(Map.of("from", "q", "to", "search")),
                                "filterQueryParameters", Map.of("type", "BLOCK",
                                        "items", List.of(Map.of("name", "debug"))))),
                Map.of("headerTransformations", Map.of(
                        "filterHeaders", Map.of("type", "BLOCK", "items", List.of(Map.of("name", "x-powered-by"))),
                        "renameHeaders", items(Map.of("from", "X-Trace", "to", "X-Request")),
                        "setHeaders", items(Map.of("name", "X-Via", "values", List.of("gateway")))))));

        call().header("X-Tenant", "a&b").header("X-Username", "ana")
            .when().get("/transform/r/west&debug=1?city=S%C3%A3o%20Paulo&q=1&q=2&debug")
            .then()
                .statusCode(200)
                .header("X-Powered-By", nullValue())
                .header("X-Trace", nullValue())
                .header("X-Request", equalTo("7"))
                .header("X-Via", equalTo("gateway"));

        assertEquals("/api?city=S%C3%A3o%20Paulo&search=1&search=2&tenant=a%26b&copy=S%C3%A3o%20Paulo&place=west%26debug=1",
                SEEN_URI.get().toString());
        assertEquals("west&debug=1-a&b", SEEN_HEADERS.get().getFirst("X-Region"));
        assertEquals("ana", SEEN_HEADERS.get().getFirst("X-User-ID"));
        assertNull(SEEN_HEADERS.get().getFirst("X-Username"));
        assertNull(SEEN_HEADERS.get().getFirst("X-Tenant"));
    }

    private static Map<String, Object> validations(String mode) {
        return Map.of(
                "headerValidations", Map.of("validationMode", mode,
                        "headers", List.of(Map.of("name", "X-Username", "required", true),
                                Map.of("name", "X-Optional", "required", false))),
                "queryParameterValidations", Map.of("validationMode", mode,
                        "parameters", List.of(Map.of("name", "state", "required", true))),
                "bodyValidation", Map.of("validationMode", mode, "required", true,
                        "content", Map.of("application/json", Map.of("validationType", "NONE"),
                                "text/*", Map.of("validationType", "NONE"))));
    }

    @Test
    void anInvalidRequestNeverReachesTheBackend() {
        deploy("/enforcing", Map.of(), route(validations("ENFORCING"), Map.of()));

        call().contentType("application/json").body("{}")
            .when().post("/enforcing/r/west?state=ca")
            .then().statusCode(400).body("code", equalTo(400)).body("message", equalTo("Bad Request"));
        call().header("X-Username", "ana").contentType("application/json").body("{}")
            .when().post("/enforcing/r/west")
            .then().statusCode(400);
        call().header("X-Username", "ana")
            .when().post("/enforcing/r/west?state=ca")
            .then().statusCode(400);
        call().header("X-Username", "ana").contentType("application/xml").body("<a/>")
            .when().post("/enforcing/r/west?state=ca")
            .then().statusCode(415);
        call().header("X-Username", "ana").header("Content-Type", "text").body(new byte[] {1})
            .when().post("/enforcing/r/west?state=ca")
            .then().statusCode(415);
        assertNull(SEEN_URI.get());

        call().header("x-username", "ana").contentType("text/csv; charset=utf-8").body("a,b")
            .when().post("/enforcing/r/west?State=ca")
            .then().statusCode(200);
    }

    @Test
    void aBodyThatIsNotRequiredMayBeAbsentOrOfAnotherType() {
        deploy("/optional", Map.of(), route(Map.of("bodyValidation", Map.of(
                "content", Map.of("application/json", Map.of("validationType", "NONE")))), Map.of()));

        call().when().post("/optional/r/west").then().statusCode(200);
        call().contentType("application/json").body("{}").when().post("/optional/r/west").then().statusCode(200);
        call().contentType("application/xml").body("<a/>").when().post("/optional/r/west").then().statusCode(200);
    }

    @Test
    void aPermissiveValidationLetsTheRequestThrough() {
        deploy("/permissive", Map.of(), route(validations("PERMISSIVE"), Map.of()));

        call().when().get("/permissive/r/west").then().statusCode(200);
    }

    @Test
    void aRequestOverTheRateLimitIs429WithCorsAndRetryAfter() {
        deploy("/limited", Map.of(
                        "rateLimiting", Map.of("rateKey", "TOTAL", "rateInRequestsPerSecond", 1),
                        "cors", Map.of("allowedOrigins", List.of("*"))),
                route(Map.of(), Map.of()));

        Response refused = null;
        for (int i = 0; i < 20 && (refused == null || refused.statusCode() == 200); i++) {
            refused = call().header("Origin", "https://app.example").when().get("/limited/r/west");
        }

        refused.then()
                .statusCode(429)
                .header("Retry-After", equalTo("1"))
                .header("Access-Control-Allow-Origin", equalTo("*"))
                .body("message", equalTo("Too Many Requests"));
    }

    @Test
    void anInvalidPolicyIsRefusedWhenTheDeploymentIsCreated() {
        for (Map<String, Object> rateLimiting : List.<Map<String, Object>>of(
                Map.of("rateKey", "TOTAL"),
                Map.of("rateKey", "USER", "rateInRequestsPerSecond", 1),
                Map.of("rateKey", "TOTAL", "rateInRequestsPerSecond", 0))) {
            given().contentType("application/json")
                    .body(Map.of("gatewayId", gatewayId, "compartmentId", compartment, "pathPrefix", "/bad",
                            "specification", Map.of("requestPolicies", Map.of("rateLimiting", rateLimiting),
                                    "routes", List.of(route(Map.of(), Map.of())))))
                .when().post("/20190501/deployments")
                .then().statusCode(400);
        }
        given().contentType("application/json")
                .body(Map.of("gatewayId", gatewayId, "compartmentId", compartment, "pathPrefix", "/bad",
                        "specification", Map.of("routes", List.of(route(Map.of("headerValidations", Map.of(
                                "headers", List.of(Map.of("name", "X-A", "required", "true")))), Map.of())))))
            .when().post("/20190501/deployments")
            .then().statusCode(400);
    }
}
