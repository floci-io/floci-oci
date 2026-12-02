package io.floci.oci.services.apigateway;

import io.floci.oci.core.common.OciException;

import java.security.GeneralSecurityException;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Checks the authentication and route authorization policies of a deployment specification against
 * oci-go-sdk/apigateway: the discriminators its UnmarshalPolymorphicJSON functions know and the
 * fields it marks {@code mandatory:"true"}. A missing field is 400 MissingParameter, an unknown type
 * or a malformed key 400 InvalidParameter. The parts floci-oci keeps without enforcing are added to
 * the deployment's unenforced list.
 */
final class AuthPolicyChecks {

    static final String CUSTOM = "CUSTOM_AUTHENTICATION";
    static final String JWT = "JWT_AUTHENTICATION";
    static final String TOKEN = "TOKEN_AUTHENTICATION";
    static final String STATIC_KEYS = "STATIC_KEYS";
    static final String REMOTE_JWKS = "REMOTE_JWKS";
    static final String REMOTE_DISCOVERY = "REMOTE_DISCOVERY";
    static final String MODIFY_RESPONSE = "MODIFY_RESPONSE";
    static final String ANONYMOUS = "ANONYMOUS";
    static final String ANY_OF = "ANY_OF";
    static final String AUTHENTICATION_ONLY = "AUTHENTICATION_ONLY";

    /** AuthenticationPolicyTypeEnum. */
    static final Set<String> AUTHENTICATION_TYPES = Set.of(CUSTOM, JWT, TOKEN);
    /** RouteAuthorizationPolicyTypeEnum. */
    static final Set<String> AUTHORIZATION_TYPES = Set.of(ANONYMOUS, ANY_OF, AUTHENTICATION_ONLY);
    private static final Set<String> FAILURE_POLICY_TYPES = Set.of(MODIFY_RESPONSE, "OAUTH2");

    /** The documented range of {@code maxClockSkewInSeconds} (local/oracle/oci-docs/apigw-jwt-json.md). */
    static final int MAX_CLOCK_SKEW_SECONDS = 120;

    private AuthPolicyChecks() {
    }

    /** Checks the deployment's {@code requestPolicies.authentication}; returns it, or null when unset. */
    static Map<String, Object> authentication(Object value, String name, Set<String> unenforced) {
        Map<String, Object> policy = ApiGatewayRequests.object(value, name);
        if (policy == null) {
            return null;
        }
        String type = requireType(policy, name, AUTHENTICATION_TYPES);
        optionalString(policy, "tokenHeader", name);
        optionalString(policy, "tokenQueryParam", name);
        optionalString(policy, "tokenAuthScheme", name);
        if (policy.get("isAnonymousAccessAllowed") != null && !(policy.get("isAnonymousAccessAllowed") instanceof Boolean)) {
            throw OciException.invalidParameter(name + ".isAnonymousAccessAllowed must be a boolean");
        }
        if (policy.get("maxClockSkewInSeconds") != null) {
            if (!(policy.get("maxClockSkewInSeconds") instanceof Number skew) || skew.doubleValue() < 0
                    || skew.doubleValue() > MAX_CLOCK_SKEW_SECONDS) {
                throw OciException.invalidParameter(name + ".maxClockSkewInSeconds must be between 0 and "
                        + MAX_CLOCK_SKEW_SECONDS);
            }
        }
        switch (type) {
            case CUSTOM -> {
                requireText(policy, "functionId", name);
                Map<String, Object> parameters = ApiGatewayRequests.object(policy.get("parameters"),
                        name + ".parameters");
                if (parameters != null) {
                    parameters.forEach((key, expression) -> {
                        if (!(expression instanceof String)) {
                            throw OciException.invalidParameter(name + ".parameters." + key + " must be a string");
                        }
                    });
                }
                ApiGatewayRequests.list(policy.get("cacheKey"), name + ".cacheKey");
                failurePolicy(policy, name, unenforced);
            }
            case JWT -> {
                requireList(policy, "issuers", name);
                requireList(policy, "audiences", name);
                verifyClaims(policy.get("verifyClaims"), name + ".verifyClaims");
                keySet(policy.get("publicKeys"), name + ".publicKeys");
            }
            default -> {
                validationPolicy(policy.get("validationPolicy"), name + ".validationPolicy");
                failurePolicy(policy, name, unenforced);
            }
        }
        return policy;
    }

    /** Checks a route's {@code requestPolicies.authorization}; returns it, or null when unset. */
    static Map<String, Object> authorization(Object value, String name) {
        Map<String, Object> policy = ApiGatewayRequests.object(value, name);
        if (policy == null) {
            return null;
        }
        if (ANY_OF.equals(requireType(policy, name, AUTHORIZATION_TYPES))) {
            requireList(policy, "allowedScope", name);
        }
        return policy;
    }

    private static void keySet(Object value, String name) {
        Map<String, Object> keySet = ApiGatewayRequests.object(value, name);
        if (keySet == null) {
            throw OciException.missingParameter("Missing required parameter: " + name);
        }
        if (STATIC_KEYS.equals(requireType(keySet, name, Set.of(STATIC_KEYS, REMOTE_JWKS)))) {
            staticKeys(keySet, name);
        } else {
            requireText(keySet, "uri", name);
        }
    }

    private static void validationPolicy(Object value, String name) {
        Map<String, Object> policy = ApiGatewayRequests.object(value, name);
        if (policy == null) {
            throw OciException.missingParameter("Missing required parameter: " + name);
        }
        switch (requireType(policy, name, Set.of(STATIC_KEYS, REMOTE_JWKS, REMOTE_DISCOVERY))) {
            case STATIC_KEYS -> staticKeys(policy, name);
            case REMOTE_JWKS -> requireText(policy, "uri", name);
            default -> {
                Map<String, Object> client = ApiGatewayRequests.object(policy.get("clientDetails"),
                        name + ".clientDetails");
                if (client == null) {
                    throw OciException.missingParameter("Missing required parameter: " + name + ".clientDetails");
                }
                requireType(client, name + ".clientDetails", Set.of("CUSTOM", "VALIDATION_BLOCK"));
                Map<String, Object> source = ApiGatewayRequests.object(policy.get("sourceUriDetails"),
                        name + ".sourceUriDetails");
                if (source == null) {
                    throw OciException.missingParameter("Missing required parameter: " + name + ".sourceUriDetails");
                }
                if ("DISCOVERY_URI".equals(requireType(source, name + ".sourceUriDetails",
                        Set.of("DISCOVERY_URI", "VALIDATION_BLOCK")))) {
                    requireText(source, "uri", name + ".sourceUriDetails");
                }
            }
        }
        Map<String, Object> additional = ApiGatewayRequests.object(policy.get("additionalValidationPolicy"),
                name + ".additionalValidationPolicy");
        if (additional != null) {
            ApiGatewayRequests.list(additional.get("issuers"), name + ".additionalValidationPolicy.issuers");
            ApiGatewayRequests.list(additional.get("audiences"), name + ".additionalValidationPolicy.audiences");
            verifyClaims(additional.get("verifyClaims"), name + ".additionalValidationPolicy.verifyClaims");
        }
    }

    /**
     * Each JsonWebTokenClaim: a {@code key} string (mandatory), {@code values} a list of strings and
     * {@code isRequired} a boolean when present.
     */
    private static void verifyClaims(Object value, String name) {
        List<?> claims = ApiGatewayRequests.list(value, name);
        if (claims == null) {
            return;
        }
        for (int i = 0; i < claims.size(); i++) {
            String claimName = name + "[" + i + "]";
            Map<String, Object> claim = ApiGatewayRequests.object(claims.get(i), claimName);
            if (claim == null) {
                throw OciException.invalidParameter(claimName + " must be an object");
            }
            requireText(claim, "key", claimName);
            List<?> values = ApiGatewayRequests.list(claim.get("values"), claimName + ".values");
            if (values != null && values.stream().anyMatch(entry -> !(entry instanceof String))) {
                throw OciException.invalidParameter(claimName + ".values must be strings");
            }
            if (claim.get("isRequired") != null && !(claim.get("isRequired") instanceof Boolean)) {
                throw OciException.invalidParameter(claimName + ".isRequired must be a boolean");
            }
        }
    }

    private static void staticKeys(Map<String, Object> keySet, String name) {
        List<?> keys = ApiGatewayRequests.list(keySet.get("keys"), name + ".keys");
        if (keys == null) {
            return;
        }
        for (int i = 0; i < keys.size(); i++) {
            String keyName = name + ".keys[" + i + "]";
            Map<String, Object> key = ApiGatewayRequests.object(keys.get(i), keyName);
            requireText(key, "kid", keyName);
            Object format = key.get("format");
            if (!(format instanceof String text)) {
                throw OciException.missingParameter("Missing required parameter: " + keyName + ".format");
            }
            try {
                switch (text) {
                    case "JSON_WEB_KEY" -> {
                        requireText(key, "kty", keyName);
                        requireText(key, "n", keyName);
                        requireText(key, "e", keyName);
                        JwtValidator.fromJwk(key);
                    }
                    case "PEM" -> {
                        requireText(key, "key", keyName);
                        JwtValidator.fromPem((String) key.get("kid"), (String) key.get("key"));
                    }
                    default -> throw OciException.invalidParameter("Invalid " + keyName + ".format: " + text);
                }
            } catch (GeneralSecurityException e) {
                throw OciException.invalidParameter("Invalid " + keyName + ": " + e.getMessage());
            }
        }
    }

    private static void failurePolicy(Map<String, Object> policy, String name, Set<String> unenforced) {
        String policyName = name + ".validationFailurePolicy";
        Map<String, Object> failure = ApiGatewayRequests.object(policy.get("validationFailurePolicy"), policyName);
        if (failure == null) {
            return;
        }
        String unenforcedName = "requestPolicies.authentication.validationFailurePolicy";
        if (!MODIFY_RESPONSE.equals(requireType(failure, policyName, FAILURE_POLICY_TYPES))) {
            unenforced.add(unenforcedName);
            return;
        }
        Map<String, Object> headers = ApiGatewayRequests.object(failure.get("responseHeaderTransformations"),
                policyName + ".responseHeaderTransformations");
        if (headers != null) {
            for (String transformation : List.of("renameHeaders", "filterHeaders")) {
                if (headers.get(transformation) != null) {
                    unenforced.add(unenforcedName + ".responseHeaderTransformations." + transformation);
                }
            }
        }
    }

    private static String requireType(Map<String, Object> policy, String name, Set<String> allowed) {
        Object type = policy.get("type");
        if (!(type instanceof String text)) {
            throw OciException.missingParameter("Missing required parameter: " + name + ".type");
        }
        if (!allowed.contains(text)) {
            throw OciException.invalidParameter("Invalid " + name + ".type: " + text);
        }
        return text;
    }

    private static void requireText(Map<String, Object> policy, String field, String name) {
        if (!(policy.get(field) instanceof String value) || value.isBlank()) {
            throw OciException.missingParameter("Missing required parameter: " + name + "." + field);
        }
    }

    private static void optionalString(Map<String, Object> policy, String field, String name) {
        if (policy.get(field) != null && !(policy.get(field) instanceof String)) {
            throw OciException.invalidParameter(name + "." + field + " must be a string");
        }
    }

    private static void requireList(Map<String, Object> policy, String field, String name) {
        List<?> values = ApiGatewayRequests.list(policy.get(field), name + "." + field);
        if (values == null || values.isEmpty()) {
            throw OciException.missingParameter("Missing required parameter: " + name + "." + field);
        }
    }
}
