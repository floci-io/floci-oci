package io.floci.oci.services.compute;

import io.floci.core.storage.StorageException;
import io.floci.oci.testing.TestCompartments;
import io.floci.oci.testing.TestRegions;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.mockito.InjectSpy;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;

@QuarkusTest
class VolumeBackupPolicyRestIntegrationTest {

    private static final String TENANCY = "ocid1.tenancy.oc1..flocitesttenancy00000000000000000000000000000000000000000";
    private static final String AD = "Floc:US-ASHBURN-AD-1";

    private static String compartment;

    @InjectSpy
    VolumeBackupPolicyService backupPolicies;

    @BeforeEach
    void createCompartment() {
        if (compartment == null) {
            compartment = TestCompartments.create("itbackuppolicies");
        }
    }

    private static String policy(String name) {
        return given().when().get("/20160918/volumeBackupPolicies")
            .then().statusCode(200).extract().path("find { it.displayName == '" + name + "' }.id");
    }

    private static ValidatableResponse createVolume(String backupPolicyId) {
        Map<String, Object> details = new HashMap<>(Map.of("compartmentId", compartment, "availabilityDomain", AD,
                "sizeInGBs", 50));
        if (backupPolicyId != null) {
            details.put("backupPolicyId", backupPolicyId);
        }
        return given().contentType("application/json").body(details).when().post("/20160918/volumes").then();
    }

    private static ValidatableResponse assignmentsOf(String volumeId) {
        return given().queryParam("assetId", volumeId)
            .when().get("/20160918/volumeBackupPolicyAssignments")
            .then().statusCode(200);
    }

    @Test
    void oraclesPoliciesAreListedAndReadByOcid() {
        given().when().get("/20160918/volumeBackupPolicies")
            .then()
                .statusCode(200)
                .header("opc-request-id", notNullValue())
                .body("displayName", contains("silver", "bronze", "gold"));
        given().queryParam("limit", 1).when().get("/20160918/volumeBackupPolicies")
            .then().statusCode(200).header("opc-next-page", notNullValue()).body("size()", equalTo(1));
        given().queryParam("compartmentId", compartment).when().get("/20160918/volumeBackupPolicies")
            .then().statusCode(200).body("size()", equalTo(0));

        given().when().get("/20160918/volumeBackupPolicies/" + policy("bronze"))
            .then()
                .statusCode(200)
                .header("etag", notNullValue())
                .body("displayName", equalTo("bronze"))
                .body("timeCreated", equalTo("2017-10-01T00:00:00.000Z"))
                .body("schedules.period", contains("ONE_MONTH", "ONE_YEAR"))
                .body("schedules.retentionSeconds", contains(31557600, 157680000))
                .body("schedules.backupType", everyItem(equalTo("INCREMENTAL")))
                .body("schedules.timeZone", everyItem(equalTo("REGIONAL_DATA_CENTER_TIME")));
        given().when().get("/20160918/volumeBackupPolicies/nope")
            .then().statusCode(400).body("code", equalTo("InvalidParameter"));
    }

    @Test
    void assignReadBackAndDeleteAsTerraformDoes() {
        String volumeId = createVolume(null).statusCode(200).extract().path("id");
        assignmentsOf(volumeId).body("size()", equalTo(0));

        Response assigned = given().contentType("application/json")
                .body(Map.of("assetId", volumeId, "policyId", policy("gold")))
            .when().post("/20160918/volumeBackupPolicyAssignments")
            .then()
                .statusCode(200)
                .header("etag", notNullValue())
                .body("id", startsWith("ocid1.volumebackuppolicyassign.oc1.iad."))
                .body("assetId", equalTo(volumeId))
                .body("policyId", equalTo(policy("gold")))
                .body("timeCreated", notNullValue())
                .extract().response();
        String id = assigned.path("id");

        given().when().get("/20160918/volumeBackupPolicyAssignments/" + id)
            .then().statusCode(200).header("etag", equalTo(assigned.header("etag"))).body("id", equalTo(id));
        assignmentsOf(volumeId).body("id", contains(id));

        // OCI answered 204 to a delete whose if-match names another etag.
        given().header("if-match", "another").when().delete("/20160918/volumeBackupPolicyAssignments/" + id)
            .then().statusCode(204);
        given().when().get("/20160918/volumeBackupPolicyAssignments/" + id)
            .then().statusCode(404).body("code", equalTo("NotAuthorizedOrNotFound"));
        assignmentsOf(volumeId).body("size()", equalTo(0));
    }

    /** The replica lives in another region than the request addresses, so undoing the create must reach it there. */
    @Test
    void aCreateWhosePolicyCannotBeAssignedKeepsNeitherVolumeNorReplica() {
        TestRegions.subscribe(TENANCY, "PHX");
        String own = TestCompartments.create("itbackuppolicyundo");
        doThrow(new StorageException("Simulated failed save")).when(backupPolicies).assign(anyMap());

        given().contentType("application/json")
                .body(Map.of("compartmentId", own, "availabilityDomain", AD, "backupPolicyId", policy("gold"),
                        "blockVolumeReplicas", List.of(Map.of("availabilityDomain", "Floc:PHX-AD-1"))))
            .when().post("/20160918/volumes")
            .then().statusCode(500);

        verify(backupPolicies).assign(anyMap());
        given().queryParam("compartmentId", own).when().get("/20160918/volumes")
            .then().statusCode(200).body("size()", equalTo(0));
        given().header("Host", "iaas.us-phoenix-1.oraclecloud.com").queryParam("compartmentId", own).when().get("/20160918/blockVolumeReplicas")
            .then().statusCode(200).body("size()", equalTo(0));
    }

    @Test
    void aVolumeCreatedWithAPolicyHasItAssignedUntilItIsDeleted() {
        String volumeId = createVolume(policy("silver")).statusCode(200).extract().path("id");
        String id = assignmentsOf(volumeId).body("policyId", contains(policy("silver"))).extract().path("[0].id");

        given().when().delete("/20160918/volumes/" + volumeId).then().statusCode(204);

        given().when().get("/20160918/volumeBackupPolicyAssignments/" + id).then().statusCode(404);
        assignmentsOf(volumeId).body("size()", equalTo(0));
    }

    @Test
    void aVolumeThatNamesAnUnknownPolicyIsNotCreated() {
        String ownCompartment = TestCompartments.create("itunknownpolicy");
        given().contentType("application/json")
                .body(Map.of("compartmentId", ownCompartment, "availabilityDomain", AD, "sizeInGBs", 50,
                        "backupPolicyId", "ocid1.volumebackuppolicy.oc1..unknown"))
            .when().post("/20160918/volumes")
            .then().statusCode(404).body("code", equalTo("NotAuthorizedOrNotFound"));
        given().queryParam("compartmentId", ownCompartment).when().get("/20160918/volumes")
            .then().statusCode(200).body("size()", equalTo(0));
    }

    @Test
    void aMissingAssetIsNotFound() {
        given().when().get("/20160918/volumeBackupPolicyAssignments")
            .then().statusCode(404).body("code", equalTo("NotAuthorizedOrNotFound"));
    }
}
