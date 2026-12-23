package io.floci.oci.testing;

import io.floci.core.json.CoreJackson;
import io.floci.oci.core.auth.SecurityTokenAuthority;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Security-token JWTs shaped like the ones {@code oci session authenticate} stores, for
 * {@code keyId="ST$<jwt>"} signatures. floci-oci verifies a JWT's own signature only for the principal
 * tokens it issues, so a session token's signature segment is filler of a 2048-bit RSA signature's length, and the {@code jwk} claim carries a modulus of the
 * same size so the token is as long as a real one.
 */
public final class SecurityTokens {

    private static final ObjectMapper JSON = CoreJackson.jsonMapper();
    private static final Base64.Encoder URL = Base64.getUrlEncoder().withoutPadding();

    private SecurityTokens() {
    }

    /** A session token whose {@code tenant} and {@code sub} claims name {@code tenancyId} and {@code userId}. */
    public static String session(String tenancyId, String userId) {
        return jwt("{\"sub\":\"" + userId + "\",\"tenant\":\"" + tenancyId + "\",\"ttype\":\"login\","
                + "\"iss\":\"authService.oracle.com\",\"aud\":\"oci\",\"iat\":1793000000,\"exp\":1793003600,"
                + "\"jwk\":{\"kid\":\"" + userId + "\",\"kty\":\"RSA\",\"alg\":\"RS256\",\"use\":\"sig\","
                + "\"e\":\"AQAB\",\"n\":\"" + filler(342) + "\"}}");
    }

    /**
     * A session token whose {@code jwk} claim is {@code sessionKey}, as a JSON string, the form
     * oci-java-sdk's {@code SecurityTokenAdapter} reads with {@code getStringClaim("jwk")}.
     */
    public static String session(String tenancyId, String userId, RSAPublicKey sessionKey) {
        String jwk = "{\\\"kid\\\":\\\"" + userId + "\\\",\\\"kty\\\":\\\"RSA\\\",\\\"alg\\\":\\\"RS256\\\","
                + "\\\"use\\\":\\\"sig\\\",\\\"e\\\":\\\"" + unsigned(sessionKey.getPublicExponent()) + "\\\","
                + "\\\"n\\\":\\\"" + unsigned(sessionKey.getModulus()) + "\\\"}";
        return jwt("{\"sub\":\"" + userId + "\",\"tenant\":\"" + tenancyId + "\",\"ttype\":\"login\","
                + "\"iss\":\"authService.oracle.com\",\"aud\":\"oci\",\"iat\":1793000000,\"exp\":1793003600,"
                + "\"jwk\":\"" + jwk + "\"}");
    }

    /** A session token bound to {@code sessionKey} and signed RS256 by {@code issuer}, expiring at {@code expiry}. */
    public static String issuedSession(String tenancyId, String userId, RSAPublicKey sessionKey, Instant expiry,
                                       PrivateKey issuer) {
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("sub", userId);
        claims.put("tenant", tenancyId);
        claims.put("ttype", "login");
        claims.put("exp", expiry.getEpochSecond());
        claims.put("jwk", SecurityTokenAuthority.jwk(sessionKey));
        String unsigned = unsigned(claims);
        String signingInput = unsigned.substring(0, unsigned.lastIndexOf('.'));
        try {
            Signature signer = Signature.getInstance("SHA256withRSA");
            signer.initSign(issuer);
            signer.update(signingInput.getBytes(StandardCharsets.US_ASCII));
            return signingInput + "." + URL.encodeToString(signer.sign());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * The claims of a resource principal session token, as oci-go-sdk's
     * {@code resource_principal_key_provider_test.go} shapes them ({@code res_tenant}, {@code res_compartment},
     * {@code ptype=resource}), bound to {@code sessionKey} and expiring at {@code expiry}. Sign them with
     * {@code SecurityTokenAuthority.issue} for a token floci-oci issued, or pass them to {@link #unsigned}.
     */
    public static Map<String, Object> resourcePrincipalClaims(String tenancyId, String compartmentId,
                                                              String resourceId, RSAPublicKey sessionKey,
                                                              Instant expiry) {
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("sub", resourceId);
        claims.put("res_tenant", tenancyId);
        claims.put("res_compartment", compartmentId);
        claims.put("res_id", resourceId);
        claims.put("res_type", "fnfunc");
        claims.put("ptype", "resource");
        claims.put("iss", "authService.oracle.com");
        claims.put("aud", "oci");
        claims.put("iat", expiry.minusSeconds(3600).getEpochSecond());
        claims.put("exp", expiry.getEpochSecond());
        claims.put("jwk", SecurityTokenAuthority.jwk(sessionKey));
        return claims;
    }

    /** A token over {@code claims} whose signature segment is filler, so no issuer key verifies it. */
    public static String unsigned(Map<String, Object> claims) {
        try {
            return jwt(JSON.writeValueAsString(claims));
        } catch (JacksonException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String unsigned(BigInteger value) {
        byte[] bytes = value.toByteArray();
        if (bytes.length > 1 && bytes[0] == 0) {
            bytes = Arrays.copyOfRange(bytes, 1, bytes.length);
        }
        return URL.encodeToString(bytes);
    }

    /** A token with exactly the given claims, to exercise missing or malformed ones. */
    public static String jwt(String claimsJson) {
        String header = URL.encodeToString("{\"alg\":\"RS256\",\"kid\":\"asw\",\"typ\":\"JWT\"}"
                .getBytes(StandardCharsets.UTF_8));
        String payload = URL.encodeToString(claimsJson.getBytes(StandardCharsets.UTF_8));
        return header + "." + payload + "." + filler(342);
    }

    private static String filler(int length) {
        return "A".repeat(length);
    }
}
