package io.floci.oci.services.compute;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.startsWith;

/**
 * The metadata endpoint over HTTP. The test client's address is no instance's, so the lookups of a
 * known caller are covered by {@link ComputeMetadataTest} and the Docker lane.
 */
@QuarkusTest
class ComputeMetadataRestIntegrationTest {

    @Test
    void v2RequiresBearerOracle() {
        given().when().get("/opc/v2/instance/")
            .then().statusCode(401).body(startsWith("Authorization: Bearer Oracle is required"));
        given().header("Authorization", "Bearer Someone").when().get("/opc/v2/instance/id")
            .then().statusCode(401);
    }

    @Test
    void aCallerThatIsNoInstanceIsNotFound() {
        given().header("Authorization", "Bearer Oracle").when().get("/opc/v2/instance/")
            .then().statusCode(404).body(startsWith("No compute instance has the address"));
        given().when().get("/opc/v1/instance/region")
            .then().statusCode(404);
    }

    @Test
    void anUnknownCallerIsAnsweredInPlainText() {
        given().header("Authorization", "Bearer Oracle").when().get("/opc/v2/vnics/")
            .then().statusCode(404).contentType(startsWith("text/plain"));
    }
}
