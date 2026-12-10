package io.floci.oci.services.compute;

import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.auth.SecurityTokenAuthority;
import io.floci.oci.services.compute.model.StoredInstance;
import io.floci.oci.testing.OciRequestSigner;
import io.floci.oci.testing.TestCompartments;
import io.floci.oci.testing.TestNetworks;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.security.KeyPair;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;

/**
 * The instance principal exchange over HTTP, with signature verification off: the certificates come
 * from {@link ComputeInstancePrincipals} directly, since the metadata service only answers a running
 * container's address (covered by the Docker lane).
 */
@QuarkusTest
class ComputeInstancePrincipalsRestIntegrationTest {

    private static final String AD = "Floc:US-ASHBURN-AD-1";

    @Inject
    ComputeInstancePrincipals principals;

    @Inject
    EmulatorConfig config;

    private static String compartment;
    private static TestNetworks.Network network;
    private static String imageId;

    @BeforeEach
    void createNetwork() {
        if (compartment == null) {
            compartment = TestCompartments.create("itprincipals");
            network = TestNetworks.create(compartment);
            imageId = given().queryParam("compartmentId", compartment)
                    .queryParam("operatingSystem", "Oracle Linux")
                    .queryParam("operatingSystemVersion", "9")
                .when().get("/20160918/images")
                .then().statusCode(200).extract().path("[0].id");
        }
    }

    private String launch() {
        Map<String, Object> details = new HashMap<>();
        details.put("compartmentId", compartment);
        details.put("availabilityDomain", AD);
        details.put("shape", "VM.Standard.E4.Flex");
        details.put("sourceDetails", Map.of("sourceType", "image", "imageId", imageId));
        details.put("createVnicDetails", Map.of("subnetId", network.subnetId()));
        return given().contentType("application/json").body(details)
            .when().post("/20160918/instances")
            .then().statusCode(200).extract().path("id");
    }

    private String certificateOf(String instanceId) {
        StoredInstance instance = new StoredInstance();
        instance.setId(instanceId);
        instance.setTenancyId(config.defaultTenancyId());
        instance.setCompartmentId(compartment);
        return principals.leaf(instance).certificatePem()
                .replace("-----BEGIN CERTIFICATE-----", "").replace("-----END CERTIFICATE-----", "")
                .replaceAll("\\s", "");
    }

    private static Map<String, Object> federation(String certificate, KeyPair session) {
        return Map.of("certificate", certificate,
                "publicKey", Base64.getEncoder().encodeToString(session.getPublic().getEncoded()),
                "intermediateCertificates", List.of());
    }

    @Test
    void theCertificateIsExchangedForATokenThatCallsTheApi() {
        String instanceId = launch();
        KeyPair session = OciRequestSigner.newKeyPair();

        Response exchanged = given().contentType("application/json").body(federation(certificateOf(instanceId), session))
            .when().post("/v1/x509")
            .then()
                .statusCode(200)
                .header("opc-request-id", notNullValue())
                .body("token", notNullValue())
                .extract().response();
        String token = exchanged.path("token");

        given().header("Authorization", "Signature version=\"1\",keyId=\"ST$" + token
                        + "\",algorithm=\"rsa-sha256\",headers=\"date\",signature=\"unverified\"")
            .when().get("/20160918/instances/" + instanceId)
            .then().statusCode(200).body("id", equalTo(instanceId));
    }

    @Test
    void onlyTheInstancePrincipalPurposeGetsAToken() {
        String certificate = certificateOf(launch());
        Map<String, Object> withDefault = new HashMap<>(federation(certificate, OciRequestSigner.newKeyPair()));
        withDefault.put("purpose", "DEFAULT");
        given().contentType("application/json").body(withDefault)
            .when().post("/v1/x509")
            .then().statusCode(200).body("token", notNullValue());

        Map<String, Object> withNull = new HashMap<>(federation(certificate, OciRequestSigner.newKeyPair()));
        withNull.put("purpose", null);
        given().contentType("application/json").body(withNull)
            .when().post("/v1/x509")
            .then().statusCode(200).body("token", notNullValue());

        for (String purpose : List.of("SERVICE_PRINCIPAL", "DEFAULT\nforged log line")) {
            Map<String, Object> other = new HashMap<>(federation(certificate, OciRequestSigner.newKeyPair()));
            other.put("purpose", purpose);
            given().contentType("application/json").body(other)
                .when().post("/v1/x509")
                .then()
                    .statusCode(400)
                    .header("opc-request-id", notNullValue())
                    .body("code", equalTo("InvalidParameter"))
                    .body("message", equalTo("The federation purpose is not supported: floci-oci emulates only "
                            + "the instance principal purpose DEFAULT"))
                    .body("token", nullValue());
        }
    }

    @Test
    void aTerminatedInstanceGetsNoToken() {
        String instanceId = launch();
        String certificate = certificateOf(instanceId);
        given().when().delete("/20160918/instances/" + instanceId).then().statusCode(204);

        given().contentType("application/json").body(federation(certificate, OciRequestSigner.newKeyPair()))
            .when().post("/v1/x509")
            .then()
                .statusCode(401)
                .body("code", equalTo("NotAuthenticated"))
                .body("message", containsString("is not running"));
    }

    @Test
    void aCertificateFlociDidNotIssueIsRefused() {
        StoredInstance stranger = new StoredInstance();
        stranger.setId("ocid1.instance.oc1.iad.stranger");
        stranger.setTenancyId(config.defaultTenancyId());
        stranger.setCompartmentId(compartment);
        String foreign = new ComputeInstancePrincipals(new SecurityTokenAuthority()).leaf(stranger).certificatePem();

        given().contentType("application/json").body(federation(foreign, OciRequestSigner.newKeyPair()))
            .when().post("/v1/x509")
            .then().statusCode(401).body("code", equalTo("NotAuthenticated"));
        given().contentType("application/json").body(Map.of("publicKey", "x"))
            .when().post("/v1/x509")
            .then().statusCode(400).body("code", equalTo("MissingParameter"));
    }
}
