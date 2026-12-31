package io.floci.oci.services.apigateway;

import io.floci.oci.core.common.OciException;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class DeploymentSpecTest {

    private static Map<String, Object> route(String path, List<String> methods, String body) {
        return Map.of("path", path, "methods", methods,
                "backend", Map.of("type", "STOCK_RESPONSE_BACKEND", "status", 200, "body", body));
    }

    @SafeVarargs
    private static DeploymentSpec spec(Map<String, Object>... routes) {
        return DeploymentSpec.parse(Map.of("routes", List.of(routes)));
    }

    private static String bodyOf(DeploymentSpec.Match match) {
        return (String) match.route().backend().get("body");
    }

    @Test
    void aLiteralBeatsAParameterAndAParameterBeatsAWildcard() {
        DeploymentSpec spec = spec(
                route("/pets/{rest*}", List.of("GET"), "wildcard"),
                route("/pets/{petId}", List.of("GET"), "param"),
                route("/pets/mine", List.of("GET"), "literal"));

        assertEquals("literal", bodyOf(spec.match("/pets/mine", "GET").orElseThrow()));
        DeploymentSpec.Match param = spec.match("/pets/42", "GET").orElseThrow();
        assertEquals("param", bodyOf(param));
        assertEquals(Map.of("petId", "42"), param.pathParams());
        DeploymentSpec.Match wildcard = spec.match("/pets/42/toys/1", "GET").orElseThrow();
        assertEquals("wildcard", bodyOf(wildcard));
        assertEquals(Map.of("rest", "42/toys/1"), wildcard.pathParams());
    }

    @Test
    void anExactRouteBeatsAWildcardThatMatchesNothing() {
        DeploymentSpec spec = spec(route("/files/{path*}", List.of("GET"), "wildcard"),
                route("/files", List.of("GET"), "exact"));

        assertEquals("exact", bodyOf(spec.match("/files", "GET").orElseThrow()));
        assertEquals("wildcard", bodyOf(spec.match("/files/a/b", "GET").orElseThrow()));
    }

    @Test
    void methodsFilterTheMatchAndNoMethodsMeansAny() {
        DeploymentSpec spec = spec(route("/items", List.of("POST"), "post"),
                Map.of("path", "/any", "backend", Map.of("type", "STOCK_RESPONSE_BACKEND", "status", 204)));

        assertTrue(spec.match("/items", "GET").isEmpty());
        assertTrue(spec.matchPath("/items").isPresent(), "the path matches, so the data plane answers 405");
        assertTrue(spec.match("/any", "DELETE").isPresent());
        assertTrue(spec.match("/nothing", "GET").isEmpty());
    }

    @Test
    void theRouteCorsPolicyReplacesTheDeploymentOne() {
        Map<String, Object> routeCors = Map.of("allowedOrigins", List.of("https://route.example"));
        DeploymentSpec spec = DeploymentSpec.parse(Map.of(
                "requestPolicies", Map.of("cors", Map.of("allowedOrigins", List.of("*"))),
                "routes", List.of(
                        Map.of("path", "/a", "backend", Map.of("type", "STOCK_RESPONSE_BACKEND", "status", 200),
                                "requestPolicies", Map.of("cors", routeCors)),
                        route("/b", List.of("GET"), "b"))));

        assertEquals(routeCors, spec.corsFor(spec.matchPath("/a").orElseThrow().route()));
        assertEquals(Map.of("allowedOrigins", List.of("*")), spec.corsFor(spec.matchPath("/b").orElseThrow().route()));
    }

    private static final Map<String, Object> JWT_POLICY = Map.of("type", "JWT_AUTHENTICATION",
            "issuers", List.of("https://issuer.example"), "audiences", List.of("api"),
            "publicKeys", Map.of("type", "REMOTE_JWKS", "uri", "https://issuer.example/jwks"));

    @Test
    void policiesFlociDoesNotEnforceAreListed() {
        DeploymentSpec spec = DeploymentSpec.parse(Map.of(
                "requestPolicies", Map.of("authentication", JWT_POLICY,
                        "dynamicAuthentication", Map.of("selectionSource", Map.of())),
                "routes", List.of(Map.of("path", "/a",
                        "backend", Map.of("type", "HTTP_BACKEND", "url", "http://example"),
                        "requestPolicies", Map.of("responseCacheLookup", Map.of("type", "SIMPLE_LOOKUP_POLICY"),
                                "authorization", Map.of("type", "AUTHENTICATION_ONLY"))))));

        assertEquals(List.of("requestPolicies.dynamicAuthentication",
                "routes[0].requestPolicies.responseCacheLookup"), spec.unenforcedPolicies());
        assertEquals(JWT_POLICY, spec.authentication());
        assertEquals("AUTHENTICATION_ONLY", spec.routes().getFirst().authorization().get("type"));
    }

    @Test
    void anOauth2FailurePolicyIsListedAsUnenforced() {
        Map<String, Object> oauth2 = Map.of("type", "TOKEN_AUTHENTICATION",
                "validationPolicy", Map.of("type", "REMOTE_JWKS", "uri", "https://issuer.example/jwks"),
                "validationFailurePolicy", Map.of("type", "OAUTH2"));
        assertEquals(List.of("requestPolicies.authentication.validationFailurePolicy"),
                DeploymentSpec.parse(Map.of("requestPolicies", Map.of("authentication", oauth2))).unenforcedPolicies());
    }

    private static String code(Map<String, Object> authentication) {
        return assertThrows(OciException.class, () -> DeploymentSpec.parse(Map.of(
                "requestPolicies", Map.of("authentication", authentication)))).getCode();
    }

    @Test
    void authenticationPoliciesAreCheckedAgainstTheSdkModel() {
        assertEquals("InvalidParameter", code(Map.of("type", "BASIC_AUTHENTICATION")));
        assertEquals("MissingParameter", code(Map.of("isAnonymousAccessAllowed", true)));
        assertEquals("MissingParameter", code(Map.of("type", "CUSTOM_AUTHENTICATION")));
        assertEquals("MissingParameter", code(Map.of("type", "JWT_AUTHENTICATION", "audiences", List.of("a"),
                "publicKeys", Map.of("type", "REMOTE_JWKS", "uri", "https://x"))));
        assertEquals("MissingParameter", code(Map.of("type", "JWT_AUTHENTICATION", "issuers", List.of("i"),
                "audiences", List.of("a"))));
        assertEquals("MissingParameter", code(Map.of("type", "TOKEN_AUTHENTICATION")));
        assertEquals("MissingParameter", code(Map.of("type", "TOKEN_AUTHENTICATION",
                "validationPolicy", Map.of("type", "REMOTE_JWKS"))));
        assertEquals("InvalidParameter", code(Map.of("type", "TOKEN_AUTHENTICATION",
                "validationPolicy", Map.of("type", "STATIC_KEYS", "keys", List.of(Map.of("kid", "k",
                        "format", "JSON_WEB_KEY", "kty", "RSA", "n", "%%%", "e", "AQAB"))))));
        assertEquals("InvalidParameter", code(Map.of("type", "TOKEN_AUTHENTICATION",
                "validationPolicy", Map.of("type", "STATIC_KEYS", "keys", List.of(Map.of("kid", "k",
                        "format", "PEM", "key", "-----BEGIN PUBLIC KEY-----AAAA-----END PUBLIC KEY-----"))))));
        assertEquals("InvalidParameter", code(Map.of("type", "TOKEN_AUTHENTICATION", "maxClockSkewInSeconds", 121,
                "validationPolicy", Map.of("type", "REMOTE_JWKS", "uri", "https://x"))));
        assertEquals("InvalidParameter", code(Map.of("type", "CUSTOM_AUTHENTICATION", "functionId", "f",
                "validationFailurePolicy", Map.of("type", "REDIRECT"))));
    }

    @Test
    void verifyClaimsEntriesAreCheckedFieldByField() {
        Map<String, Object> jwks = Map.of("type", "REMOTE_JWKS", "uri", "https://x");
        assertEquals("InvalidParameter", code(Map.of("type", "JWT_AUTHENTICATION", "issuers", List.of("i"),
                "audiences", List.of("a"), "publicKeys", jwks,
                "verifyClaims", List.of(Map.of("key", "tenant", "values", "acme", "isRequired", true)))));
        assertEquals("MissingParameter", code(Map.of("type", "JWT_AUTHENTICATION", "issuers", List.of("i"),
                "audiences", List.of("a"), "publicKeys", jwks,
                "verifyClaims", List.of(Map.of("values", List.of("acme"))))));
        assertEquals("InvalidParameter", code(Map.of("type", "TOKEN_AUTHENTICATION",
                "validationPolicy", Map.of("type", "REMOTE_JWKS", "uri", "https://x",
                        "additionalValidationPolicy", Map.of("verifyClaims",
                                List.of(Map.of("key", "tenant", "isRequired", "yes")))))));
        assertEquals("InvalidParameter", code(Map.of("type", "TOKEN_AUTHENTICATION",
                "validationPolicy", Map.of("type", "REMOTE_JWKS", "uri", "https://x",
                        "additionalValidationPolicy", Map.of("verifyClaims", List.of("tenant"))))));
    }

    @Test
    void routeAuthorizationIsChecked() {
        assertEquals("MissingParameter", assertThrows(OciException.class, () -> DeploymentSpec.parse(Map.of(
                "routes", List.of(Map.of("path", "/a", "backend", Map.of("type", "STOCK_RESPONSE_BACKEND", "status", 200),
                        "requestPolicies", Map.of("authorization", Map.of("type", "ANY_OF"))))))).getCode());
        assertEquals("InvalidParameter", assertThrows(OciException.class, () -> DeploymentSpec.parse(Map.of(
                "routes", List.of(Map.of("path", "/a", "backend", Map.of("type", "STOCK_RESPONSE_BACKEND", "status", 200),
                        "requestPolicies", Map.of("authorization", Map.of("type", "EVERYONE"))))))).getCode());
    }

    @Test
    void anInvalidPolicyFailsTheRequestThatSetsItButNotTheStoredDeployment() {
        Map<String, Object> backend = Map.of("type", "STOCK_RESPONSE_BACKEND", "status", 200);
        Map<String, Object> validations = Map.of("headerValidations", Map.of("headers", List.of(Map.of("name", "X-A",
                "required", true))));
        Map<String, Object> specification = Map.of(
                "requestPolicies", Map.of("rateLimiting", Map.of("rateKey", "CLIENT_IP", "rateInRequestsPerSecond", 0)),
                "routes", List.of(
                        Map.of("path", "/invalid", "backend", backend, "requestPolicies",
                                Map.of("headerValidations", Map.of("headers", List.of(Map.of("required", true))))),
                        Map.of("path", "/valid", "backend", backend, "requestPolicies", validations)));

        assertThrows(OciException.class, () -> DeploymentSpec.parse(specification));

        DeploymentSpec stored = DeploymentSpec.stored(specification);
        assertNull(stored.rateLimit());
        assertSame(RoutePolicies.NONE, stored.routes().getFirst().policies());
        assertNotEquals(RoutePolicies.NONE, stored.routes().getLast().policies());
        assertEquals(2, stored.unenforcedPolicies().size());
    }

    @Test
    void malformedRoutesAreRejected() {
        assertEquals("MissingParameter", assertThrows(OciException.class, () -> DeploymentSpec.parse(Map.of(
                "routes", List.of(Map.of("path", "/a", "backend", Map.of("type", "HTTP_BACKEND")))))).getCode());
        assertEquals("InvalidParameter", assertThrows(OciException.class, () -> spec(
                route("/a", List.of("FETCH"), "x"))).getCode());
        assertEquals("InvalidParameter", assertThrows(OciException.class, () -> spec(
                route("/{rest*}/tail", List.of("GET"), "x"))).getCode());
        assertEquals("InvalidParameter", assertThrows(OciException.class, () -> spec(
                route("no-slash", List.of("GET"), "x"))).getCode());
    }
}
