package io.floci.oci.services.mysql;

import io.floci.oci.testing.AllServicesDisabledProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;

@QuarkusTest
@TestProfile(AllServicesDisabledProfile.class)
class MysqlDisabledRestIntegrationTest {

    @Test
    void disabledMysqlReturns503() {
        given()
            .when().get("/20190415/dbSystems")
            .then()
                .statusCode(503)
                .header("opc-request-id", notNullValue())
                .body("code", equalTo("ServiceUnavailable"))
                .body("message", equalTo("Service mysql is not enabled."));
    }

    @Test
    void disabledMysqlAlsoDisablesTheCatalog() {
        given()
            .when().get("/20190415/shapes")
            .then()
                .statusCode(503)
                .body("code", equalTo("ServiceUnavailable"))
                .body("message", equalTo("Service mysql is not enabled."));
    }
}
