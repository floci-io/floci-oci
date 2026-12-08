package io.floci.oci.services.artifacts;

import io.floci.oci.testing.AllServicesDisabledProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

@QuarkusTest
@TestProfile(AllServicesDisabledProfile.class)
class ArtifactsDisabledRestIntegrationTest {

    @Test
    void disabledArtifactsReturns503WithOciError() {
        given()
            .when().get("/20160918/container/repositories")
            .then()
                .statusCode(503)
                .body("code", equalTo("ServiceUnavailable"))
                .body("message", equalTo("Service artifacts is not enabled."));
    }
}
