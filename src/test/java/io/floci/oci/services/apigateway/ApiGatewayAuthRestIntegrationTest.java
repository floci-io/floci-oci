package io.floci.oci.services.apigateway;

import com.sun.net.httpserver.HttpServer;
import io.floci.oci.core.common.FunctionInvoker;
import io.floci.oci.core.common.JacksonConfig;
import io.floci.oci.services.functions.FunctionsService;
import io.floci.oci.testing.TestCompartments;
import io.floci.oci.testing.TestNetworks;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/**
 * Authentication and route authorization on the data plane: JWT and token policies against static
 * and remote keys, and authorizer functions, here through a mocked Functions service so the test
 * controls the authorizer's answer.
 */
@QuarkusTest
class ApiGatewayAuthRestIntegrationTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String AUTHORIZER = "ocid1.fnfunc.oc1.iad.itauthorizer";
    private static final KeyPair KEYS = TestJwts.rsa();
    private static final KeyPair REMOTE_KEYS = TestJwts.rsa();
    private static final KeyPair STRANGER = TestJwts.rsa();

    private static final AtomicReference<String> SEEN_PATH = new AtomicReference<>();
    private static final List<Map<String, Object>> AUTHORIZER_INPUTS = new CopyOnWriteArrayList<>();
    private static HttpServer server;
    private static String backendUrl;

    private static String compartment;
    private static String gatewayId;
    private static String host;

    @InjectMock
    FunctionsService functions;

    @BeforeAll
    static void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/jwks", exchange -> {
            byte[] jwks = MAPPER.writeValueAsBytes(Map.of("keys", List.of(TestJwts.jwk(REMOTE_KEYS, "remote"))));
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, jwks.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(jwks);
            }
        });
        server.createContext("/echo", exchange -> {
            SEEN_PATH.set(exchange.getRequestURI().getRawPath());
            byte[] answer = "from backend".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, answer.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(answer);
            }
        });
        server.start();
        backendUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterAll
    static void stopServer() {
        server.stop(0);
    }

    @BeforeEach
    void setUp() throws Exception {
        when(functions.invokeHttp(eq(AUTHORIZER), anyString(), anyString(), anyMap(), any()))
                .thenAnswer(invocation -> authorizer(invocation.getArgument(4)));
        if (compartment != null) {
            return;
        }
        compartment = TestCompartments.create("itapigwauth");
        TestNetworks.Network network = TestNetworks.create(compartment);
        Response gateway = given().contentType("application/json")
                .body(Map.of("compartmentId", compartment, "endpointType", "PUBLIC", "subnetId", network.subnetId()))
            .when().post("/20190501/gateways")
            .then().statusCode(200).extract().response();
        gatewayId = gateway.path("id");
        host = gateway.path("hostname");

        deploy("/jwt", Map.of(
                "requestPolicies", Map.of("authentication", Map.of("type", "TOKEN_AUTHENTICATION",
                        "tokenHeader", "Authorization", "tokenAuthScheme", "Bearer",
                        "isAnonymousAccessAllowed", true,
                        "validationPolicy", Map.of("type", "STATIC_KEYS", "keys", List.of(TestJwts.jwk(KEYS, "k1")),
                                "additionalValidationPolicy", Map.of("issuers", List.of(TestJwts.ISSUER),
                                        "audiences", List.of(TestJwts.AUDIENCE))))),
                "routes", List.of(
                        Map.of("path", "/items", "methods", List.of("GET"),
                                "backend", Map.of("type", "HTTP_BACKEND",
                                        "url", backendUrl + "/echo/${request.auth[sub]}/${request.auth[region]}")),
                        Map.of("path", "/admin", "methods", List.of("GET"),
                                "backend", stock("admin"),
                                "requestPolicies", Map.of("authorization",
                                        Map.of("type", "ANY_OF", "allowedScope", List.of("admin")))),
                        Map.of("path", "/public", "methods", List.of("GET"), "backend", stock("public"),
                                "requestPolicies", Map.of("authorization", Map.of("type", "ANONYMOUS"))))));
        deploy("/legacy", Map.of(
                "requestPolicies", Map.of("authentication", Map.of("type", "JWT_AUTHENTICATION",
                        "tokenQueryParam", "access_token", "issuers", List.of(TestJwts.ISSUER),
                        "audiences", List.of(TestJwts.AUDIENCE),
                        "publicKeys", Map.of("type", "REMOTE_JWKS", "uri", backendUrl + "/jwks"),
                        "verifyClaims", List.of(Map.of("key", "tenant", "values", List.of("acme"), "isRequired", true)))),
                "routes", List.of(Map.of("path", "/items", "backend", stock("legacy")))));
        deploy("/nojwks", Map.of(
                "requestPolicies", Map.of("authentication", Map.of("type", "TOKEN_AUTHENTICATION",
                        "tokenHeader", "Authorization", "tokenAuthScheme", "Bearer",
                        "validationPolicy", Map.of("type", "REMOTE_JWKS", "uri", "http://127.0.0.1:1/jwks"))),
                "routes", List.of(Map.of("path", "/items", "backend", stock("unreachable")))));
        deploy("/pem", Map.of(
                "requestPolicies", Map.of("authentication", Map.of("type", "TOKEN_AUTHENTICATION",
                        "tokenHeader", "X-Token",
                        "validationPolicy", Map.of("type", "STATIC_KEYS",
                                "keys", List.of(Map.of("format", "PEM", "kid", "pem", "key", TestJwts.pem(KEYS)))),
                        "validationFailurePolicy", Map.of("type", "MODIFY_RESPONSE", "responseCode", "418",
                                "responseMessage", "no entry for ${request.headers[X-Who]}",
                                "responseHeaderTransformations", Map.of("setHeaders", Map.of("items",
                                        List.of(Map.of("name", "X-Failure", "values", List.of("yes")))))))),
                "routes", List.of(
                        Map.of("path", "/x", "backend", stock("pem")),
                        Map.of("path", "/open", "backend", stock("open"),
                                "requestPolicies", Map.of("authorization", Map.of("type", "ANONYMOUS"))))));
        deploy("/custom", Map.of(
                "requestPolicies", Map.of("authentication", Map.of("type", "CUSTOM_AUTHENTICATION",
                        "functionId", AUTHORIZER, "tokenHeader", "X-Api-Key")),
                "routes", List.of(
                        Map.of("path", "/items", "backend", Map.of("type", "HTTP_BACKEND",
                                        "url", backendUrl + "/echo/${request.auth[region]}"),
                                "requestPolicies", Map.of("authorization",
                                        Map.of("type", "ANY_OF", "allowedScope", List.of("read:items", "list:items")))),
                        Map.of("path", "/write", "backend", stock("write"),
                                "requestPolicies", Map.of("authorization",
                                        Map.of("type", "ANY_OF", "allowedScope", List.of("write:items")))))));
        deploy("/multi", Map.of(
                "requestPolicies", Map.of("authentication", Map.of("type", "CUSTOM_AUTHENTICATION",
                        "functionId", AUTHORIZER,
                        "parameters", Map.of("apikey", "request.headers[X-Api-Key]", "state", "request.query[state]"),
                        "validationFailurePolicy", Map.of("type", "MODIFY_RESPONSE",
                                "responseCode", "request.auth[responseCode]"))),
                "routes", List.of(Map.of("path", "/x", "backend", stock("multi")))));
    }

    /** The test authorizer: the token, or the {@code apikey} argument, decides its answer. */
    private static FunctionInvoker.HttpResult authorizer(byte[] body) throws IOException {
        Map<String, Object> input = MAPPER.readValue(body, new TypeReference<>() {});
        AUTHORIZER_INPUTS.add(input);
        Object credential = "TOKEN".equals(input.get("type")) ? input.get("token")
                : ((Map<?, ?>) input.get("data")).get("apikey");
        Map<String, Object> answer = new LinkedHashMap<>();
        if (credential instanceof String text && text.startsWith("good")) {
            answer.put("active", true);
            answer.put("scope", "read:items other");
            answer.put("expiresAt", Instant.now().plusSeconds(600).toString());
            answer.put("context", Map.of("region", "west"));
        } else if ("broken".equals(credential)) {
            return new FunctionInvoker.HttpResult(500, Map.of(), new byte[0]);
        } else {
            answer.put("active", false);
            answer.put("wwwAuthenticate", "Bearer realm=\"floci\"");
            answer.put("context", Map.of("responseCode", "429"));
        }
        return new FunctionInvoker.HttpResult(200, Map.of("Content-Type", List.of("application/json")),
                MAPPER.writeValueAsBytes(answer));
    }

    private static Map<String, Object> stock(String body) {
        return Map.of("type", "STOCK_RESPONSE_BACKEND", "status", 200, "body", body);
    }

    private static void deploy(String pathPrefix, Map<String, Object> specification) {
        given().contentType("application/json")
                .body(Map.of("gatewayId", gatewayId, "compartmentId", compartment, "pathPrefix", pathPrefix,
                        "specification", specification))
            .when().post("/20190501/deployments")
            .then().statusCode(200);
    }

    private static String token(Map<String, Object> extra) {
        Map<String, Object> claims = TestJwts.claims();
        claims.putAll(extra);
        return TestJwts.sign(KEYS, "k1", claims);
    }

    @Test
    void aValidTokenReachesTheBackendWithItsClaimsInRequestAuth() {
        given().header("Host", host).header("Authorization", "Bearer " + token(Map.of("region", "west")))
            .when().get("/jwt/items")
            .then().statusCode(200).body(equalTo("from backend"));
        assertEquals("/echo/jdoe/west", SEEN_PATH.get());
    }

    @Test
    void aMissingTokenIs401WithWwwAuthenticate() {
        given().header("Host", host)
            .when().get("/jwt/items")
            .then()
                .statusCode(401)
                .header("WWW-Authenticate", "Bearer")
                .header("opc-request-id", notNullValue())
                .body("code", equalTo(401))
                .body("message", equalTo("Unauthorized"));
    }

    @Test
    void expiredForeignAndMisaddressedTokensAre401() {
        long past = Instant.now().getEpochSecond() - 60;
        List<String> rejected = new ArrayList<>(List.of(
                token(Map.of("exp", past)),
                token(Map.of("aud", "someone-else")),
                token(Map.of("iss", "https://evil.example")),
                TestJwts.sign(STRANGER, "k1", TestJwts.claims()),
                "not-a-jwt",
                "bnVsbA.e30.AA"));
        for (String token : rejected) {
            given().header("Host", host).header("Authorization", "Bearer " + token)
                .when().get("/jwt/items")
                .then()
                    .statusCode(401)
                    .header("WWW-Authenticate", "Bearer error=\"invalid_token\"");
        }
        given().header("Host", host).header("Authorization", "Basic " + token(Map.of()))
            .when().get("/jwt/items")
            .then().statusCode(401).header("WWW-Authenticate", "Bearer");
    }

    @Test
    void anyOfScopesAreEnforced() {
        given().header("Host", host).header("Authorization", "Bearer " + token(Map.of("scope", "read admin")))
            .when().get("/jwt/admin")
            .then().statusCode(200).body(equalTo("admin"));
        given().header("Host", host).header("Authorization", "Bearer " + token(Map.of("scope", List.of("read"))))
            .when().get("/jwt/admin")
            .then().statusCode(403).body("code", equalTo(403)).body("message", equalTo("Forbidden"));
        given().header("Host", host).header("Authorization", "Bearer " + token(Map.of()))
            .when().get("/jwt/admin")
            .then().statusCode(403);
    }

    @Test
    void anonymousRoutesNeedIsAnonymousAccessAllowed() {
        given().header("Host", host)
            .when().get("/jwt/public")
            .then().statusCode(200).body(equalTo("public"));
        given().header("Host", host).header("Authorization", "Bearer expired.or.garbage")
            .when().get("/jwt/public")
            .then().statusCode(200);
        given().header("Host", host).header("X-Who", "jdoe")
            .when().get("/pem/open")
            .then()
                .statusCode(418)
                .header("X-Failure", "yes")
                .body(equalTo("no entry for jdoe"));
    }

    @Test
    void aPemKeyValidatesATokenInAPlainHeader() {
        given().header("Host", host).header("X-Token", TestJwts.sign(KEYS, "pem", TestJwts.claims()))
            .when().get("/pem/x")
            .then().statusCode(200).body(equalTo("pem"));
    }

    @Test
    void aRemoteJwksValidatesATokenFromTheQueryAndVerifyClaimsApply() {
        Map<String, Object> claims = TestJwts.claims();
        claims.put("tenant", "acme");
        given().header("Host", host)
            .when().get("/legacy/items?access_token=" + TestJwts.sign(REMOTE_KEYS, "remote", claims))
            .then().statusCode(200).body(equalTo("legacy"));
        given().header("Host", host)
            .when().get("/legacy/items?access_token=" + TestJwts.sign(REMOTE_KEYS, "remote", TestJwts.claims()))
            .then().statusCode(401);
        given().header("Host", host)
            .when().get("/legacy/items")
            .then().statusCode(401);
    }

    @Test
    void aJwksThatCannotBeFetchedIs500() {
        given().header("Host", host).header("Authorization", "Bearer " + token(Map.of()))
            .when().get("/nojwks/items")
            .then().statusCode(500).body("code", equalTo(500));
    }

    @Test
    void aSingleArgumentAuthorizerDecidesAndFillsRequestAuth() {
        given().header("Host", host).header("X-Api-Key", "good-single")
            .when().get("/custom/items")
            .then().statusCode(200).body(equalTo("from backend"));
        assertEquals("/echo/west", SEEN_PATH.get());
        assertTrue(AUTHORIZER_INPUTS.contains(Map.of("type", "TOKEN", "token", "good-single")));

        given().header("Host", host).header("X-Api-Key", "good-single")
            .when().get("/custom/write")
            .then().statusCode(403);
        given().header("Host", host).header("X-Api-Key", "nope")
            .when().get("/custom/items")
            .then().statusCode(401).header("WWW-Authenticate", "Bearer realm=\"floci\"");
        given().header("Host", host).header("X-Api-Key", "broken")
            .when().get("/custom/items")
            .then().statusCode(502).body("code", equalTo(502));
    }

    @Test
    void aMissingTokenNeverReachesTheAuthorizer() {
        int before = AUTHORIZER_INPUTS.size();
        given().header("Host", host)
            .when().get("/custom/items")
            .then().statusCode(401).header("WWW-Authenticate", nullValue());
        assertEquals(before, AUTHORIZER_INPUTS.size());
    }

    @Test
    void anAuthorizerAnswerIsCachedUntilItExpires() {
        for (int i = 0; i < 3; i++) {
            given().header("Host", host).header("X-Api-Key", "good-cached")
                .when().get("/custom/items")
                .then().statusCode(200);
        }
        assertEquals(1, AUTHORIZER_INPUTS.stream()
                .filter(input -> "good-cached".equals(input.get("token"))).count());
    }

    @Test
    void aMultiArgumentAuthorizerGetsItsParametersAndTheFailurePolicyReadsItsContext() {
        given().header("Host", host).header("X-Api-Key", "good-multi")
            .when().get("/multi/x?state=california")
            .then().statusCode(200).body(equalTo("multi"));
        assertTrue(AUTHORIZER_INPUTS.contains(Map.of("type", "USER_DEFINED",
                "data", Map.of("apikey", "good-multi", "state", "california"))));

        given().header("Host", host).header("X-Api-Key", "bad-multi")
            .when().get("/multi/x")
            .then().statusCode(429).header("WWW-Authenticate", "Bearer realm=\"floci\"");
        assertTrue(AUTHORIZER_INPUTS.contains(Map.of("type", "USER_DEFINED", "data", Map.of("apikey", "bad-multi"))),
                "an argument the request does not carry is left out");
    }
}
