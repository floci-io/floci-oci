package io.floci.oci.services.organizations;

import io.floci.oci.testing.AllServicesDisabledProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

@QuarkusTest
@TestProfile(AllServicesDisabledProfile.class)
class OrganizationsDisabledRestIntegrationTest {

    @Test
    void disabledOrganizationsReturns503WithOciError() {
        given()
            .when().get("/20230401/organizations")
            .then()
                .statusCode(503)
                .body("code", equalTo("ServiceUnavailable"))
                .body("message", equalTo("Service organizations is not enabled."));
    }

    @Test
    void disabledOrganizationsAlsoDisablesInvitations() {
        given().queryParam("compartmentId", "ocid1.tenancy.oc1..any")
            .when().get("/20230401/senderInvitations")
            .then()
                .statusCode(503)
                .body("code", equalTo("ServiceUnavailable"))
                .body("message", equalTo("Service organizations is not enabled."));
    }

    @Test
    void disabledOrganizationsAlsoDisablesOrders() {
        given()
            .when().get("/20230401/orders/x.e30.y")
            .then()
                .statusCode(503)
                .body("code", equalTo("ServiceUnavailable"))
                .body("message", equalTo("Service organizations is not enabled."));
    }

    @Test
    void disabledOrganizationsAlsoDisablesSubscriptions() {
        given()
            .when().get("/20230401/subscriptions")
            .then()
                .statusCode(503)
                .body("code", equalTo("ServiceUnavailable"))
                .body("message", equalTo("Service organizations is not enabled."));
    }

    @Test
    void disabledOrganizationsAlsoDisablesDomains() {
        given().queryParam("compartmentId", "ocid1.tenancy.oc1..any")
            .when().get("/20230401/domains")
            .then()
                .statusCode(503)
                .body("code", equalTo("ServiceUnavailable"))
                .body("message", equalTo("Service organizations is not enabled."));
    }
}
