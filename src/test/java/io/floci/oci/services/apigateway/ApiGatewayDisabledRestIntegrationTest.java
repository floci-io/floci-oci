package io.floci.oci.services.apigateway;

import io.floci.oci.testing.AllServicesDisabledProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

@QuarkusTest
@TestProfile(AllServicesDisabledProfile.class)
class ApiGatewayDisabledRestIntegrationTest {

    @Test
    void disabledApiGatewayReturns503WithOciError() {
        given()
            .queryParam("compartmentId", "ocid1.tenancy.oc1..flocitesttenancy00000000000000000000000000000000000000000")
            .when().get("/20190501/gateways")
            .then()
                .statusCode(503)
                .body("code", equalTo("ServiceUnavailable"))
                .body("message", equalTo("Service apigateway is not enabled."));
    }

    @Test
    void disabledWorkRequestsAndDataPlaneReturn503() {
        given()
            .when().get("/20190501/workRequests/ocid1.coreservicesworkrequest.oc1..x")
            .then().statusCode(503).body("code", equalTo("ServiceUnavailable"))
                .body("message", equalTo("Service apigateway is not enabled."));
        given().header("Host", "aaaaaaaaaaaaaaaaaaaaaaaaaa.apigateway.us-ashburn-1.oci.localhost.floci.io")
            .when().get("/v1/hello")
            .then().statusCode(503).body("code", equalTo("ServiceUnavailable"))
                .body("message", equalTo("Service apigateway is not enabled."));
    }
}
