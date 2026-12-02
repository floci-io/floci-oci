package io.floci.oci.services.compute;

import io.floci.oci.services.compute.model.StoredInstance;
import io.floci.oci.testing.OciRequestSigner;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.config.EncoderConfig;
import io.restassured.config.RestAssuredConfig;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.bouncycastle.openssl.PEMKeyPair;
import org.bouncycastle.openssl.PEMParser;
import org.bouncycastle.openssl.jcajce.JcaPEMKeyConverter;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;

import static org.hamcrest.Matchers.*;

/**
 * The federation endpoint with {@code signature-verification=strict}: the request must be signed with
 * the instance certificate's key under the keyId the SDKs build from it.
 */
@QuarkusTest
@TestProfile(ComputeFederationStrictIntegrationTest.StrictProfile.class)
class ComputeFederationStrictIntegrationTest {

    private static final String TENANCY = "ocid1.tenancy.oc1..strictfederation";
    private static final String INSTANCE = "ocid1.instance.oc1.iad.strictfederation";
    private static final RestAssuredConfig AS_SIGNED = RestAssuredConfig.config()
            .encoderConfig(EncoderConfig.encoderConfig().appendDefaultContentCharsetToContentTypeIfUndefined(false));

    @Inject
    ComputeInstancePrincipals principals;

    private ComputeInstancePrincipals.Leaf leaf() {
        StoredInstance instance = new StoredInstance();
        instance.setId(INSTANCE);
        instance.setTenancyId(TENANCY);
        instance.setCompartmentId(TENANCY);
        return principals.leaf(instance);
    }

    private static PrivateKey privateKey(String pem) throws IOException {
        try (PEMParser parser = new PEMParser(new StringReader(pem))) {
            return new JcaPEMKeyConverter().getKeyPair((PEMKeyPair) parser.readObject()).getPrivate();
        }
    }

    private String body(ComputeInstancePrincipals.Leaf leaf) {
        KeyPair session = OciRequestSigner.newKeyPair();
        String certificate = leaf.certificatePem().replace("-----BEGIN CERTIFICATE-----", "")
                .replace("-----END CERTIFICATE-----", "").replaceAll("\\s", "");
        return "{\"certificate\":\"" + certificate + "\",\"publicKey\":\""
                + Base64.getEncoder().encodeToString(session.getPublic().getEncoded()) + "\"}";
    }

    private static RequestSpecification signed(String keyId, PrivateKey key, String body) {
        return signed(keyId, key, body, body, true);
    }

    /** {@code sent} is posted; the signature covers {@code signedBody} only when {@code coverBody}. */
    private static RequestSpecification signed(String keyId, PrivateKey key, String signedBody, String sent,
                                               boolean coverBody) {
        byte[] bytes = sent.getBytes(StandardCharsets.UTF_8);
        Map<String, String> headers = OciRequestSigner.of(keyId, key).sign("POST", "/v1/x509", "localhost",
                Instant.now(), coverBody ? signedBody.getBytes(StandardCharsets.UTF_8) : null, "application/json");
        RequestSpecification request = RestAssured.given().config(AS_SIGNED).urlEncodingEnabled(false);
        for (Map.Entry<String, String> header : headers.entrySet()) {
            if (!"content-length".equals(header.getKey())) {
                request.header(header.getKey(), header.getValue());
            }
        }
        if (!coverBody) {
            request.contentType("application/json");
        }
        return request.body(bytes);
    }

    private static String sha256Fingerprint(ComputeInstancePrincipals.Leaf leaf) throws Exception {
        X509Certificate cert = (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(
                new ByteArrayInputStream(leaf.certificatePem().getBytes(StandardCharsets.US_ASCII)));
        return ComputeInstancePrincipals.fingerprint(cert.getEncoded(), "SHA-256");
    }

    @Test
    void aRequestSignedWithTheCertificateKeyPassesTheSignatureCheck() throws Exception {
        ComputeInstancePrincipals.Leaf leaf = leaf();
        String keyId = TENANCY + "/fed-x509-sha256/" + sha256Fingerprint(leaf);

        signed(keyId, privateKey(leaf.privateKeyPem()), body(leaf))
            .when().post("/v1/x509")
            .then()
                .statusCode(401)
                .body("message", containsString("is not running"));
    }

    @Test
    void aRequestSignedWithAnotherKeyIsRefused() throws Exception {
        ComputeInstancePrincipals.Leaf leaf = leaf();
        String keyId = TENANCY + "/fed-x509-sha256/" + sha256Fingerprint(leaf);

        signed(keyId, OciRequestSigner.newKeyPair().getPrivate(), body(leaf))
            .when().post("/v1/x509")
            .then()
                .statusCode(401)
                .body("code", equalTo("NotAuthenticated"))
                .body("message", containsString("signature does not verify"));
    }

    @Test
    void aKeyIdThatNamesAnotherCertificateOrNoSignatureIsRefused() throws Exception {
        ComputeInstancePrincipals.Leaf leaf = leaf();

        signed(TENANCY + "/fed-x509-sha256/00:11", privateKey(leaf.privateKeyPem()), body(leaf))
            .when().post("/v1/x509")
            .then().statusCode(401).body("message", containsString("keyId does not name"));
        RestAssured.given().contentType("application/json").body(body(leaf))
            .when().post("/v1/x509")
            .then().statusCode(401).body("message", containsString("not signed"));
    }

    @Test
    void aSignatureThatLeavesTheBodyOutIsRefused() throws Exception {
        ComputeInstancePrincipals.Leaf leaf = leaf();
        String keyId = TENANCY + "/fed-x509-sha256/" + sha256Fingerprint(leaf);
        String body = body(leaf);

        signed(keyId, privateKey(leaf.privateKeyPem()), body, body, false)
            .when().post("/v1/x509")
            .then().statusCode(401).body("message", containsString("must cover x-content-sha256"));
    }

    @Test
    void aBodySwappedAfterSigningIsRefused() throws Exception {
        ComputeInstancePrincipals.Leaf leaf = leaf();
        String keyId = TENANCY + "/fed-x509-sha256/" + sha256Fingerprint(leaf);

        String original = body(leaf);
        signed(keyId, privateKey(leaf.privateKeyPem()), original, original, true)
            .when().post("/v1/x509")
            .then().statusCode(401).body("message", containsString("is not running"));
        String withAnotherSessionKey = body(leaf);
        signed(keyId, privateKey(leaf.privateKeyPem()), original, withAnotherSessionKey, true)
            .when().post("/v1/x509")
            .then().statusCode(401).body("message", containsString("does not match its x-content-sha256"));
    }

    public static class StrictProfile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci-oci.auth.signature-verification", "strict");
        }
    }
}
