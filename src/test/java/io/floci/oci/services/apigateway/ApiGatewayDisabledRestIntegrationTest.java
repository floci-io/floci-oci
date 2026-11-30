package io.floci.oci.services.apigateway;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

@QuarkusTest
@TestProfile(ApiGatewayDisabledRestIntegrationTest.DisabledApiGatewayProfile.class)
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
            .then().statusCode(503).body("code", equalTo("ServiceUnavailable"));
        given().header("Host", "aaaaaaaaaaaaaaaaaaaaaaaaaa.apigateway.us-ashburn-1.oci.localhost.floci.io")
            .when().get("/v1/hello")
            .then().statusCode(503).body("code", equalTo("ServiceUnavailable"));
    }

    public static class DisabledApiGatewayProfile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci-oci.services.apigateway.enabled", "false");
        }
    }
}
