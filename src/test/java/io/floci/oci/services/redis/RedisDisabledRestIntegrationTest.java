package io.floci.oci.services.redis;

import io.floci.oci.testing.AllServicesDisabledProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;

@QuarkusTest
@TestProfile(AllServicesDisabledProfile.class)
class RedisDisabledRestIntegrationTest {

    @Test
    void disabledRedisReturns503() {
        given()
            .when().get("/20220315/redisClusters")
            .then()
                .statusCode(503)
                .header("opc-request-id", notNullValue())
                .body("code", equalTo("ServiceUnavailable"))
                .body("message", equalTo("Service redis is not enabled."));
    }

    @Test
    void disabledRedisAlsoDisablesItsWorkRequests() {
        given()
            .when().get("/20220315/workRequests/ocid1.coreservicesworkrequest.oc1..x")
            .then()
                .statusCode(503)
                .body("code", equalTo("ServiceUnavailable"))
                .body("message", equalTo("Service redis is not enabled."));
    }
}
