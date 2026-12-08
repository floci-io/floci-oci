package io.floci.oci.core.auth;

import io.floci.oci.services.identity.CustomerSecretKeyService;
import io.floci.oci.services.identity.LegacyCustomerSecretKeys;
import io.floci.oci.testing.S3RequestSigner;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.floci.oci.core.auth.S3CompatSignatureStrictIntegrationTest.HOST;
import static io.floci.oci.core.auth.S3CompatSignatureStrictIntegrationTest.s3;
import static io.floci.oci.core.auth.SignedRequests.TENANCY;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;

/**
 * SigV4 on the S3 Compatibility API under {@code signature-verification=known-keys}: a key with a stored
 * secret must verify, while an unknown key, a legacy key and an unsigned request still pass. Shares its
 * profile with {@link SignatureVerificationKnownKeysIntegrationTest}.
 */
@QuarkusTest
@TestProfile(SignatureVerificationKnownKeysIntegrationTest.KnownKeysProfile.class)
class S3CompatSignatureKnownKeysIntegrationTest {

    @Inject
    CustomerSecretKeyService customerSecretKeys;

    private String userId;
    private String accessKey;
    private String secret;

    @BeforeEach
    void createCustomerSecretKey() {
        userId = given().contentType("application/json")
                .body(Map.of("compartmentId", TENANCY, "name", "s3-known-" + System.nanoTime(), "description", "s3"))
            .when().post("/20160918/users")
            .then().statusCode(200).extract().path("id");
        Response created = given().contentType("application/json").body(Map.of("displayName", "s3"))
            .when().post("/20160918/users/{userId}/customerSecretKeys", userId)
            .then().statusCode(200).extract().response();
        accessKey = created.path("id");
        secret = created.path("key");
    }

    @Test
    void aKeyWithASecretMustVerify() {
        s3(S3RequestSigner.signedAs(accessKey, secret), "GET", "/", null).when().get("/")
            .then().statusCode(200);
        s3(S3RequestSigner.signedAs(accessKey, "wrong"), "GET", "/", null).when().get("/")
            .then().statusCode(403).body("Error.Code", equalTo("SignatureDoesNotMatch"));
    }

    @Test
    void aWrongSecretOnTheInternalRootIsSignatureDoesNotMatchToo() {
        Map<String, String> forged = S3RequestSigner.signedAs(accessKey, "wrong")
                .headersFor("GET", "localhost", "/_s3compat/floci-test", null);
        given().urlEncodingEnabled(false).headers(forged).when().get("/_s3compat/floci-test")
            .then().statusCode(403).body("Error.Code", equalTo("SignatureDoesNotMatch"));
    }

    @Test
    void aLegacyKeyPassesUnverified() {
        LegacyCustomerSecretKeys.forgetSecret(customerSecretKeys, userId, accessKey);

        s3(S3RequestSigner.signedAs(accessKey, "anything"), "GET", "/", null).when().get("/")
            .then().statusCode(200);
    }

    @Test
    void anUnknownKeyAndAnUnsignedRequestPass() {
        s3(S3RequestSigner.signedAs("0000000000000000000000000000000000000000", "x"), "GET", "/", null)
            .when().get("/")
            .then().statusCode(200);
        given().header("Host", HOST).when().get("/").then().statusCode(200);
    }
}
