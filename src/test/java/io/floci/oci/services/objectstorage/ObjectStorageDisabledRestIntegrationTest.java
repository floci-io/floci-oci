package io.floci.oci.services.objectstorage;

import io.floci.oci.testing.AllServicesDisabledProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

@QuarkusTest
@TestProfile(AllServicesDisabledProfile.class)
class ObjectStorageDisabledRestIntegrationTest {

    @Test
    void disabledObjectStorageReturns503WithOciError() {
        given()
            .when().get("/n")
            .then()
                .statusCode(503)
                .body("code", equalTo("ServiceUnavailable"))
                .body("message", equalTo("Service objectstorage is not enabled."));
    }

    @Test
    void theS3CompatibilityRootIsDisabledToo() {
        given()
            .when().get("/_s3compat/floci-test")
            .then()
                .statusCode(503)
                .body("code", equalTo("ServiceUnavailable"))
                .body("message", equalTo("Service objectstorage is not enabled."));
    }

    @Test
    void anS3HostNeverReachesANativeRoute() {
        given().header("Host", "floci-test.compat.objectstorage.us-ashburn-1.localhost.floci.io")
                .queryParam("X-Amz-Credential", "anything/20261118/us-ashburn-1/s3/aws4_request")
            .when().get("/20160918/users")
            .then()
                .statusCode(503)
                .body("code", equalTo("ServiceUnavailable"))
                .body("message", equalTo("Service objectstorage is not enabled."));
    }
}
