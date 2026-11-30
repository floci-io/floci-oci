package io.floci.oci.services.redis;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;

@QuarkusTest
@TestProfile(RedisDisabledRestIntegrationTest.DisabledRedisProfile.class)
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
                .body("code", equalTo("ServiceUnavailable"));
    }

    public static class DisabledRedisProfile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci-oci.services.redis.enabled", "false");
        }
    }
}
