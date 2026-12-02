package io.floci.oci.services.apigateway;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import io.floci.oci.testing.TestCompartments;
import io.floci.oci.testing.TestNetworks;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.*;

/** The data plane, reached through a gateway's hostname in the Host header. */
@QuarkusTest
class ApiGatewayDataPlaneRestIntegrationTest {

    /** What the stub backend saw last: method, path and query, and the headers it checks. */
    record Seen(String method, String pathAndQuery, String tenant, String proxyAuthorization, String body) {
    }

    private static final AtomicReference<Seen> SEEN = new AtomicReference<>();
    private static final AtomicReference<Headers> SEEN_HEADERS = new AtomicReference<>();
    private static HttpServer backend;

    private static String compartment;
    private static TestNetworks.Network network;
    private static String host;
    private static String gatewayId;

    @BeforeAll
    static void startBackend() throws IOException {
        backend = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        backend.createContext("/", exchange -> {
            byte[] requestBody = exchange.getRequestBody().readAllBytes();
            String query = exchange.getRequestURI().getRawQuery();
            SEEN.set(new Seen(exchange.getRequestMethod(),
                    exchange.getRequestURI().getRawPath() + (query == null ? "" : "?" + query),
                    exchange.getRequestHeaders().getFirst("X-Tenant"),
                    exchange.getRequestHeaders().getFirst("Proxy-Authorization"),
                    new String(requestBody, StandardCharsets.UTF_8)));
            SEEN_HEADERS.set(exchange.getRequestHeaders());
            if (exchange.getRequestURI().getRawPath().startsWith("/cors")) {
                exchange.getResponseHeaders().add("Access-Control-Allow-Origin", "*");
                exchange.getResponseHeaders().add("Access-Control-Allow-Credentials", "true");
            }
            if (exchange.getRequestURI().getRawPath().startsWith("/conn")) {
                exchange.getResponseHeaders().add("Connection", "X-Backend-Private");
                exchange.getResponseHeaders().add("X-Backend-Private", "hidden");
            }
            byte[] answer = "from backend".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("X-Backend", "stub");
            exchange.getResponseHeaders().add("Content-Type", "text/plain");
            exchange.sendResponseHeaders(201, answer.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(answer);
            }
        });
        backend.start();
    }

    @AfterAll
    static void stopBackend() {
        backend.stop(0);
    }

    @BeforeEach
    void createGateway() {
        if (compartment != null) {
            return;
        }
        compartment = TestCompartments.create("itapigwdata");
        network = TestNetworks.create(compartment);
        Response gateway = given().contentType("application/json")
                .body(Map.of("compartmentId", compartment, "endpointType", "PUBLIC",
                        "subnetId", network.subnetId()))
            .when().post("/20190501/gateways")
            .then().statusCode(200).extract().response();
        gatewayId = gateway.path("id");
        host = gateway.path("hostname");
        String backendUrl = "http://127.0.0.1:" + backend.getAddress().getPort();
        deploy("/v1", Map.of(
                "requestPolicies", Map.of("cors", Map.of("allowedOrigins", List.of("https://app.example"),
                        "allowedMethods", List.of("GET", "POST"), "allowedHeaders", List.of("X-Tenant"),
                        "exposedHeaders", List.of("X-Backend"), "maxAgeInSeconds", 600)),
                "routes", List.of(
                        Map.of("path", "/hello", "methods", List.of("GET"),
                                "backend", Map.of("type", "STOCK_RESPONSE_BACKEND", "status", 200, "body", "hi",
                                        "headers", List.of(Map.of("name", "X-Stock", "value", "yes")))),
                        Map.of("path", "/items/{id}", "methods", List.of("GET", "POST"),
                                "backend", Map.of("type", "HTTP_BACKEND", "url", backendUrl
                                        + "/items/${request.path[id]}/${request.query[state]}"
                                        + "/${request.headers[X-Tenant]}")),
                        Map.of("path", "/cors", "methods", List.of("GET"),
                                "backend", Map.of("type", "HTTP_BACKEND", "url", backendUrl + "/cors")),
                        Map.of("path", "/down", "methods", List.of("GET"),
                                "backend", Map.of("type", "HTTP_BACKEND", "url", "http://127.0.0.1:1/down",
                                        "connectTimeoutInSeconds", 2)),
                        Map.of("path", "/dynamic", "methods", List.of("GET"),
                                "backend", Map.of("type", "DYNAMIC_ROUTING_BACKEND",
                                        "selectionSource", Map.of("type", "SINGLE", "selector", "x"),
                                        "routingBackends", List.of())))));
        deploy("/v3", Map.of("routes", List.of(
                Map.of("path", "/thing", "methods", List.of("GET"),
                        "backend", Map.of("type", "STOCK_RESPONSE_BACKEND", "status", 200, "body", "get"),
                        "requestPolicies", Map.of("cors", Map.of("allowedOrigins", List.of("https://get.example"),
                                "allowedMethods", List.of("GET")))),
                Map.of("path", "/thing", "methods", List.of("DELETE"),
                        "backend", Map.of("type", "STOCK_RESPONSE_BACKEND", "status", 200, "body", "delete"),
                        "requestPolicies", Map.of("cors", Map.of("allowedOrigins", List.of("https://delete.example"),
                                "allowedMethods", List.of("DELETE")))),
                Map.of("path", "/echo", "methods", List.of("DELETE"),
                        "backend", Map.of("type", "HTTP_BACKEND", "url", backendUrl + "/echo")),
                Map.of("path", "/conn", "methods", List.of("GET"),
                        "backend", Map.of("type", "HTTP_BACKEND", "url", backendUrl + "/conn")))));
        deploy("/v2", Map.of("routes", List.of(Map.of("path", "/hello",
                "backend", Map.of("type", "STOCK_RESPONSE_BACKEND", "status", 200, "body", "not ocir")))));
    }

    private static String deploy(String pathPrefix, Map<String, Object> specification) {
        return given().contentType("application/json")
                .body(Map.of("gatewayId", gatewayId, "compartmentId", compartment, "pathPrefix", pathPrefix,
                        "specification", specification))
            .when().post("/20190501/deployments")
            .then().statusCode(200).extract().path("id");
    }

    @Test
    void aStockResponseAnswersAsStored() {
        given().header("Host", host)
            .when().get("/v1/hello")
            .then()
                .statusCode(200)
                .header("X-Stock", "yes")
                .header("opc-request-id", notNullValue())
                .body(equalTo("hi"));
    }

    @Test
    void anUnknownRouteIs404AndAWrongMethod405() {
        given().header("Host", host)
            .when().get("/v1/nothing")
            .then().statusCode(404).body("code", equalTo(404)).body("message", equalTo("Not Found"));
        given().header("Host", host)
            .when().delete("/v1/hello")
            .then().statusCode(405).body("code", equalTo(405));
        given().header("Host", host)
            .when().get("/v9/hello")
            .then().statusCode(404);
        given().header("Host", "aaaaaaaaaaaaaaaaaaaaaaaaaa.apigateway.us-ashburn-1.oci.localhost.floci.io")
            .when().get("/v1/hello")
            .then().statusCode(404).body("code", equalTo(404));
    }

    @Test
    void anHttpBackendGetsTheSubstitutedUrlTheQueryAndNoHopByHopHeaders() {
        given().header("Host", host)
                .header("X-Tenant", "acme")
                .header("Proxy-Authorization", "Basic c2VjcmV0")
                .contentType("text/plain")
                .body("payload")
            .when().post("/v1/items/42?state=ca")
            .then()
                .statusCode(201)
                .header("X-Backend", "stub")
                .body(equalTo("from backend"));

        Seen seen = SEEN.get();
        assertEquals("POST", seen.method());
        assertEquals("/items/42/ca/acme?state=ca", seen.pathAndQuery());
        assertEquals("acme", seen.tenant());
        assertNull(seen.proxyAuthorization(), "Proxy-Authorization is hop-by-hop");
        assertEquals("payload", seen.body());
    }

    @Test
    void anUnreachableBackendIs502() {
        given().header("Host", host)
            .when().get("/v1/down")
            .then().statusCode(502).body("code", equalTo(502)).body("message", equalTo("Bad Gateway"));
    }

    @Test
    void aDynamicRoutingBackendIsStoredButAnswers501() {
        given().header("Host", host)
            .when().get("/v1/dynamic")
            .then().statusCode(501).body("code", equalTo(501));
    }

    @Test
    void aCorsPreflightIsAnsweredFromThePolicy() {
        given().header("Host", host)
                .header("Origin", "https://app.example")
                .header("Access-Control-Request-Method", "POST")
                .header("Access-Control-Request-Headers", "X-Tenant")
            .when().options("/v1/items/1")
            .then()
                .statusCode(204)
                .header("Access-Control-Allow-Origin", "https://app.example")
                .header("Access-Control-Allow-Methods", "GET, POST")
                .header("Access-Control-Allow-Headers", "X-Tenant")
                .header("Access-Control-Max-Age", "600");
        given().header("Host", host)
                .header("Origin", "https://app.example")
            .when().get("/v1/hello")
            .then()
                .statusCode(200)
                .header("Access-Control-Allow-Origin", "https://app.example")
                .header("Access-Control-Expose-Headers", "X-Backend");
        given().header("Host", host)
                .header("Origin", "https://evil.example")
                .header("Access-Control-Request-Method", "GET")
            .when().options("/v1/hello")
            .then()
                .statusCode(204)
                .header("Access-Control-Allow-Origin", nullValue());
    }

    @Test
    void aCorsPreflightTakesThePolicyOfTheRouteServingTheRequestedMethod() {
        given().header("Host", host)
                .header("Origin", "https://delete.example")
                .header("Access-Control-Request-Method", "DELETE")
            .when().options("/v3/thing")
            .then()
                .statusCode(204)
                .header("Access-Control-Allow-Origin", "https://delete.example")
                .header("Access-Control-Allow-Methods", "DELETE");
        given().header("Host", host)
                .header("Origin", "https://get.example")
                .header("Access-Control-Request-Method", "DELETE")
            .when().options("/v3/thing")
            .then()
                .statusCode(204)
                .header("Access-Control-Allow-Origin", nullValue());
        given().header("Host", host)
                .header("Origin", "https://get.example")
                .header("Access-Control-Request-Method", "GET")
            .when().options("/v3/thing")
            .then()
                .statusCode(204)
                .header("Access-Control-Allow-Origin", "https://get.example")
                .header("Access-Control-Allow-Methods", "GET");
    }

    @Test
    void aDeleteForwardsItsBodyAndWorksWithoutOne() {
        given().header("Host", host)
                .contentType("application/json")
                .body("{\"reason\":\"gone\"}")
            .when().delete("/v3/echo")
            .then().statusCode(201).body(equalTo("from backend"));
        assertEquals("DELETE", SEEN.get().method());
        assertEquals("{\"reason\":\"gone\"}", SEEN.get().body());

        given().header("Host", host)
            .when().delete("/v3/echo")
            .then().statusCode(201).body(equalTo("from backend"));
        assertEquals("DELETE", SEEN.get().method());
        assertEquals("", SEEN.get().body());
    }

    @Test
    void headersTheConnectionHeaderNamesAreDroppedBothWays() {
        given().header("Host", host)
                .header("Connection", "keep-alive, X-Client-Private")
                .header("X-Client-Private", "hidden")
                .header("X-Other-Private", "hidden")
                .header("X-Tenant", "acme")
                .header("Connection", "x-other-private")
            .when().get("/v3/conn")
            .then()
                .statusCode(201)
                .header("X-Backend", "stub")
                .header("X-Backend-Private", nullValue());
        Headers seen = SEEN_HEADERS.get();
        assertNull(seen.getFirst("X-Client-Private"), "named by Connection");
        assertNull(seen.getFirst("X-Other-Private"), "named by a second Connection header");
        assertEquals("acme", seen.getFirst("X-Tenant"));
    }

    @Test
    void theGatewayCorsPolicyReplacesTheBackendsCorsHeaders() {
        given().header("Host", host).header("Origin", "https://other.example")
            .when().get("/v1/cors")
            .then().statusCode(201)
                .header("Access-Control-Allow-Origin", nullValue())
                .header("Access-Control-Allow-Credentials", nullValue());

        Response allowed = given().header("Host", host).header("Origin", "https://app.example")
            .when().get("/v1/cors")
            .then().statusCode(201).extract().response();
        assertEquals(List.of("https://app.example"), allowed.headers().getValues("Access-Control-Allow-Origin"));
        assertNull(allowed.header("Access-Control-Allow-Credentials"));
    }

    @Test
    void aGatewayV2PathNeverReachesOcir() {
        given().header("Host", host)
            .when().get("/v2/hello")
            .then().statusCode(200).body(equalTo("not ocir"));
    }

    @Test
    void aFunctionBackendInvokesTheMockFunction() {
        String applicationId = given().contentType("application/json")
                .body(Map.of("compartmentId", compartment, "displayName", "apigw-app",
                        "subnetIds", List.of(network.subnetId())))
            .when().post("/20181201/applications")
            .then().statusCode(200).extract().path("id");
        String functionId = given().contentType("application/json")
                .body(Map.of("applicationId", applicationId, "displayName", "apigw-fn",
                        "image", "iad.ocir.io/tenant/apigw-fn:0.0.1", "memoryInMBs", 256))
            .when().post("/20181201/functions")
            .then().statusCode(200).extract().path("id");
        deploy("/fn", Map.of("routes", List.of(Map.of("path", "/call",
                "backend", Map.of("type", "ORACLE_FUNCTIONS_BACKEND", "functionId", functionId)))));

        given().header("Host", host)
            .when().get("/fn/call")
            .then()
                .statusCode(200)
                .body("message", equalTo("mock invocation of apigw-fn"));

        deploy("/nofn", Map.of("routes", List.of(Map.of("path", "/call",
                "backend", Map.of("type", "ORACLE_FUNCTIONS_BACKEND",
                        "functionId", "ocid1.fnfunc.oc1.iad.missing")))));
        given().header("Host", host)
            .when().get("/nofn/call")
            .then().statusCode(502).body("code", equalTo(502));
    }

    @Test
    void anAuthorizerInFunctionsMockModeAuthenticatesNobody() {
        String applicationId = given().contentType("application/json")
                .body(Map.of("compartmentId", compartment, "displayName", "apigw-auth-app",
                        "subnetIds", List.of(network.subnetId())))
            .when().post("/20181201/applications")
            .then().statusCode(200).extract().path("id");
        String functionId = given().contentType("application/json")
                .body(Map.of("applicationId", applicationId, "displayName", "apigw-authorizer",
                        "image", "iad.ocir.io/tenant/apigw-authorizer:0.0.1", "memoryInMBs", 128))
            .when().post("/20181201/functions")
            .then().statusCode(200).extract().path("id");
        deploy("/authz", Map.of(
                "requestPolicies", Map.of("authentication", Map.of("type", "CUSTOM_AUTHENTICATION",
                        "functionId", functionId, "tokenHeader", "Authorization", "isAnonymousAccessAllowed", true)),
                "routes", List.of(
                        Map.of("path", "/private", "backend", Map.of("type", "STOCK_RESPONSE_BACKEND", "status", 200)),
                        Map.of("path", "/public", "backend",
                                Map.of("type", "STOCK_RESPONSE_BACKEND", "status", 200, "body", "open"),
                                "requestPolicies", Map.of("authorization", Map.of("type", "ANONYMOUS"))))));

        // The mock invocation answers {"message": ...}: no "active", which defaults to false.
        given().header("Host", host).header("Authorization", "Bearer anything")
            .when().get("/authz/private")
            .then().statusCode(401).body("code", equalTo(401));
        given().header("Host", host).header("Authorization", "Bearer anything")
            .when().get("/authz/public")
            .then().statusCode(200).body(equalTo("open"));
    }
}
