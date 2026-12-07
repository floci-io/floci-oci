package io.floci.oci.services.loadbalancer;

import io.floci.oci.testing.AllServicesDisabledProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;

@QuarkusTest
@TestProfile(AllServicesDisabledProfile.class)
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
                .body("code", equalTo("ServiceUnavailable"))
                .body("message", equalTo("Service loadbalancer is not enabled."));
        given()
            .when().get("/20170115/loadBalancerShapes")
            .then()
                .statusCode(503)
                .body("code", equalTo("ServiceUnavailable"))
                .body("message", equalTo("Service loadbalancer is not enabled."));
    }
}
