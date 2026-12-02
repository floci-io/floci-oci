package io.floci.oci.services.apigateway;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.floci.oci.core.common.FunctionInvoker;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.common.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Enforces a deployment's {@code requestPolicies.authentication} and its routes'
 * {@code requestPolicies.authorization} on the data plane.
 *
 * <ul>
 *   <li>JWT_AUTHENTICATION and TOKEN_AUTHENTICATION take the token from {@code tokenHeader} (after
 *       the {@code tokenAuthScheme}) or {@code tokenQueryParam} and validate it with
 *       {@link JwtValidator}, against STATIC_KEYS, a REMOTE_JWKS set, or for REMOTE_DISCOVERY the
 *       {@code jwks_uri} of the discovery document (floci-oci does not call the introspection
 *       endpoint). The claims fill {@code request.auth} and {@code scope} gives the access scopes.</li>
 *   <li>CUSTOM_AUTHENTICATION invokes the authorizer function through {@link FunctionInvoker} with
 *       {@code {"type": "USER_DEFINED", "data": {...}}} built from {@code parameters}, or
 *       {@code {"type": "TOKEN", "token": ...}} without them, and reads {@code active}, {@code scope},
 *       {@code expiresAt}, {@code context} and {@code wwwAuthenticate} from its 200 answer
 *       (local/oracle/oci-docs/apigw-authorizer-create.md). Answers are cached by the cache-key
 *       arguments for {@code expiresAt}, clamped to 60 seconds to 1 hour. A 5xx answer, or a failed
 *       invocation, is 502.</li>
 * </ul>
 *
 * A route without an authorization policy is AUTHENTICATION_ONLY. ANONYMOUS lets unauthenticated
 * callers through only when the policy sets {@code isAnonymousAccessAllowed}
 * (local/oracle/oci-docs/apigw-authorizer-multi-arg-policies.md). A missing or invalid token is 401
 * with {@code WWW-Authenticate}, or what a MODIFY_RESPONSE {@code validationFailurePolicy} sets; an
 * authenticated caller without an ANY_OF scope is 403 (inferred).
 */
@ApplicationScoped
public class ApiGatewayAuthenticator implements Resettable {

    private static final Logger LOG = Logger.getLogger(ApiGatewayAuthenticator.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> JSON_OBJECT = new TypeReference<>() {};
    private static final Duration MIN_CACHE = Duration.ofSeconds(60);
    private static final Duration MAX_CACHE = Duration.ofHours(1);
    private static final int CACHE_LIMIT = 10_000;

    /** An authenticated caller: its access scopes and its {@code request.auth} table. */
    record Principal(Set<String> scopes, Map<String, String> auth) {
    }

    /** Whether a request may reach its backend, as whom (null when anonymous), or the answer that refuses it. */
    record Decision(Principal principal, Response.ResponseBuilder denial) {

        boolean allowed() {
            return denial == null;
        }
    }

    private sealed interface Result permits Authenticated, Unauthenticated, Failed {
    }

    private record Authenticated(Principal principal) implements Result {
    }

    /** No credentials, or credentials that do not hold; {@code auth} is what an authorizer still returned. */
    private record Unauthenticated(String reason, String wwwAuthenticate, Map<String, String> auth) implements Result {
    }

    /** Authentication could not run: a JWKS that cannot be fetched, an authorizer that failed. */
    private record Failed(int status, String message) implements Result {
    }

    private record AuthorizerAnswer(boolean active, Set<String> scopes, Map<String, String> context,
                                    String wwwAuthenticate, Instant expires) {
    }

    private final Instance<FunctionInvoker> functions;
    private final ApiGatewayJwks jwks;
    private final Clock clock;
    private final Map<String, AuthorizerAnswer> authorizerCache = new ConcurrentHashMap<>();

    @Inject
    public ApiGatewayAuthenticator(Instance<FunctionInvoker> functions, ApiGatewayJwks jwks) {
        this(functions, jwks, Clock.systemUTC());
    }

    ApiGatewayAuthenticator(Instance<FunctionInvoker> functions, ApiGatewayJwks jwks, Clock clock) {
        this.functions = functions;
        this.jwks = jwks;
        this.clock = clock;
    }

    /**
     * Decides whether the request {@code tables} describes may reach {@code route}.
     *
     * @param requestUrl the URL the client called, which an authorizer function sees as its request URL
     */
    Decision decide(String deploymentId, DeploymentSpec spec, DeploymentSpec.Route route, ContextTables tables,
                    String requestUrl) {
        Map<String, Object> policy = spec.authentication();
        if (policy == null) {
            // Without an authentication policy nobody is authenticated and route authorization has
            // nothing to check (inferred).
            return new Decision(null, null);
        }
        Map<String, Object> authorization = route.authorization();
        String type = authorization == null ? AuthPolicyChecks.AUTHENTICATION_ONLY : (String) authorization.get("type");
        boolean anonymous = AuthPolicyChecks.ANONYMOUS.equals(type)
                && Boolean.TRUE.equals(policy.get("isAnonymousAccessAllowed"));
        Result result = authenticate(deploymentId, policy, tables, requestUrl);
        return switch (result) {
            case Failed failed -> new Decision(null, ApiGatewayDataPlaneResource.errorBuilder(failed.status(),
                    failed.message()));
            case Authenticated authenticated -> authorize(authenticated.principal(), type, authorization);
            case Unauthenticated unauthenticated -> {
                if (anonymous) {
                    yield new Decision(null, null);
                }
                LOG.debugv("API deployment {0} refused a request: {1}", deploymentId, unauthenticated.reason());
                yield new Decision(null, refusal(policy, unauthenticated, tables));
            }
        };
    }

    @Override
    public void clear() {
        authorizerCache.clear();
    }

    private static Decision authorize(Principal principal, String type, Map<String, Object> authorization) {
        if (AuthPolicyChecks.ANY_OF.equals(type) && authorization.get("allowedScope") instanceof List<?> allowed
                && allowed.stream().noneMatch(principal.scopes()::contains)) {
            return new Decision(principal, ApiGatewayDataPlaneResource.errorBuilder(403, "Forbidden"));
        }
        return new Decision(principal, null);
    }

    private Result authenticate(String deploymentId, Map<String, Object> policy, ContextTables tables,
                                String requestUrl) {
        return switch ((String) policy.get("type")) {
            case AuthPolicyChecks.CUSTOM -> custom(deploymentId, policy, tables, requestUrl);
            case AuthPolicyChecks.JWT -> {
                Map<String, Object> keySet = ApiGatewayRequests.object(policy.get("publicKeys"), "publicKeys");
                yield token(policy, keySet, rules(policy, policy), tables);
            }
            default -> {
                Map<String, Object> validation = ApiGatewayRequests.object(policy.get("validationPolicy"),
                        "validationPolicy");
                Map<String, Object> additional = ApiGatewayRequests.object(
                        validation.get("additionalValidationPolicy"), "additionalValidationPolicy");
                yield token(policy, validation, rules(policy, additional), tables);
            }
        };
    }

    // ------------------------------------------------------------------ token validation

    private Result token(Map<String, Object> policy, Map<String, Object> keySource, JwtValidator.Rules rules,
                         ContextTables tables) {
        String scheme = policy.get("tokenAuthScheme") instanceof String text && !text.isBlank() ? text : "Bearer";
        String token = extractToken(policy, tables);
        if (token == null) {
            return new Unauthenticated("no token", scheme, Map.of());
        }
        String invalid = scheme + " error=\"invalid_token\"";
        JwtValidator.Jwt jwt;
        try {
            jwt = JwtValidator.decode(token);
        } catch (JwtValidator.InvalidToken e) {
            return new Unauthenticated(e.getMessage(), invalid, Map.of());
        }
        try {
            List<JwtValidator.VerificationKey> keys = keys(keySource, null);
            if (jwt.kid() != null && keys.stream().noneMatch(key -> jwt.kid().equals(key.kid()))) {
                keys = keys(keySource, jwt.kid());
            }
            JwtValidator.verifySignature(jwt, keys);
            JwtValidator.verifyClaims(jwt, rules, clock.instant());
        } catch (ApiGatewayJwks.Unavailable e) {
            LOG.warnv("API Gateway cannot validate a token: {0}", e.getMessage());
            return new Failed(500, "Internal Server Error");
        } catch (JwtValidator.InvalidToken e) {
            return new Unauthenticated(e.getMessage(), invalid, Map.of());
        }
        return new Authenticated(new Principal(JwtValidator.scopes(jwt.claims().get("scope")),
                JwtValidator.authTable(jwt.claims())));
    }

    /** The keys of a key set or validation policy; {@code missingKid} asks a remote set to refetch. */
    private List<JwtValidator.VerificationKey> keys(Map<String, Object> source, String missingKid)
            throws ApiGatewayJwks.Unavailable {
        boolean insecure = Boolean.TRUE.equals(source.get("isSslVerifyDisabled"));
        Object hours = source.get("maxCacheDurationInHours");
        return switch ((String) source.get("type")) {
            case AuthPolicyChecks.STATIC_KEYS -> staticKeys(source.get("keys"));
            case AuthPolicyChecks.REMOTE_JWKS -> jwks.keys((String) source.get("uri"), insecure, hours, missingKid);
            default -> {
                Map<String, Object> uriDetails = ApiGatewayRequests.object(source.get("sourceUriDetails"),
                        "sourceUriDetails");
                if (!(uriDetails.get("uri") instanceof String discovery)) {
                    throw new ApiGatewayJwks.Unavailable("REMOTE_DISCOVERY with a VALIDATION_BLOCK source has no URI");
                }
                yield jwks.keys(jwks.jwksUri(discovery, insecure), insecure, hours, missingKid);
            }
        };
    }

    private static List<JwtValidator.VerificationKey> staticKeys(Object value) {
        List<JwtValidator.VerificationKey> keys = new ArrayList<>();
        if (!(value instanceof List<?> entries)) {
            return keys;
        }
        for (Object entry : entries) {
            if (!(entry instanceof Map<?, ?> key)) {
                continue;
            }
            try {
                keys.add("PEM".equals(key.get("format"))
                        ? JwtValidator.fromPem((String) key.get("kid"), (String) key.get("key"))
                        : JwtValidator.fromJwk(key));
            } catch (GeneralSecurityException e) {
                LOG.warnv("API Gateway skips static key {0}: {1}", key.get("kid"), e.getMessage());
            }
        }
        return keys;
    }

    private static JwtValidator.Rules rules(Map<String, Object> policy, Map<String, Object> claims) {
        long skew = policy.get("maxClockSkewInSeconds") instanceof Number number ? (long) number.doubleValue() : 0;
        if (claims == null) {
            return new JwtValidator.Rules(List.of(), List.of(), List.of(), skew);
        }
        List<Map<String, Object>> verify = new ArrayList<>();
        if (claims.get("verifyClaims") instanceof List<?> entries) {
            for (Object entry : entries) {
                if (entry instanceof Map<?, ?> claim && claim.get("key") instanceof String) {
                    Map<String, Object> copy = new LinkedHashMap<>();
                    claim.forEach((key, value) -> copy.put(String.valueOf(key), value));
                    verify.add(copy);
                }
            }
        }
        return new JwtValidator.Rules(strings(claims.get("issuers")), strings(claims.get("audiences")), verify, skew);
    }

    /**
     * The token from {@code tokenHeader}, without the {@code tokenAuthScheme} prefix when one is set,
     * or from {@code tokenQueryParam}; null when the request carries none. A header with another
     * scheme carries no token (inferred).
     */
    static String extractToken(Map<String, Object> policy, ContextTables tables) {
        if (policy.get("tokenHeader") instanceof String header && !header.isBlank()) {
            List<String> values = tables.values("request.headers", header);
            if (values.isEmpty()) {
                return null;
            }
            String value = values.getFirst().trim();
            if (policy.get("tokenAuthScheme") instanceof String scheme && !scheme.isBlank()) {
                String prefix = scheme + " ";
                if (!value.regionMatches(true, 0, prefix, 0, prefix.length())) {
                    return null;
                }
                value = value.substring(prefix.length()).trim();
            }
            return value.isEmpty() ? null : value;
        }
        if (policy.get("tokenQueryParam") instanceof String param && !param.isBlank()) {
            List<String> values = tables.decodedQuery(param);
            return values.isEmpty() || values.getFirst().isEmpty() ? null : values.getFirst();
        }
        return null;
    }

    // ------------------------------------------------------------------ authorizer functions

    private Result custom(String deploymentId, Map<String, Object> policy, ContextTables tables, String requestUrl) {
        String functionId = (String) policy.get("functionId");
        Map<String, Object> payload = new LinkedHashMap<>();
        Map<String, Object> keyParts = new LinkedHashMap<>();
        Map<String, Object> parameters = ApiGatewayRequests.object(policy.get("parameters"), "parameters");
        if (parameters != null && !parameters.isEmpty()) {
            List<String> cacheKey = policy.get("cacheKey") instanceof List<?> keys ? strings(keys) : null;
            Map<String, Object> data = new LinkedHashMap<>();
            parameters.forEach((argument, expression) -> {
                List<String> values = tables.evaluate((String) expression);
                if (values == null || values.isEmpty()) {
                    return;
                }
                Object value = values.size() == 1 ? values.getFirst() : values;
                data.put(argument, value);
                if (cacheKey == null ? !ContextTables.isBodyExpression((String) expression)
                        : cacheKey.contains(argument)) {
                    keyParts.put(argument, value);
                }
            });
            if (data.isEmpty()) {
                return new Unauthenticated("no authorizer argument is present", null, Map.of());
            }
            payload.put("type", "USER_DEFINED");
            payload.put("data", data);
        } else {
            String token = extractToken(policy, tables);
            if (token == null) {
                return new Unauthenticated("no token", null, Map.of());
            }
            payload.put("type", "TOKEN");
            payload.put("token", token);
            keyParts.put("token", token);
        }
        String key;
        byte[] body;
        try {
            key = deploymentId + "|" + functionId + "|" + MAPPER.writeValueAsString(keyParts);
            body = MAPPER.writeValueAsBytes(payload);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot encode the authorizer function input", e);
        }
        Instant now = clock.instant();
        AuthorizerAnswer answer = authorizerCache.get(key);
        if (answer == null || !now.isBefore(answer.expires())) {
            answer = invokeAuthorizer(functionId, requestUrl, body, now);
            if (answer == null) {
                return new Failed(502, "Bad Gateway");
            }
            remember(key, answer, now);
        }
        if (answer.active()) {
            return new Authenticated(new Principal(answer.scopes(), answer.context()));
        }
        return new Unauthenticated("the authorizer function answered active false", answer.wwwAuthenticate(),
                answer.context());
    }

    /** The authorizer's answer, or null for a function that cannot be called or did not answer 200. */
    private AuthorizerAnswer invokeAuthorizer(String functionId, String requestUrl, byte[] body, Instant now) {
        if (!functions.isResolvable()) {
            LOG.warnv("API Gateway cannot invoke authorizer function {0}: the Functions service is disabled",
                    functionId);
            return null;
        }
        FunctionInvoker.HttpResult result;
        try {
            result = functions.get().invokeHttp(functionId, "POST", requestUrl,
                    Map.of("Content-Type", List.of(MediaType.APPLICATION_JSON)), body);
        } catch (OciException e) {
            LOG.warnv("API Gateway could not invoke authorizer function {0}: {1}", functionId, e.getMessage());
            return null;
        }
        if (result.status() != 200) {
            // The docs define 200 (an answer) and 5xx (502 to the client); any other status cannot be
            // read as an answer either (inferred).
            LOG.warnv("Authorizer function {0} answered {1}", functionId, result.status());
            return null;
        }
        Map<String, Object> answer;
        try {
            answer = MAPPER.readValue(result.body(), JSON_OBJECT);
        } catch (IOException e) {
            LOG.warnv("Authorizer function {0} answered something that is not a JSON object: {1}", functionId,
                    e.getMessage());
            return null;
        }
        Map<String, Object> context = answer.get("context") instanceof Map<?, ?> raw ? stringKeys(raw) : Map.of();
        return new AuthorizerAnswer(Boolean.TRUE.equals(answer.get("active")),
                JwtValidator.scopes(answer.get("scope")), JwtValidator.authTable(context),
                answer.get("wwwAuthenticate") instanceof String header ? header : null,
                now.plus(cacheFor(answer.get("expiresAt"), now)));
    }

    /** How long to keep an answer: until {@code expiresAt}, at least 60 seconds and at most an hour. */
    private static Duration cacheFor(Object expiresAt, Instant now) {
        if (!(expiresAt instanceof String text)) {
            return MIN_CACHE;
        }
        try {
            Duration left = Duration.between(now, OffsetDateTime.parse(text).toInstant());
            return left.compareTo(MIN_CACHE) < 0 ? MIN_CACHE : left.compareTo(MAX_CACHE) > 0 ? MAX_CACHE : left;
        } catch (DateTimeParseException e) {
            return MIN_CACHE;
        }
    }

    private void remember(String key, AuthorizerAnswer answer, Instant now) {
        if (authorizerCache.size() >= CACHE_LIMIT) {
            authorizerCache.values().removeIf(cached -> !now.isBefore(cached.expires()));
            if (authorizerCache.size() >= CACHE_LIMIT) {
                authorizerCache.clear();
            }
        }
        authorizerCache.put(key, answer);
    }

    // ------------------------------------------------------------------ refusals

    /**
     * The answer to a request that did not authenticate: 401 with {@code WWW-Authenticate}, or the
     * status, body and headers of a MODIFY_RESPONSE validation failure policy, whose context variables
     * see what the authorizer returned.
     */
    private static Response.ResponseBuilder refusal(Map<String, Object> policy, Unauthenticated result,
                                                    ContextTables tables) {
        Map<String, Object> failure = policy.get("validationFailurePolicy") instanceof Map<?, ?> raw
                ? stringKeys(raw) : null;
        Response.ResponseBuilder response;
        if (failure != null && AuthPolicyChecks.MODIFY_RESPONSE.equals(failure.get("type"))) {
            ContextTables withAuth = tables.withAuth(result.auth());
            int status = status(failure.get("responseCode"), withAuth);
            if (failure.get("responseMessage") instanceof String message) {
                response = Response.status(status).type(MediaType.TEXT_PLAIN)
                        .entity(withAuth.substitute(message).getBytes(StandardCharsets.UTF_8));
            } else {
                response = ApiGatewayDataPlaneResource.errorBuilder(status, "Unauthorized");
            }
            setHeaders(response, failure.get("responseHeaderTransformations"), withAuth);
        } else {
            response = ApiGatewayDataPlaneResource.errorBuilder(401, "Unauthorized");
        }
        if (result.wwwAuthenticate() != null) {
            response.header("WWW-Authenticate", result.wwwAuthenticate());
        }
        return response;
    }

    /** {@code responseCode}: a status, or a context variable such as {@code request.auth[responseCode]}; 401 otherwise. */
    private static int status(Object responseCode, ContextTables tables) {
        if (!(responseCode instanceof String text) || text.isBlank()) {
            return 401;
        }
        String resolved = tables.substitute(text).trim();
        List<String> evaluated = tables.evaluate(resolved);
        if (evaluated != null) {
            resolved = evaluated.isEmpty() ? "" : evaluated.getFirst().trim();
        }
        try {
            int status = Integer.parseInt(resolved);
            return status >= 100 && status <= 599 ? status : 401;
        } catch (NumberFormatException e) {
            LOG.debugv("Validation failure policy responseCode {0} is not a status; answering 401", resolved);
            return 401;
        }
    }

    private static void setHeaders(Response.ResponseBuilder response, Object transformations, ContextTables tables) {
        if (!(transformations instanceof Map<?, ?> policy) || !(policy.get("setHeaders") instanceof Map<?, ?> set)
                || !(set.get("items") instanceof List<?> items)) {
            return;
        }
        for (Object item : items) {
            if (item instanceof Map<?, ?> header && header.get("name") instanceof String name
                    && header.get("values") instanceof List<?> values) {
                response.header(name, null);
                for (Object value : values) {
                    response.header(name, tables.substitute(String.valueOf(value)));
                }
            }
        }
    }

    private static Map<String, Object> stringKeys(Map<?, ?> map) {
        Map<String, Object> copy = new LinkedHashMap<>();
        map.forEach((key, value) -> copy.put(String.valueOf(key), value));
        return copy;
    }

    private static List<String> strings(Object value) {
        if (!(value instanceof List<?> list)) {
            return List.of();
        }
        return list.stream().filter(String.class::isInstance).map(String.class::cast).toList();
    }
}
