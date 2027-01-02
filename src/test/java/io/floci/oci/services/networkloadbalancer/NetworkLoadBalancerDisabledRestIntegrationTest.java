package io.floci.oci.services.networkloadbalancer;

import io.floci.oci.testing.AllServicesDisabledProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;

@QuarkusTest
@TestProfile(AllServicesDisabledProfile.class)
class NetworkLoadBalancerDisabledRestIntegrationTest {

    @ParameterizedTest
    @ValueSource(strings = {"networkLoadBalancers", "networkLoadBalancersPolicies", "workRequests"})
    void aDisabledServiceReturns503(String path) {
        given()
            .when().get("/20200501/" + path)
            .then()
                .statusCode(503)
                .header("opc-request-id", notNullValue())
                .body("code", equalTo("ServiceUnavailable"))
                .body("message", equalTo("Service networkloadbalancer is not enabled."));
    }
}
