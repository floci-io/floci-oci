package io.floci.oci.services.database;

import io.floci.oci.testing.AllServicesDisabledProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;

@QuarkusTest
@TestProfile(AllServicesDisabledProfile.class)
class AutonomousDatabaseDisabledRestIntegrationTest {

    private static final String TENANCY = "ocid1.tenancy.oc1..flocilocaltenancy0000000000000000000000000000000000000000";

    @Test
    void disabledDatabaseReturns503() {
        given()
            .queryParam("compartmentId", TENANCY)
            .when().get("/20160918/autonomousDatabases")
            .then()
                .statusCode(503)
                .header("opc-request-id", notNullValue())
                .body("code", equalTo("ServiceUnavailable"))
                .body("message", equalTo("Service database is not enabled."));
    }

    @Test
    void compartmentsOnTheSameApiRootAreRejectedAsIdentity() {
        given()
            .queryParam("compartmentId", TENANCY)
            .when().get("/20160918/compartments")
            .then()
                .statusCode(503)
                .body("code", equalTo("ServiceUnavailable"))
                .body("message", equalTo("Service identity is not enabled."));
    }
}
