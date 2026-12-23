package io.floci.oci.core.auth;

import io.floci.core.json.CoreJackson;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.security.PublicKey;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Parses the OCI request-signature {@code Authorization} header
 * (draft-cavage HTTP Signatures as profiled by OCI):
 *
 * <pre>
 * Signature version="1",keyId="&lt;tenancy&gt;/&lt;user&gt;/&lt;fingerprint&gt;",
 *           algorithm="rsa-sha256",headers="…",signature="…"
 * </pre>
 *
 * Session (security token) auth signs with {@code keyId="ST$<jwt>"} instead
 * (oci-python-sdk {@code SecurityTokenSigner}); the caller is then the JWT's {@code tenant}
 * and {@code sub} claims, the same claims oci-cli reads for the session's tenancy
 * ({@code cli_session.py}) and oci-go-sdk returns as {@code TenancyOCID()} and
 * {@code UserOCID()}.
 *
 * A resource principal session token names its tenancy {@code res_tenant} instead
 * (oci-go-sdk {@code resource_principal_key_provider.go} {@code TenancyOCIDClaimKey}, which
 * {@code TenancyOCID()} returns); its caller is that tenancy and the resource in {@code sub}.
 *
 * Only the structure is validated here. {@link RequestAuthenticator} verifies the signature when
 * {@code floci-oci.auth.signature-verification} is not {@code off}, and in {@code strict} mode also
 * checks that a principal token was issued by floci-oci ({@link SecurityTokenAuthority}) and a user
 * session token by a trusted public key.
 */
public final class OciSignatureParser {

    private static final Logger LOG = Logger.getLogger(OciSignatureParser.class);
    private static final Pattern PARAM = Pattern.compile("(\\w+)=\"([^\"]*)\"");
    private static final String SECURITY_TOKEN_PREFIX = "ST$";
    private static final String RESOURCE_TENANT = "res_tenant";
    private static final ObjectMapper JSON = CoreJackson.jsonMapper();

    private OciSignatureParser() {
    }

    /**
     * Extracts the caller identity from an Authorization header.
     * Returns empty when the header is absent, not a Signature scheme,
     * or its keyId is neither {@code tenancy/user/fingerprint} nor a security token
     * carrying {@code tenant} and {@code sub} claims.
     */
    public static Optional<AuthContext> parse(String authorizationHeader) {
        String keyId = parameters(authorizationHeader).get("keyid");
        if (keyId == null) {
            return Optional.empty();
        }
        if (keyId.startsWith(SECURITY_TOKEN_PREFIX)) {
            return fromSecurityToken(keyId.substring(SECURITY_TOKEN_PREFIX.length()));
        }
        String[] parts = keyId.split("/");
        if (parts.length != 3 || parts[0].isBlank() || parts[1].isBlank() || parts[2].isBlank()) {
            return Optional.empty();
        }
        return Optional.of(AuthContext.apiKey(parts[0], parts[1], parts[2]));
    }

    /**
     * The caller named by an unverified security-token JWT, or empty when it is not a JWT or lacks a
     * {@code sub} claim and a {@code tenant} or, for a resource principal, {@code res_tenant} claim
     * without a slash.
     * A security token has no key fingerprint.
     */
    private static Optional<AuthContext> fromSecurityToken(String token) {
        Optional<JsonNode> claims = claims(token);
        if (claims.isEmpty()) {
            return Optional.empty();
        }
        String tenant = textClaim(claims.get(), "tenant");
        if (tenant == null) {
            tenant = textClaim(claims.get(), RESOURCE_TENANT);
        }
        String subject = textClaim(claims.get(), "sub");
        // A tenancy names a storage partition, which ends at the first slash; an OCID never has one.
        if (tenant == null || subject == null || tenant.indexOf('/') >= 0) {
            return Optional.empty();
        }
        return Optional.of(AuthContext.securityToken(tenant, subject));
    }

    /**
     * The session public key a {@code keyId="ST$<jwt>"} signature is made with: the JWT's {@code jwk}
     * claim (oci-java-sdk {@code SecurityTokenAdapter}, {@code JWK = "jwk"}). oci-java-sdk reads the claim
     * as a JSON string; a JSON object is accepted too. Empty for an API-key keyId, or when the claim is
     * absent or not an RSA JWK.
     */
    public static Optional<PublicKey> securityTokenPublicKey(String authorizationHeader) {
        Optional<JsonNode> claims = securityToken(authorizationHeader).flatMap(OciSignatureParser::claims);
        JsonNode jwk = claims.map(found -> found.get("jwk")).orElse(null);
        if (jwk != null && jwk.isString()) {
            try {
                jwk = JSON.readTree(jwk.asString());
            } catch (JacksonException e) {
                LOG.debugv("Security token jwk claim is not JSON: {0}", e.getMessage());
                return Optional.empty();
            }
        }
        return PublicKeys.fromJwk(jwk);
    }

    /** The JWT of a {@code keyId="ST$<jwt>"} signature, or empty for any other keyId. */
    public static Optional<String> securityToken(String authorizationHeader) {
        String keyId = parameters(authorizationHeader).get("keyid");
        if (keyId == null || !keyId.startsWith(SECURITY_TOKEN_PREFIX)) {
            return Optional.empty();
        }
        return Optional.of(keyId.substring(SECURITY_TOKEN_PREFIX.length()));
    }

    /**
     * Whether a security token names a principal floci-oci issues tokens for: an instance
     * ({@code ptype=instance}) or a resource ({@code ptype=resource}, or a {@code res_tenant} claim).
     * The {@code ptype} values are the ones in oci-go-sdk's {@code jwt_test.go} and
     * {@code resource_principal_key_provider_test.go}. A user session token is neither.
     */
    public static boolean isPrincipalToken(String token) {
        Optional<JsonNode> claims = claims(token);
        if (claims.isEmpty()) {
            return false;
        }
        String type = textClaim(claims.get(), "ptype");
        return "instance".equals(type) || "resource".equals(type) || textClaim(claims.get(), RESOURCE_TENANT) != null;
    }

    /** A numeric claim of a JWT, such as {@code exp}, or empty when it is absent or not a number. */
    public static Optional<Long> numericClaim(String token, String name) {
        return claims(token).map(found -> found.get(name))
                .filter(JsonNode::isNumber)
                .map(JsonNode::asLong);
    }

    private static Optional<JsonNode> claims(String token) {
        String[] segments = token.split("\\.", -1);
        if (segments.length != 3) {
            return Optional.empty();
        }
        try {
            return Optional.ofNullable(JSON.readTree(Base64.getUrlDecoder().decode(segments[1])));
        } catch (IllegalArgumentException | JacksonException e) {
            LOG.debugv("Security token keyId has an unreadable JWT payload: {0}", e.getMessage());
            return Optional.empty();
        }
    }

    private static String textClaim(JsonNode claims, String name) {
        JsonNode claim = claims == null ? null : claims.get(name);
        return claim != null && claim.isString() && !claim.asString().isBlank() ? claim.asString() : null;
    }

    /**
     * The Signature parameters ({@code keyid}, {@code algorithm}, {@code headers},
     * {@code signature}, {@code version}) with lower-cased names.
     * Empty when the value is absent or not a Signature scheme.
     */
    public static Map<String, String> parameters(String authorizationHeader) {
        Map<String, String> params = new LinkedHashMap<>();
        if (!isSignatureScheme(authorizationHeader)) {
            return params;
        }
        Matcher m = PARAM.matcher(authorizationHeader.trim().substring("signature ".length()));
        while (m.find()) {
            params.put(m.group(1).toLowerCase(Locale.ROOT), m.group(2));
        }
        return params;
    }

    /** True when the header uses the Signature scheme at all (even if malformed). */
    public static boolean isSignatureScheme(String authorizationHeader) {
        return authorizationHeader != null
                && authorizationHeader.trim().toLowerCase(Locale.ROOT).startsWith("signature ");
    }
}
