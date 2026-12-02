package io.floci.oci.services.apigateway;

import io.floci.oci.core.common.JacksonConfig;
import tools.jackson.databind.ObjectMapper;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/** RSA keys and signed JWTs for the API Gateway authentication tests, built with java.security only. */
final class TestJwts {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    static final String ISSUER = "https://issuer.example";
    static final String AUDIENCE = "api.floci";

    private TestJwts() {
    }

    static KeyPair rsa() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return generator.generateKeyPair();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A JSON_WEB_KEY static key, the shape of oci-go-sdk/apigateway JsonWebKey. */
    static Map<String, Object> jwk(KeyPair keys, String kid) {
        RSAPublicKey key = (RSAPublicKey) keys.getPublic();
        Map<String, Object> jwk = new LinkedHashMap<>();
        jwk.put("format", "JSON_WEB_KEY");
        jwk.put("kid", kid);
        jwk.put("kty", "RSA");
        jwk.put("n", base64Url(unsigned(key.getModulus())));
        jwk.put("e", base64Url(unsigned(key.getPublicExponent())));
        jwk.put("alg", "RS256");
        jwk.put("use", "sig");
        return jwk;
    }

    static String pem(KeyPair keys) {
        return "-----BEGIN PUBLIC KEY-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
                        .encodeToString(keys.getPublic().getEncoded())
                + "\n-----END PUBLIC KEY-----";
    }

    /** Standard claims: the test issuer and audience, issued now and valid for five minutes. */
    static Map<String, Object> claims() {
        long now = Instant.now().getEpochSecond();
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("iss", ISSUER);
        claims.put("aud", AUDIENCE);
        claims.put("sub", "jdoe");
        claims.put("iat", now);
        claims.put("exp", now + 300);
        return claims;
    }

    static String sign(KeyPair keys, String kid, Map<String, Object> claims) {
        return sign(keys.getPrivate(), "RS256", kid, claims);
    }

    static String sign(PrivateKey key, String alg, String kid, Map<String, Object> claims) {
        try {
            Map<String, Object> header = new LinkedHashMap<>();
            header.put("alg", alg);
            header.put("typ", "JWT");
            if (kid != null) {
                header.put("kid", kid);
            }
            String input = base64Url(MAPPER.writeValueAsBytes(header)) + "." + base64Url(MAPPER.writeValueAsBytes(claims));
            Signature signer = Signature.getInstance(switch (alg) {
                case "RS384" -> "SHA384withRSA";
                case "RS512" -> "SHA512withRSA";
                default -> "SHA256withRSA";
            });
            signer.initSign(key);
            signer.update(input.getBytes(StandardCharsets.US_ASCII));
            return input + "." + base64Url(signer.sign());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** An unsigned token with {@code alg} set as given, for the algorithms floci-oci refuses. */
    static String unsigned(String alg, Map<String, Object> claims) {
        try {
            return base64Url(MAPPER.writeValueAsBytes(Map.of("alg", alg))) + "."
                    + base64Url(MAPPER.writeValueAsBytes(claims)) + ".";
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static String base64Url(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static byte[] unsigned(BigInteger value) {
        byte[] bytes = value.toByteArray();
        return bytes[0] == 0 ? Arrays.copyOfRange(bytes, 1, bytes.length) : bytes;
    }
}
