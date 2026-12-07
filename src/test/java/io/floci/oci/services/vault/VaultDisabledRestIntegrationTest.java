package io.floci.oci.services.vault;

import io.floci.oci.testing.AllServicesDisabledProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

@QuarkusTest
@TestProfile(AllServicesDisabledProfile.class)
class VaultDisabledRestIntegrationTest {

    @Test
    void disabledVaultReturns503OnBothPlanes() {
        given()
            .queryParam("compartmentId", "ocid1.compartment.oc1..x")
            .when().get("/20180608/secrets")
            .then()
                .statusCode(503)
                .body("code", equalTo("ServiceUnavailable"))
                .body("message", equalTo("Service vault is not enabled."));

        given()
            .when().get("/20190301/secretbundles/ocid1.vaultsecret.oc1.iad.x")
            .then()
                .statusCode(503)
                .body("code", equalTo("ServiceUnavailable"))
                .body("message", equalTo("Service vault is not enabled."));
    }
}
