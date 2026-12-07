package io.floci.oci.services.containerinstances;

import io.floci.oci.testing.AllServicesDisabledProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;

@QuarkusTest
@TestProfile(AllServicesDisabledProfile.class)
class ContainerInstancesDisabledRestIntegrationTest {

    @Test
    void disabledContainerInstancesReturns503() {
        given()
            .queryParam("compartmentId", "ocid1.tenancy.oc1..x")
            .when().get("/20210415/containerInstances")
            .then()
                .statusCode(503)
                .header("opc-request-id", notNullValue())
                .body("code", equalTo("ServiceUnavailable"))
                .body("message", equalTo("Service containerinstances is not enabled."));
    }

    @Test
    void disabledContainerInstancesAlsoDisablesContainersAndWorkRequests() {
        given().when().get("/20210415/containers/ocid1.computecontainer.oc1.iad.x")
            .then().statusCode(503).body("code", equalTo("ServiceUnavailable"))
                .body("message", equalTo("Service containerinstances is not enabled."));
        given().when().get("/20210415/workRequests/ocid1.coreservicesworkrequest.oc1..x")
            .then().statusCode(503).body("code", equalTo("ServiceUnavailable"))
                .body("message", equalTo("Service containerinstances is not enabled."));
    }
}
