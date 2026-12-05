package io.floci.oci.services.functions;

import io.floci.oci.core.auth.SecurityTokenAuthority;
import io.floci.oci.services.functions.model.StoredFunction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * The resource principal each function runs as. A function container gets the version 2.2 variables
 * that oci-go-sdk {@code ResourcePrincipalConfigurationProvider}, oci-python-sdk
 * {@code get_resource_principals_signer} and oci-java-sdk {@code ResourcePrincipalAuthenticationDetailsProvider}
 * read: {@code OCI_RESOURCE_PRINCIPAL_VERSION=2.2}, the session token in {@code OCI_RESOURCE_PRINCIPAL_RPST},
 * its private key in {@code OCI_RESOURCE_PRINCIPAL_PRIVATE_PEM} and {@code OCI_RESOURCE_PRINCIPAL_REGION}.
 * The values are the contents, not file paths: the SDKs accept both, and fnserver passes a function's
 * config to its container as environment.
 *
 * <p>The token is a {@link SecurityTokenAuthority} JWT for the function ({@code sub}, {@code ptype=resource},
 * {@code res_type=fnfunc}, {@code res_tenant}, {@code res_compartment}), so {@code strict} signature
 * verification accepts it. Session keys stay in memory: a restart mints new credentials, as the token
 * key is new then too.
 */
@ApplicationScoped
public class FunctionResourcePrincipals {

    static final String VERSION = "OCI_RESOURCE_PRINCIPAL_VERSION";
    static final String RPST = "OCI_RESOURCE_PRINCIPAL_RPST";
    static final String PRIVATE_PEM = "OCI_RESOURCE_PRINCIPAL_PRIVATE_PEM";
    static final String REGION = "OCI_RESOURCE_PRINCIPAL_REGION";
    static final String RESOURCE_TYPE = "fnfunc";

    /** How long a token is valid. */
    static final Duration TOKEN_VALIDITY = Duration.ofHours(1);
    /**
     * A token with less than this left is replaced before the next invoke, so a container always starts
     * with one that outlives the longest function timeout (300 seconds) by far.
     */
    static final Duration TOKEN_RENEWAL = Duration.ofMinutes(30);

    private final SecurityTokenAuthority tokens;
    private final Clock clock;
    private final ConcurrentMap<String, Credentials> credentials = new ConcurrentHashMap<>();

    /** One function's session key and token, and what the token was minted for. */
    record Credentials(String token, String privateKeyPem, Instant expires, String tenancyId,
                       String compartmentId, String region) {
    }

    @Inject
    public FunctionResourcePrincipals(SecurityTokenAuthority tokens) {
        this(tokens, Clock.systemUTC());
    }

    FunctionResourcePrincipals(SecurityTokenAuthority tokens, Clock clock) {
        this.tokens = tokens;
        this.clock = clock;
    }

    /**
     * The resource principal environment for {@code fn}, in {@code tenancyId} and {@code region}: the
     * current credentials, or new ones when there are none, they are close to expiry or the function
     * moved. The compartment is read once, so the token and the credentials it is checked against
     * always name the same one, even while the function is being moved.
     */
    public Map<String, String> environment(StoredFunction fn, String tenancyId, String region) {
        String compartmentId = fn.getCompartmentId();
        Credentials current = credentials.compute(fn.getId(), (id, held) ->
                held != null && fresh(held, compartmentId, tenancyId, region)
                        ? held : mint(fn.getId(), compartmentId, tenancyId, region));
        Map<String, String> env = new LinkedHashMap<>();
        env.put(VERSION, "2.2");
        env.put(RPST, current.token());
        env.put(PRIVATE_PEM, current.privateKeyPem());
        env.put(REGION, region);
        return env;
    }

    public void forget(String functionId) {
        credentials.remove(functionId);
    }

    public void clear() {
        credentials.clear();
    }

    private boolean fresh(Credentials held, String compartmentId, String tenancyId, String region) {
        return clock.instant().plus(TOKEN_RENEWAL).isBefore(held.expires())
                && Objects.equals(held.tenancyId(), tenancyId)
                && Objects.equals(held.compartmentId(), compartmentId)
                && Objects.equals(held.region(), region)
                && tokens.issued(held.token());
    }

    private Credentials mint(String functionId, String compartmentId, String tenancyId, String region) {
        KeyPair session = sessionKeys();
        Instant now = clock.instant();
        Instant expires = now.plus(TOKEN_VALIDITY);
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("sub", functionId);
        claims.put("iss", "authService.oracle.com");
        claims.put("aud", "oci");
        claims.put("ptype", "resource");
        claims.put("res_type", RESOURCE_TYPE);
        claims.put("res_tenant", tenancyId);
        claims.put("res_compartment", compartmentId);
        claims.put("iat", now.getEpochSecond());
        claims.put("exp", expires.getEpochSecond());
        claims.put("jti", UUID.randomUUID().toString());
        claims.put("jwk", SecurityTokenAuthority.jwk((RSAPublicKey) session.getPublic()));
        return new Credentials(tokens.issue(claims), pem(session), expires, tenancyId, compartmentId, region);
    }

    private static KeyPair sessionKeys() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return generator.generateKeyPair();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Could not make a resource principal session key", e);
        }
    }

    /** A PKCS#8 {@code PRIVATE KEY} PEM, which the Go, Python and Java SDKs all parse. */
    private static String pem(KeyPair session) {
        return "-----BEGIN PRIVATE KEY-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
                        .encodeToString(session.getPrivate().getEncoded())
                + "\n-----END PRIVATE KEY-----\n";
    }
}
