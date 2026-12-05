package io.floci.oci.services.functions;

import io.floci.oci.config.EmulatorConfig.SignatureVerificationMode;
import io.floci.oci.core.auth.AuthContext;
import io.floci.oci.core.auth.OciSignatureParser;
import io.floci.oci.core.auth.RequestAuthenticator;
import io.floci.oci.core.auth.SecurityTokenAuthority;
import io.floci.oci.services.functions.model.StoredFunction;
import io.floci.oci.testing.OciRequestSigner;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class FunctionResourcePrincipalsTest {

    private static final Instant NOW = Instant.parse("2026-12-03T10:00:00Z");
    private static final String TENANCY = "ocid1.tenancy.oc1..t";
    private static final String COMPARTMENT = "ocid1.compartment.oc1..c";
    private static final String FUNCTION = "ocid1.fnfunc.oc1.iad.f";
    private static final String REGION = "us-ashburn-1";
    private static final ObjectMapper JSON = new ObjectMapper();

    private final SecurityTokenAuthority tokens = new SecurityTokenAuthority();
    private final MutableClock clock = new MutableClock(NOW);
    private final FunctionResourcePrincipals principals = new FunctionResourcePrincipals(tokens, clock);

    private static StoredFunction function(String compartmentId) {
        StoredFunction fn = new StoredFunction();
        fn.setId(FUNCTION);
        fn.setCompartmentId(compartmentId);
        return fn;
    }

    private static JsonNode claims(String jwt) {
        String[] segments = jwt.split("\\.");
        return JSON.readTree(new String(Base64.getUrlDecoder().decode(segments[1]), StandardCharsets.UTF_8));
    }

    private static PrivateKey privateKey(String pem) throws Exception {
        String body = pem.replace("-----BEGIN PRIVATE KEY-----", "").replace("-----END PRIVATE KEY-----", "")
                .replaceAll("\\s", "");
        return KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(body)));
    }

    @Test
    void environmentCarriesTheVersion22VariablesForTheFunction() {
        Map<String, String> env = principals.environment(function(COMPARTMENT), TENANCY, REGION);

        assertEquals("2.2", env.get("OCI_RESOURCE_PRINCIPAL_VERSION"));
        assertEquals(REGION, env.get("OCI_RESOURCE_PRINCIPAL_REGION"));
        assertTrue(env.get("OCI_RESOURCE_PRINCIPAL_PRIVATE_PEM").startsWith("-----BEGIN PRIVATE KEY-----\n"));
        assertTrue(tokens.issued(env.get("OCI_RESOURCE_PRINCIPAL_RPST")));
        assertEquals(4, env.size());
    }

    @Test
    void tokenNamesTheFunctionAsAResourceOfItsTenancyAndCompartment() {
        JsonNode claims = claims(principals.environment(function(COMPARTMENT), TENANCY, REGION)
                .get("OCI_RESOURCE_PRINCIPAL_RPST"));

        assertEquals(FUNCTION, claims.get("sub").asString());
        assertEquals("resource", claims.get("ptype").asString());
        assertEquals("fnfunc", claims.get("res_type").asString());
        assertEquals(TENANCY, claims.get("res_tenant").asString());
        assertEquals(COMPARTMENT, claims.get("res_compartment").asString());
        assertEquals("oci", claims.get("aud").asString());
        assertEquals(NOW.getEpochSecond(), claims.get("iat").asLong());
        assertEquals(NOW.plus(Duration.ofHours(1)).getEpochSecond(), claims.get("exp").asLong());
        assertTrue(claims.get("jwk").isString(), "oci-java-sdk reads jwk with getStringClaim");
    }

    @Test
    void strictVerificationAcceptsARequestSignedWithTheSessionKey() throws Exception {
        Map<String, String> env = principals.environment(function(COMPARTMENT), TENANCY, REGION);
        RequestAuthenticator strict = new RequestAuthenticator(SignatureVerificationMode.STRICT, List.of(),
                caller -> Optional.empty(), tokens, Clock.fixed(NOW, ZoneOffset.UTC));
        Map<String, String> headers = OciRequestSigner.of("ST$" + env.get("OCI_RESOURCE_PRINCIPAL_RPST"),
                        privateKey(env.get("OCI_RESOURCE_PRINCIPAL_PRIVATE_PEM")))
                .sign("GET", "/20160918/compartments/" + COMPARTMENT, "localhost", NOW, null, null);
        AuthContext caller = OciSignatureParser.parse(headers.get("authorization")).orElseThrow();

        RequestAuthenticator.Authentication outcome = strict.authenticate(caller, headers.get("authorization"),
                "GET", "/20160918/compartments/" + COMPARTMENT, headers::get);

        assertFalse(outcome.isRejected(), outcome.rejection());
        assertEquals(TENANCY, outcome.caller().tenancyId());
        assertEquals(FUNCTION, outcome.caller().userId());
    }

    @Test
    void credentialsAreKeptUntilTheTokenNearsExpiry() {
        String first = principals.environment(function(COMPARTMENT), TENANCY, REGION).get("OCI_RESOURCE_PRINCIPAL_RPST");

        clock.set(NOW.plus(Duration.ofMinutes(29)));
        String kept = principals.environment(function(COMPARTMENT), TENANCY, REGION).get("OCI_RESOURCE_PRINCIPAL_RPST");
        clock.set(NOW.plus(Duration.ofMinutes(31)));
        String renewed = principals.environment(function(COMPARTMENT), TENANCY, REGION).get("OCI_RESOURCE_PRINCIPAL_RPST");

        assertEquals(first, kept);
        assertNotEquals(first, renewed);
        assertEquals(NOW.plus(Duration.ofMinutes(91)).getEpochSecond(), claims(renewed).get("exp").asLong());
    }

    @Test
    void aMoveToAnotherCompartmentOrRegionMintsNewCredentials() {
        String first = principals.environment(function(COMPARTMENT), TENANCY, REGION).get("OCI_RESOURCE_PRINCIPAL_RPST");

        String moved = principals.environment(function("ocid1.compartment.oc1..other"), TENANCY, REGION)
                .get("OCI_RESOURCE_PRINCIPAL_RPST");
        String otherRegion = principals.environment(function("ocid1.compartment.oc1..other"), TENANCY, "us-phoenix-1")
                .get("OCI_RESOURCE_PRINCIPAL_RPST");

        assertNotEquals(first, moved);
        assertEquals("ocid1.compartment.oc1..other", claims(moved).get("res_compartment").asString());
        assertNotEquals(moved, otherRegion);
    }

    @Test
    void aFunctionMovedWhileItsTokenIsMintedGetsATokenForTheNewCompartmentNextTime() {
        String moved = "ocid1.compartment.oc1..other";
        // The first read sees the old compartment and every later read the new one, as when the
        // application moves while the token is being minted.
        StoredFunction moving = new StoredFunction() {
            private boolean read;

            @Override
            public String getCompartmentId() {
                if (read) {
                    return moved;
                }
                read = true;
                return COMPARTMENT;
            }
        };
        moving.setId(FUNCTION);

        String during = principals.environment(moving, TENANCY, REGION).get("OCI_RESOURCE_PRINCIPAL_RPST");
        String after = principals.environment(function(moved), TENANCY, REGION).get("OCI_RESOURCE_PRINCIPAL_RPST");

        assertEquals(COMPARTMENT, claims(during).get("res_compartment").asString());
        assertEquals(moved, claims(after).get("res_compartment").asString());
    }

    @Test
    void aForgottenFunctionGetsNewCredentials() {
        String first = principals.environment(function(COMPARTMENT), TENANCY, REGION).get("OCI_RESOURCE_PRINCIPAL_RPST");

        principals.forget(FUNCTION);

        assertNotEquals(first, principals.environment(function(COMPARTMENT), TENANCY, REGION)
                .get("OCI_RESOURCE_PRINCIPAL_RPST"));
    }

    private static final class MutableClock extends Clock {

        private Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void set(Instant now) {
            this.now = now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
