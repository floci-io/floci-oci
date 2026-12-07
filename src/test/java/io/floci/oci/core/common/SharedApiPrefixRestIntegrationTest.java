package io.floci.oci.core.common;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

/**
 * Compute and Networking share {@code /20160918}, and so do Autonomous Database and Identity. With only one
 * service of each pair disabled, its neighbor must keep answering. {@code AllServicesDisabledProfile} turns off
 * both sides, so this mixed profile carries the positive half of those checks.
 */
@QuarkusTest
@TestProfile(SharedApiPrefixRestIntegrationTest.ComputeAndDatabaseDisabledProfile.class)
class SharedApiPrefixRestIntegrationTest {

    private static final String TENANCY =
            "ocid1.tenancy.oc1..flocitesttenancy00000000000000000000000000000000000000000";

    @Test
    void networkingStillAnswersWhileComputeIsDisabled() {
        given().queryParam("compartmentId", TENANCY).when().get("/20160918/instances")
            .then().statusCode(503).body("message", equalTo("Service compute is not enabled."));
        given().queryParam("compartmentId", TENANCY).when().get("/20160918/vcns")
            .then().statusCode(200);
    }

    @Test
    void identityStillAnswersWhileAutonomousDatabaseIsDisabled() {
        given().queryParam("compartmentId", TENANCY).when().get("/20160918/autonomousDatabases")
            .then().statusCode(503).body("message", equalTo("Service database is not enabled."));
        given().queryParam("compartmentId", TENANCY).when().get("/20160918/compartments")
            .then().statusCode(200);
    }

    public static class ComputeAndDatabaseDisabledProfile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of(
                    "floci-oci.services.compute.enabled", "false",
                    "floci-oci.services.database.enabled", "false");
        }
    }
}
