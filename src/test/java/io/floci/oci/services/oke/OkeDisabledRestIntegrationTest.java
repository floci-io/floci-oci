package io.floci.oci.services.oke;

import io.floci.oci.testing.AllServicesDisabledProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

@QuarkusTest
@TestProfile(AllServicesDisabledProfile.class)
class OkeDisabledRestIntegrationTest {

    @Test
    void disabledOkeRejectsAClusterAction() {
        given()
            .contentType("application/json")
            .body("{}")
            .when().post("/20180222/clusters/ocid1.cluster.oc1.iad.x/actions/updateEndpointConfig")
            .then()
                .statusCode(503)
                .body("code", equalTo("ServiceUnavailable"))
                .body("message", equalTo("Service oke is not enabled."));
    }

    @Test
    void disabledOkeReturns503() {
        given()
            .queryParam("compartmentId", "ocid1.compartment.oc1..x")
            .when().get("/20180222/clusters")
            .then()
                .statusCode(503)
                .body("code", equalTo("ServiceUnavailable"))
                .body("message", equalTo("Service oke is not enabled."));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/_floci", "/_floci-oci"})
    void disabledOkeAlsoClosesTheTokenWebhook(String prefix) {
        given()
            .contentType("application/json")
            .body(Map.of("apiVersion", "authentication.k8s.io/v1", "kind", "TokenReview",
                    "spec", Map.of("token", "x")))
            .when().post(prefix + "/oke/token-webhook/{tenancy}/{cluster}",
                    "ocid1.tenancy.oc1..x", "ocid1.cluster.oc1.iad.x")
            .then()
                .statusCode(503)
                .body("code", equalTo("ServiceUnavailable"))
                .body("message", equalTo("Service oke is not enabled."));
    }
}
