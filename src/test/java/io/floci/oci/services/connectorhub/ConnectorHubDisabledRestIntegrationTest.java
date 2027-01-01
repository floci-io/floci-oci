package io.floci.oci.services.connectorhub;

import io.floci.oci.testing.AllServicesDisabledProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

@QuarkusTest
@TestProfile(AllServicesDisabledProfile.class)
class ConnectorHubDisabledRestIntegrationTest {

    @Test
    void disabledConnectorHubReturns503WithOciError() {
        given()
            .when().get("/20200909/serviceConnectors")
            .then()
                .statusCode(503)
                .body("code", equalTo("ServiceUnavailable"))
                .body("message", equalTo("Service connectorhub is not enabled."));
    }
}
