package io.floci.oci.services.compute;

import io.floci.oci.testing.TestCompartments;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;

@QuarkusTest
class VolumeBackupRestIntegrationTest {

    private static final String AD = "Floc:US-ASHBURN-AD-1";
    private static final String BACKUPS = "/20160918/volumeBackups";

    private static String compartment;
    private static String other;

    @BeforeEach
    void createCompartments() {
        if (compartment == null) {
            compartment = TestCompartments.create("itvolumebackups");
            other = TestCompartments.create("itvolumebackupsother");
        }
    }

    private static Map<String, Object> volumeDetails() {
        return new HashMap<>(Map.of("compartmentId", compartment, "availabilityDomain", AD));
    }

    private static Response post(String path, Map<String, Object> body) {
        return given().contentType("application/json").body(body).when().post(path);
    }

    private static String volume(int sizeInGBs) {
        Map<String, Object> details = volumeDetails();
        details.put("sizeInGBs", sizeInGBs);
        return post("/20160918/volumes", details).then().statusCode(200).extract().path("id");
    }

    private static String backUp(String volumeId, String name) {
        return post(BACKUPS, Map.of("volumeId", volumeId, "displayName", name)).then().statusCode(200)
                .extract().path("id");
    }

    @Test
    void aBackupIsReadUpdatedMovedAndDeleted() {
        String volumeId = volume(60);
        Response created = post(BACKUPS, Map.of("volumeId", volumeId, "displayName", "itbackup", "type", "FULL",
                "freeformTags", Map.of("env", "it")))
            .then()
                .statusCode(200)
                .header("etag", notNullValue())
                .header("opc-request-id", notNullValue())
                .header("opc-work-request-id", nullValue())
                .body("id", startsWith("ocid1.volumebackup.oc1.iad."))
                .body("compartmentId", equalTo(compartment))
                .body("volumeId", equalTo(volumeId))
                .body("lifecycleState", equalTo("AVAILABLE"))
                .body("type", equalTo("FULL"))
                .body("sourceType", equalTo("MANUAL"))
                .body("sizeInGBs", equalTo(60))
                .body("sizeInMBs", equalTo(61440))
                .body("freeformTags.env", equalTo("it"))
                .extract().response();
        String backup = BACKUPS + "/" + created.path("id");

        given().contentType("application/json").header("if-match", created.header("etag"))
                .body(Map.of("displayName", "itrenamed"))
            .when().put(backup)
            .then().statusCode(200).body("displayName", equalTo("itrenamed"));
        given().contentType("application/json").header("if-match", created.header("etag")).body(Map.of())
            .when().put(backup)
            .then().statusCode(412).body("code", equalTo("NoEtagMatch"));
        post(backup + "/actions/changeCompartment", Map.of("compartmentId", other))
            .then().statusCode(204).header("etag", notNullValue());
        post(backup + "/actions/copy", Map.of("destinationRegion", "us-phoenix-1"))
            .then().statusCode(501).body("code", equalTo("MethodNotImplemented"));
        given().when().get(backup).then().statusCode(200).body("compartmentId", equalTo(other));
        given().when().delete(backup).then().statusCode(204);
        given().when().get(backup).then().statusCode(200).body("lifecycleState", equalTo("TERMINATED"));
    }

    @Test
    void listNeedsACompartmentAndPages() {
        String volumeId = volume(50);
        String first = backUp(volumeId, "itlist-a");
        String second = backUp(volumeId, "itlist-b");

        given().when().get(BACKUPS).then().statusCode(400).body("code", equalTo("MissingParameter"));
        Response page = given().queryParam("compartmentId", compartment).queryParam("volumeId", volumeId)
                .queryParam("sortBy", "DISPLAYNAME").queryParam("limit", 1)
            .when().get(BACKUPS)
            .then().statusCode(200).body("id", contains(first)).header("opc-next-page", notNullValue())
            .extract().response();
        given().queryParam("compartmentId", compartment).queryParam("volumeId", volumeId)
                .queryParam("sortBy", "DISPLAYNAME").queryParam("limit", 1)
                .queryParam("page", page.header("opc-next-page"))
            .when().get(BACKUPS)
            .then().statusCode(200).body("id", contains(second)).header("opc-next-page", nullValue());
    }

    @Test
    void aVolumeIsMadeFromABackup() {
        String backupId = backUp(volume(70), "itrestore");
        Map<String, Object> details = volumeDetails();
        details.put("sourceDetails", Map.of("type", "volumeBackup", "id", backupId));

        String restored = post("/20160918/volumes", details)
            .then()
                .statusCode(200)
                .body("sizeInGBs", equalTo(70))
                .body("isHydrated", equalTo(false))
                .body("sourceDetails.type", equalTo("volumeBackup"))
                .body("sourceDetails.id", equalTo(backupId))
                .extract().path("id");
        given().when().get("/20160918/volumes/" + restored)
            .then().statusCode(200).body("isHydrated", equalTo(true)).body("lifecycleState", equalTo("AVAILABLE"));

        details.put("sizeInGBs", 50);
        post("/20160918/volumes", details).then().statusCode(400).body("code", equalTo("InvalidParameter"));
        details.put("sourceDetails", Map.of("type", "volumeBackup", "id", "ocid1.volumebackup.oc1.iad.gone"));
        post("/20160918/volumes", details)
            .then().statusCode(400).body("code", equalTo("RelatedResourceNotAuthorizedOrNotFound"));
    }
}
