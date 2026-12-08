package io.floci.oci.services.psql;

import io.floci.oci.testing.AllServicesDisabledProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;

@QuarkusTest
@TestProfile(AllServicesDisabledProfile.class)
class PsqlDisabledRestIntegrationTest {

    @Test
    void disabledPsqlReturns503() {
        given()
            .when().get("/20220915/shapes")
            .then()
                .statusCode(503)
                .header("opc-request-id", notNullValue())
                .body("code", equalTo("ServiceUnavailable"))
                .body("message", equalTo("Service psql is not enabled."));
    }

    @Test
    void disabledPsqlAlsoDisablesInsightCapabilities() {
        given()
            .when().get("/20220915/insightCapabilities")
            .then()
                .statusCode(503)
                .body("code", equalTo("ServiceUnavailable"))
                .body("message", equalTo("Service psql is not enabled."));
    }

    @Test
    void disabledPsqlRejectsAPatch() {
        given()
            .contentType("application/json")
            .body("{}")
            .when().patch("/20220915/dbSystems/ocid1.postgresqldbsystem.oc1.iad.x")
            .then()
                .statusCode(503)
                .body("code", equalTo("ServiceUnavailable"))
                .body("message", equalTo("Service psql is not enabled."));
    }

    @Test
    void disabledPsqlAlsoDisablesBackups() {
        given()
            .when().get("/20220915/backups")
            .then()
                .statusCode(503)
                .body("code", equalTo("ServiceUnavailable"))
                .body("message", equalTo("Service psql is not enabled."));
    }

    @Test
    void disabledPsqlAlsoDisablesConfigurations() {
        given()
            .when().get("/20220915/configurations")
            .then()
                .statusCode(503)
                .body("code", equalTo("ServiceUnavailable"))
                .body("message", equalTo("Service psql is not enabled."));
    }
}
