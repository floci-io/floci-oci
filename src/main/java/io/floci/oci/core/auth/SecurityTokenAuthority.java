package io.floci.oci.core.auth;

import io.floci.core.json.CoreJackson;
import jakarta.enterprise.context.ApplicationScoped;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The issuer of the principal security tokens floci-oci hands out: one RSA key, made at first use and
 * kept for the life of the process, signs every token as an RS256 JWT, and {@link RequestAuthenticator}
 * checks that signature when a request presents the token under {@code keyId="ST$<jwt>"} in
 * {@code strict} mode.
 *
 * <p>Instance principal tokens from {@code /v1/x509}, and the resource principal tokens Functions hands its
 * containers, are issued here. A resource principal token
 * (oci-go-sdk {@code resource_principal_key_provider.go}: claims {@code res_tenant},
 * {@code res_compartment}, {@code ptype=resource}) is checked against the same key, so the only resource
 * principal tokens {@code strict} mode accepts are ones floci-oci signed. Oracle's own token issuer key
 * is not available, so a token Oracle issued never verifies here.
 */
@ApplicationScoped
public class SecurityTokenAuthority {

    private static final Logger LOG = Logger.getLogger(SecurityTokenAuthority.class);
    private static final String SIGNATURE_ALGORITHM = "SHA256withRSA";
    private static final String KEY_ID = "floci-oci-principals";
    private static final ObjectMapper JSON = CoreJackson.jsonMapper();
    private static final Base64.Encoder URL = Base64.getUrlEncoder().withoutPadding();

    private final SecureRandom random = new SecureRandom();
    private volatile KeyPair keys;

    /** A JWT over {@code claims}, signed RS256 with floci-oci's token key. */
    public String issue(Map<String, Object> claims) {
        try {
            Map<String, Object> header = new LinkedHashMap<>();
            header.put("alg", "RS256");
            header.put("typ", "JWT");
            header.put("kid", KEY_ID);
            String signingInput = URL.encodeToString(JSON.writeValueAsBytes(header)) + "."
                    + URL.encodeToString(JSON.writeValueAsBytes(claims));
            Signature signer = Signature.getInstance(SIGNATURE_ALGORITHM);
            signer.initSign(keys().getPrivate());
            signer.update(signingInput.getBytes(StandardCharsets.US_ASCII));
            return signingInput + "." + URL.encodeToString(signer.sign());
        } catch (JacksonException | GeneralSecurityException e) {
            throw new IllegalStateException("Could not sign the security token", e);
        }
    }

    /** Whether {@code jwt} carries a valid RS256 signature by floci-oci's token key. Claims are not checked. */
    public boolean issued(String jwt) {
        return signedBy(jwt, keys().getPublic());
    }

    /** Whether {@code jwt} carries a valid RS256 signature by {@code issuer}. Claims are not checked. */
    static boolean signedBy(String jwt, PublicKey issuer) {
        String[] segments = jwt == null ? new String[0] : jwt.split("\\.", -1);
        if (segments.length != 3) {
            return false;
        }
        try {
            Signature verifier = Signature.getInstance(SIGNATURE_ALGORITHM);
            verifier.initVerify(issuer);
            verifier.update((segments[0] + "." + segments[1]).getBytes(StandardCharsets.US_ASCII));
            return verifier.verify(Base64.getUrlDecoder().decode(segments[2]));
        } catch (IllegalArgumentException | GeneralSecurityException e) {
            LOG.debugv("Security token signature is unreadable: {0}", e.getMessage());
            return false;
        }
    }

    /**
     * The {@code jwk} claim for a session key, as a JSON string: oci-java-sdk's {@code SecurityTokenAdapter}
     * reads the claim with {@code getStringClaim("jwk")}.
     */
    public static String jwk(RSAPublicKey sessionKey) {
        Map<String, Object> jwk = new LinkedHashMap<>();
        jwk.put("kid", "floci-oci-session");
        jwk.put("n", unsigned(sessionKey.getModulus()));
        jwk.put("e", unsigned(sessionKey.getPublicExponent()));
        jwk.put("kty", "RSA");
        jwk.put("alg", "RS256");
        jwk.put("use", "sig");
        try {
            return JSON.writeValueAsString(jwk);
        } catch (JacksonException e) {
            throw new IllegalStateException("Could not write the jwk claim", e);
        }
    }

    private KeyPair keys() {
        KeyPair current = keys;
        if (current != null) {
            return current;
        }
        synchronized (this) {
            if (keys == null) {
                try {
                    KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
                    generator.initialize(2048, random);
                    keys = generator.generateKeyPair();
                } catch (GeneralSecurityException e) {
                    throw new IllegalStateException("Could not make the security token key", e);
                }
            }
            return keys;
        }
    }

    private static String unsigned(BigInteger value) {
        byte[] bytes = value.toByteArray();
        if (bytes.length > 1 && bytes[0] == 0) {
            bytes = Arrays.copyOfRange(bytes, 1, bytes.length);
        }
        return URL.encodeToString(bytes);
    }
}
