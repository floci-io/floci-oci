package io.floci.oci.services.monitoring;

import io.floci.oci.testing.AllServicesDisabledProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

@QuarkusTest
@TestProfile(AllServicesDisabledProfile.class)
class MonitoringDisabledRestIntegrationTest {

    @Test
    void disabledMonitoringReturns503WithOciError() {
        given()
            .when().get("/20180401/alarms")
            .then()
                .statusCode(503)
                .body("code", equalTo("ServiceUnavailable"))
                .body("message", equalTo("Service monitoring is not enabled."));
        given().contentType("application/json").body("{}")
            .when().post("/20180401/metrics")
            .then().statusCode(503).body("message", equalTo("Service monitoring is not enabled."));
    }
}
