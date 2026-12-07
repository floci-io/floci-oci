package io.floci.oci.services.dns;

import io.floci.oci.testing.AllServicesDisabledProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

@QuarkusTest
@TestProfile(AllServicesDisabledProfile.class)
class DnsDisabledRestIntegrationTest {

    @Test
    void disabledDnsReturns503WithOciError() {
        given()
            .when().get("/20180115/zones")
            .then()
                .statusCode(503)
                .body("code", equalTo("ServiceUnavailable"))
                .body("message", equalTo("Service dns is not enabled."));
        given().when().get("/20180115/views").then().statusCode(503)
            .body("message", equalTo("Service dns is not enabled."));
        given().contentType("application/json").body("{}")
            .when().patch("/20180115/zones/example.com/records")
            .then().statusCode(503).body("message", equalTo("Service dns is not enabled."));
    }
}
