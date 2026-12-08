package io.floci.oci.services.governancerules;

import io.floci.oci.testing.AllServicesDisabledProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

@QuarkusTest
@TestProfile(AllServicesDisabledProfile.class)
class GovernanceRulesDisabledRestIntegrationTest {

    @Test
    void disabledGovernanceRulesReturns503WithOciError() {
        given().queryParam("compartmentId", "ocid1.tenancy.oc1..any")
            .when().get("/20220504/governanceRules")
            .then()
                .statusCode(503)
                .body("code", equalTo("ServiceUnavailable"))
                .body("message", equalTo("Service governancerules is not enabled."));
    }
}
