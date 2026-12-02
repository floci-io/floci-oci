package io.floci.oci.services.compute;

import io.floci.oci.core.auth.OciSignatureParser;
import io.floci.oci.core.common.JacksonConfig;
import io.floci.oci.core.auth.SecurityTokenAuthority;
import io.floci.oci.core.common.OciException;
import io.floci.oci.services.compute.model.StoredInstance;
import io.floci.oci.testing.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.Base64;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class ComputeInstancePrincipalsTest {

    private static final String TENANCY = "ocid1.tenancy.oc1..unittesttenancy";
    private static final String COMPARTMENT = "ocid1.compartment.oc1..unittestcompartment";
    /** A real-length OCID (83 characters), longer than RFC 5280's 64-character CN limit. */
    private static final String INSTANCE =
            "ocid1.instance.oc1.iad.anuwcljtq3jxv7ycsmnd5xb6pz3q7g7ndfglc4pzyk7rqxvrbjmhvw2obxyq";

    private MutableClock clock;
    private SecurityTokenAuthority tokens;
    private ComputeInstancePrincipals principals;
    private StoredInstance instance;

    @BeforeEach
    void setUp() {
        clock = new MutableClock();
        tokens = new SecurityTokenAuthority();
        principals = new ComputeInstancePrincipals(clock, tokens);
        instance = new StoredInstance();
        instance.setId(INSTANCE);
        instance.setTenancyId(TENANCY);
        instance.setCompartmentId(COMPARTMENT);
    }

    private static X509Certificate certificate(String pem) throws Exception {
        return (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(pem.getBytes(StandardCharsets.US_ASCII)));
    }

    private static String base64(String pem) {
        return pem.replace("-----BEGIN CERTIFICATE-----", "").replace("-----END CERTIFICATE-----", "")
                .replaceAll("\\s", "");
    }

    @Test
    void theLeafNamesTheTenancyInstanceAndCompartmentAndChainsToTheIntermediate() throws Exception {
        ComputeInstancePrincipals.Leaf leaf = principals.leaf(instance);
        X509Certificate cert = certificate(leaf.certificatePem());
        X509Certificate intermediate = certificate(principals.intermediatePem());

        String subject = cert.getSubjectX500Principal().getName();
        assertTrue(subject.contains("OU=opc-tenant:" + TENANCY), subject);
        assertTrue(subject.contains("OU=opc-instance:" + INSTANCE), subject);
        assertTrue(subject.contains("OU=opc-compartment:" + COMPARTMENT), subject);
        assertTrue(subject.contains("CN=anuwcljtq3jxv7ycsmnd5xb6pz3q7g7ndfglc4pzyk7rqxvrbjmhvw2obxyq"), subject);
        cert.verify(intermediate.getPublicKey());
        assertTrue(leaf.privateKeyPem().startsWith("-----BEGIN RSA PRIVATE KEY-----"));
        assertSame(leaf, principals.leaf(instance), "the leaf is reused while it is valid");
    }

    @Test
    void theLeafIsReissuedNearItsExpiryAndAfterACompartmentMove() {
        ComputeInstancePrincipals.Leaf first = principals.leaf(instance);
        clock.advance(ComputeInstancePrincipals.LEAF_VALIDITY.minus(Duration.ofMinutes(30)));
        ComputeInstancePrincipals.Leaf renewed = principals.leaf(instance);
        assertNotEquals(first.certificatePem(), renewed.certificatePem());
        assertEquals(first.privateKeyPem(), renewed.privateKeyPem(),
                "a renewal keeps the key, so cert.pem and key.pem read across it still match");

        instance.setCompartmentId("ocid1.compartment.oc1..moved");
        assertEquals("ocid1.compartment.oc1..moved", principals.leaf(instance).compartmentId());
    }

    @Test
    void verifyReturnsTheCallerOfACertificateFlociIssued() {
        String pem = principals.leaf(instance).certificatePem();

        ComputeInstancePrincipals.Caller caller = principals.verify(base64(pem));

        assertEquals(TENANCY, caller.tenancyId());
        assertEquals(INSTANCE, caller.instanceId());
        assertEquals(COMPARTMENT, caller.compartmentId());
        assertEquals(INSTANCE, principals.verify(pem).instanceId(), "PEM is accepted too");
    }

    @Test
    void verifyRefusesAForeignOrExpiredCertificate() {
        String foreign = new ComputeInstancePrincipals(clock, tokens).leaf(instance).certificatePem();
        OciException e = assertThrows(OciException.class, () -> principals.verify(base64(foreign)));
        assertEquals(401, e.getHttpStatus());
        assertEquals("NotAuthenticated", e.getCode());

        String pem = principals.leaf(instance).certificatePem();
        clock.advance(ComputeInstancePrincipals.LEAF_VALIDITY.plusMinutes(1));
        assertEquals(401, assertThrows(OciException.class, () -> principals.verify(base64(pem))).getHttpStatus());
        assertEquals(400, assertThrows(OciException.class, () -> principals.verify("not base64!")).getHttpStatus());
    }

    @Test
    void theTokenNamesTheCallerAndCarriesTheSessionKey() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair session = generator.generateKeyPair();
        ComputeInstancePrincipals.Caller caller = principals.verify(principals.leaf(instance).certificatePem());

        String token = principals.token(caller, Base64.getEncoder().encodeToString(session.getPublic().getEncoded()));

        String[] parts = token.split("\\.");
        assertEquals(3, parts.length);
        JsonNode claims = JacksonConfig.jsonMapper().readTree(Base64.getUrlDecoder().decode(parts[1]));
        assertEquals(TENANCY, claims.get("tenant").asString());
        assertEquals(INSTANCE, claims.get("sub").asString());
        assertEquals("instance", claims.get("ptype").asString());
        assertEquals(clock.instant().plus(ComputeInstancePrincipals.TOKEN_VALIDITY).getEpochSecond(),
                claims.get("exp").asLong());
        assertTrue(tokens.issued(token), "floci-oci's token key signs it, so strict mode can check it on use");
        assertFalse(new SecurityTokenAuthority().issued(token));
        String authorization = "Signature version=\"1\",keyId=\"ST$" + token + "\",algorithm=\"rsa-sha256\","
                + "headers=\"date\",signature=\"x\"";
        Optional<PublicKey> key = OciSignatureParser.securityTokenPublicKey(authorization);
        assertEquals(Optional.of(session.getPublic()), key, "strict verification checks against the session key");
        assertEquals(TENANCY, OciSignatureParser.parse(authorization).orElseThrow().tenancyId());
        assertEquals(INSTANCE, OciSignatureParser.parse(authorization).orElseThrow().userId());
    }

    @Test
    void fingerprintsAreColonSeparatedHex() {
        byte[] data = "abc".getBytes(StandardCharsets.US_ASCII);
        assertEquals("a9:99:3e:36:47:06:81:6a:ba:3e:25:71:78:50:c2:6c:9c:d0:d8:9d",
                ComputeInstancePrincipals.fingerprint(data, "SHA-1"));
        assertEquals(95, ComputeInstancePrincipals.fingerprint(data, "SHA-256").length());
    }
}
