package io.floci.oci.services.compute;

import io.floci.oci.testing.AllServicesDisabledProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;

@QuarkusTest
@TestProfile(AllServicesDisabledProfile.class)
class ComputeDisabledRestIntegrationTest {

    private static final String TENANCY =
            "ocid1.tenancy.oc1..flocitesttenancy00000000000000000000000000000000000000000";

    @Test
    void disabledComputeReturns503() {
        given()
            .queryParam("compartmentId", "ocid1.tenancy.oc1..x")
            .when().get("/20160918/instances")
            .then()
                .statusCode(503)
                .header("opc-request-id", notNullValue())
                .body("code", equalTo("ServiceUnavailable"))
                .body("message", equalTo("Service compute is not enabled."));
    }

    @Test
    void disabledComputeAlsoDisablesImagesBootVolumesAndTheMetadataService() {
        given().queryParam("compartmentId", "ocid1.tenancy.oc1..x").when().get("/20160918/images")
            .then().statusCode(503).body("code", equalTo("ServiceUnavailable"))
                .body("message", equalTo("Service compute is not enabled."));
        given().when().get("/20160918/bootVolumes/ocid1.bootvolume.oc1.iad.x")
            .then().statusCode(503).body("code", equalTo("ServiceUnavailable"))
                .body("message", equalTo("Service compute is not enabled."));
        given().when().get("/20160918/volumes/ocid1.volume.oc1.iad.x")
            .then().statusCode(503).body("code", equalTo("ServiceUnavailable"))
                .body("message", equalTo("Service compute is not enabled."));
        given().when().get("/20160918/volumeBackupPolicies")
            .then().statusCode(503).body("code", equalTo("ServiceUnavailable"))
                .body("message", equalTo("Service compute is not enabled."));
        given().queryParam("compartmentId", "ocid1.tenancy.oc1..x").when().get("/20160918/volumeAttachments")
            .then().statusCode(503).body("code", equalTo("ServiceUnavailable"))
                .body("message", equalTo("Service compute is not enabled."));
        given().header("Authorization", "Bearer Oracle").when().get("/opc/v2/instance/")
            .then().statusCode(503).body("message", equalTo("Service compute is not enabled."));
    }

    @Test
    void vcnsOnTheSameApiVersionAreRejectedAsNetworking() {
        given().queryParam("compartmentId", TENANCY).when().get("/20160918/vcns")
            .then()
                .statusCode(503)
                .body("code", equalTo("ServiceUnavailable"))
                .body("message", equalTo("Service networking is not enabled."));
    }
}
