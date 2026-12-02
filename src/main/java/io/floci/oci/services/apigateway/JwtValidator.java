package io.floci.oci.services.apigateway;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jboss.logging.Logger;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.RSAPublicKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Validates a JSON Web Token the way an API Gateway token authentication policy does
 * (local/oracle/oci-docs/apigw-jwt.md, apigw-jwt-json.md, apigw-jwt-legacy.md): the signature against
 * the policy's RSA public keys, then {@code exp} (always), {@code nbf} (when present), {@code iss},
 * {@code aud} and the {@code verifyClaims}, with {@code maxClockSkewInSeconds} of tolerance.
 *
 * <p>RSA is the only key type the docs allow, so the token's {@code alg} must be RS256, RS384 or
 * RS512 (inferred: the docs name no list). A key is picked by the token's {@code kid}; a token
 * without one is tried against every key (inferred).
 */
final class JwtValidator {

    private static final Logger LOG = Logger.getLogger(JwtValidator.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> JSON_OBJECT = new TypeReference<>() {};
    private static final Map<String, String> ALGORITHMS = Map.of(
            "RS256", "SHA256withRSA", "RS384", "SHA384withRSA", "RS512", "SHA512withRSA");

    /** A public key from a policy or a JWKS, with the {@code kid} it answers to and its optional {@code alg}. */
    record VerificationKey(String kid, String alg, PublicKey key) {
    }

    /**
     * What a valid token must also satisfy. An empty {@code issuers} or {@code audiences} list checks
     * nothing: a TOKEN_AUTHENTICATION policy may leave {@code additionalValidationPolicy} out.
     */
    record Rules(List<String> issuers, List<String> audiences, List<Map<String, Object>> verifyClaims,
                 long clockSkewSeconds) {
    }

    /** A token that is not well formed, not signed by a known key, or whose claims do not satisfy the rules. */
    static final class InvalidToken extends Exception {
        InvalidToken(String message) {
            super(message);
        }
    }

    /** A token split and decoded, before any check. */
    record Jwt(Map<String, Object> header, Map<String, Object> claims, byte[] signingInput, byte[] signature) {

        String alg() {
            return header.get("alg") instanceof String alg ? alg : null;
        }

        String kid() {
            return header.get("kid") instanceof String kid ? kid : null;
        }
    }

    private JwtValidator() {
    }

    static Jwt decode(String token) throws InvalidToken {
        String[] parts = token.trim().split("\\.", -1);
        if (parts.length != 3) {
            throw new InvalidToken("the token is not a JWT");
        }
        try {
            Base64.Decoder decoder = Base64.getUrlDecoder();
            Map<String, Object> header = MAPPER.readValue(decoder.decode(parts[0]), JSON_OBJECT);
            Map<String, Object> claims = MAPPER.readValue(decoder.decode(parts[1]), JSON_OBJECT);
            if (header == null || claims == null) {
                throw new InvalidToken("the token's header and payload must be JSON objects");
            }
            byte[] signature = decoder.decode(parts[2]);
            return new Jwt(header, claims, (parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII),
                    signature);
        } catch (IllegalArgumentException | IOException e) {
            throw new InvalidToken("the token is not a JWT: " + e.getMessage());
        }
    }

    static void verifySignature(Jwt jwt, List<VerificationKey> keys) throws InvalidToken {
        String alg = jwt.alg();
        String javaAlgorithm = alg == null ? null : ALGORITHMS.get(alg);
        if (javaAlgorithm == null) {
            throw new InvalidToken("unsupported alg " + alg);
        }
        String kid = jwt.kid();
        List<VerificationKey> candidates = keys.stream()
                .filter(key -> kid == null || kid.equals(key.kid()))
                .filter(key -> key.alg() == null || key.alg().equals(alg))
                .toList();
        if (candidates.isEmpty()) {
            throw new InvalidToken("no public key matches kid " + kid);
        }
        for (VerificationKey candidate : candidates) {
            try {
                Signature verifier = Signature.getInstance(javaAlgorithm);
                verifier.initVerify(candidate.key());
                verifier.update(jwt.signingInput());
                if (verifier.verify(jwt.signature())) {
                    return;
                }
            } catch (GeneralSecurityException e) {
                // A key that cannot check this signature (another modulus size, say) is just not the
                // signer; the next candidate may be.
                LOG.debugv("Key {0} cannot check the token's signature: {1}", candidate.kid(), e.getMessage());
            }
        }
        throw new InvalidToken("the signature does not verify");
    }

    static void verifyClaims(Jwt jwt, Rules rules, Instant now) throws InvalidToken {
        Map<String, Object> claims = jwt.claims();
        long skew = rules.clockSkewSeconds();
        if (!(claims.get("exp") instanceof Number exp)) {
            throw new InvalidToken("the token has no exp claim");
        }
        if (now.getEpochSecond() >= exp.longValue() + skew) {
            throw new InvalidToken("the token has expired");
        }
        if (claims.get("nbf") instanceof Number nbf && now.getEpochSecond() + skew < nbf.longValue()) {
            throw new InvalidToken("the token is not valid yet");
        }
        if (!rules.issuers().isEmpty()
                && !(claims.get("iss") instanceof String iss && rules.issuers().contains(iss))) {
            throw new InvalidToken("the token's issuer is not allowed");
        }
        if (!rules.audiences().isEmpty()
                && strings(claims.get("aud")).stream().noneMatch(rules.audiences()::contains)) {
            throw new InvalidToken("the token's audience is not allowed");
        }
        for (Map<String, Object> claim : rules.verifyClaims()) {
            String key = (String) claim.get("key");
            Object value = claims.get(key);
            if (value == null) {
                if (Boolean.TRUE.equals(claim.get("isRequired"))) {
                    throw new InvalidToken("the token has no " + key + " claim");
                }
                continue;
            }
            if (claim.get("values") instanceof List<?> accepted && !accepted.isEmpty()
                    && strings(value).stream().noneMatch(accepted::contains)) {
                throw new InvalidToken("the token's " + key + " claim has a value that is not allowed");
            }
        }
    }

    /**
     * The access scopes of a {@code scope} claim or an authorizer's {@code scope}: a JSON array of
     * strings or one space-separated string (local/oracle/oci-docs/apigw-authorizer-create.md).
     */
    static Set<String> scopes(Object scope) {
        Set<String> scopes = new LinkedHashSet<>();
        for (String entry : strings(scope)) {
            for (String part : entry.split(" ")) {
                if (!part.isBlank()) {
                    scopes.add(part);
                }
            }
        }
        return scopes;
    }

    /**
     * Key-value pairs as the {@code request.auth} table holds them: a string as it is, any other value
     * as its JSON text (inferred: the docs only show string values).
     */
    static Map<String, String> authTable(Map<String, Object> values) {
        Map<String, String> table = new LinkedHashMap<>();
        values.forEach((key, value) -> {
            if (value instanceof String text) {
                table.put(key, text);
            } else if (value != null) {
                try {
                    table.put(key, MAPPER.writeValueAsString(value));
                } catch (JsonProcessingException e) {
                    table.put(key, String.valueOf(value));
                }
            }
        });
        return table;
    }

    /** An RSA JSON Web Key (oci-go-sdk/apigateway JsonWebKey): {@code kty} RSA with {@code n} and {@code e}. */
    static VerificationKey fromJwk(Map<?, ?> jwk) throws GeneralSecurityException {
        if (!"RSA".equals(jwk.get("kty")) || !(jwk.get("n") instanceof String n) || !(jwk.get("e") instanceof String e)) {
            throw new GeneralSecurityException("not an RSA JSON Web Key");
        }
        try {
            Base64.Decoder decoder = Base64.getUrlDecoder();
            RSAPublicKeySpec spec = new RSAPublicKeySpec(new BigInteger(1, decoder.decode(n)),
                    new BigInteger(1, decoder.decode(e)));
            PublicKey key = KeyFactory.getInstance("RSA").generatePublic(spec);
            return new VerificationKey(jwk.get("kid") instanceof String kid ? kid : null,
                    jwk.get("alg") instanceof String alg ? alg : null, key);
        } catch (IllegalArgumentException ex) {
            throw new GeneralSecurityException("the JSON Web Key's n or e is not base64url", ex);
        }
    }

    /**
     * A PEM key (oci-go-sdk/apigateway PemEncodedPublicKey): a {@code PUBLIC KEY} (SubjectPublicKeyInfo)
     * or a {@code CERTIFICATE} whose public key is RSA. Line breaks are optional, as in the docs' example.
     */
    static VerificationKey fromPem(String kid, String pem) throws GeneralSecurityException {
        String text = pem.trim();
        boolean certificate = text.contains("BEGIN CERTIFICATE");
        String base64 = text.replaceAll("-----(BEGIN|END) [A-Z ]+-----", "").replaceAll("\\s", "");
        byte[] der;
        try {
            der = Base64.getDecoder().decode(base64);
        } catch (IllegalArgumentException e) {
            throw new GeneralSecurityException("the PEM key is not base64", e);
        }
        PublicKey key = certificate
                ? CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(der))
                        .getPublicKey()
                : KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(der));
        if (!(key instanceof RSAPublicKey)) {
            throw new GeneralSecurityException("the PEM key is not an RSA key");
        }
        return new VerificationKey(kid, null, key);
    }

    /** The RSA keys of a JWKS document ({@code {"keys": [...]}}); keys of other types or uses are skipped. */
    static List<VerificationKey> fromJwks(byte[] document) throws GeneralSecurityException {
        Map<String, Object> jwks;
        try {
            jwks = MAPPER.readValue(document, JSON_OBJECT);
        } catch (IOException e) {
            throw new GeneralSecurityException("the JWKS is not JSON", e);
        }
        if (!(jwks.get("keys") instanceof List<?> entries)) {
            throw new GeneralSecurityException("the JWKS has no keys");
        }
        List<VerificationKey> keys = new ArrayList<>();
        for (Object entry : entries) {
            if (entry instanceof Map<?, ?> jwk && "RSA".equals(jwk.get("kty"))
                    && (jwk.get("use") == null || "sig".equals(jwk.get("use")))) {
                keys.add(fromJwk(jwk));
            }
        }
        return keys;
    }

    private static List<String> strings(Object value) {
        if (value instanceof String text) {
            return List.of(text);
        }
        if (value instanceof List<?> list) {
            return list.stream().filter(String.class::isInstance).map(String.class::cast).toList();
        }
        return value == null ? List.of() : List.of(String.valueOf(value));
    }
}
