package io.floci.oci.services.loadbalancer;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;

@QuarkusTest
@TestProfile(LoadBalancerDisabledRestIntegrationTest.DisabledLoadBalancerProfile.class)
class LoadBalancerDisabledRestIntegrationTest {

    @Test
    void disabledLoadBalancerReturns503() {
        given()
            .when().get("/20170115/loadBalancers")
            .then()
                .statusCode(503)
                .header("opc-request-id", notNullValue())
                .body("code", equalTo("ServiceUnavailable"))
                .body("message", equalTo("Service loadbalancer is not enabled."));
    }

    @Test
    void disabledLoadBalancerAlsoDisablesWorkRequestsAndCatalogs() {
        given()
            .when().get("/20170115/loadBalancerWorkRequests/ocid1.coreservicesworkrequest.oc1..x")
            .then()
                .statusCode(503)
                .body("code", equalTo("ServiceUnavailable"));
        given()
            .when().get("/20170115/loadBalancerShapes")
            .then()
                .statusCode(503)
                .body("code", equalTo("ServiceUnavailable"));
    }

    public static class DisabledLoadBalancerProfile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci-oci.services.loadbalancer.enabled", "false");
        }
    }
}
