package io.floci.oci.services.compute;

import io.floci.oci.testing.TestCompartments;
import io.floci.oci.testing.TestNetworks;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;

@QuarkusTest
class ComputeVolumeRestIntegrationTest {

    private static final String AD = "Floc:US-ASHBURN-AD-1";

    private static String compartment;
    private static TestNetworks.Network network;
    private static String imageId;

    @BeforeEach
    void createNetwork() {
        if (compartment == null) {
            compartment = TestCompartments.create("itvolumes");
            network = TestNetworks.create(compartment);
            imageId = given().queryParam("compartmentId", compartment)
                    .queryParam("operatingSystem", "Oracle Linux")
                    .queryParam("operatingSystemVersion", "9")
                .when().get("/20160918/images")
                .then().statusCode(200).extract().path("[0].id");
        }
    }

    private static Map<String, Object> launchDetails(Map<String, Object> sourceDetails) {
        Map<String, Object> details = new HashMap<>();
        details.put("compartmentId", compartment);
        details.put("availabilityDomain", AD);
        details.put("shape", "VM.Standard.E4.Flex");
        details.put("sourceDetails", sourceDetails);
        details.put("createVnicDetails", Map.of("subnetId", network.subnetId()));
        return details;
    }

    private static Response launch() {
        return given().contentType("application/json")
                .body(launchDetails(Map.of("sourceType", "image", "imageId", imageId)))
            .when().post("/20160918/instances")
            .then().statusCode(200).extract().response();
    }

    private static String createVolume(String name) {
        return given().contentType("application/json")
                .body(Map.of("compartmentId", compartment, "availabilityDomain", AD, "displayName", name,
                        "sizeInGBs", 50))
            .when().post("/20160918/volumes")
            .then().statusCode(200).extract().path("id");
    }

    @Test
    void createVolumeReturnsTheVolumeWithItsEtag() {
        Response created = given().contentType("application/json")
                .body(Map.of("compartmentId", compartment, "availabilityDomain", AD, "displayName", "itcreate",
                        "sizeInGBs", 100, "vpusPerGB", 20, "freeformTags", Map.of("env", "it")))
            .when().post("/20160918/volumes")
            .then()
                .statusCode(200)
                .header("opc-request-id", notNullValue())
                .header("etag", notNullValue())
                .body("id", startsWith("ocid1.volume.oc1.iad."))
                .body("lifecycleState", equalTo("AVAILABLE"))
                .body("sizeInGBs", equalTo(100))
                .body("sizeInMBs", equalTo(102400))
                .body("vpusPerGB", equalTo(20))
                .body("isHydrated", equalTo(true))
                .body("isAutoTuneEnabled", equalTo(false))
                .body("freeformTags.env", equalTo("it"))
                .body("systemTags", equalTo(Map.of()))
                .extract().response();
        String id = created.path("id");

        given().when().get("/20160918/volumes/" + id)
            .then().statusCode(200).header("etag", equalTo(created.header("etag"))).body("displayName", equalTo("itcreate"));
        given().queryParam("compartmentId", compartment).queryParam("displayName", "itcreate")
            .when().get("/20160918/volumes")
            .then().statusCode(200).body("$", hasSize(1)).body("[0].id", equalTo(id));
        given().queryParam("assetId", id)
            .when().get("/20160918/volumeBackupPolicyAssignments")
            .then().statusCode(200).body("$", hasSize(0));
        given().contentType("application/json").header("if-match", created.header("etag"))
                .body(Map.of("sizeInGBs", 200))
            .when().put("/20160918/volumes/" + id)
            .then().statusCode(200).body("sizeInGBs", equalTo(200)).header("etag", not(created.header("etag")));
        given().contentType("application/json").header("if-match", created.header("etag")).body(Map.of())
            .when().put("/20160918/volumes/" + id)
            .then().statusCode(412).body("code", equalTo("NoEtagMatch"));
        given().when().delete("/20160918/volumes/" + id)
            .then().statusCode(204).header("opc-request-id", notNullValue());
        given().when().get("/20160918/volumes/" + id)
            .then().statusCode(200).body("lifecycleState", equalTo("TERMINATED"));
    }

    @Test
    void createVolumeRefusesATooSmallSize() {
        given().contentType("application/json")
                .body(Map.of("compartmentId", compartment, "availabilityDomain", AD, "sizeInGBs", 10))
            .when().post("/20160918/volumes")
            .then()
                .statusCode(400)
                .header("opc-request-id", notNullValue())
                .body("code", equalTo("InvalidParameter"))
                .body("message", containsString("between 50 and 32768"));
    }

    @Test
    void attachReadBackAndDetachAsTerraformDoes() {
        String instanceId = launch().path("id");
        String volumeId = createVolume("itattach");

        Response attached = given().contentType("application/json")
                .body(Map.of("type", "paravirtualized", "instanceId", instanceId, "volumeId", volumeId,
                        "displayName", "itattachment"))
            .when().post("/20160918/volumeAttachments")
            .then()
                .statusCode(200)
                .header("etag", notNullValue())
                .header("opc-work-request-id", notNullValue())
                .body("attachmentType", equalTo("paravirtualized"))
                .body("id", startsWith("ocid1.volumeattachment.oc1.iad."))
                .body("lifecycleState", equalTo("ATTACHED"))
                .body("device", equalTo("/dev/oracleoci/oraclevdb"))
                .body("compartmentId", equalTo(compartment))
                .body("availabilityDomain", equalTo(AD))
                .body("isReadOnly", equalTo(false))
                .body("isShareable", equalTo(false))
                .body("isPvEncryptionInTransitEnabled", equalTo(false))
                .extract().response();
        String attachmentId = attached.path("id");

        given().when().get("/20160918/volumeAttachments/" + attachmentId)
            .then().statusCode(200).body("displayName", equalTo("itattachment")).header("etag", notNullValue());
        given().queryParam("compartmentId", compartment).queryParam("instanceId", instanceId)
            .when().get("/20160918/volumeAttachments")
            .then().statusCode(200).body("$", hasSize(1)).body("[0].volumeId", equalTo(volumeId));
        given().when().get("/20160918/volumeAttachments")
            .then().statusCode(400).body("code", equalTo("MissingParameter"));
        given().when().delete("/20160918/volumes/" + volumeId)
            .then().statusCode(409).body("code", equalTo("IncorrectState"));

        given().when().delete("/20160918/volumeAttachments/" + attachmentId)
            .then().statusCode(204).header("opc-work-request-id", notNullValue());
        given().when().get("/20160918/volumeAttachments/" + attachmentId)
            .then().statusCode(200).body("lifecycleState", equalTo("DETACHED"));
    }

    @Test
    void anIscsiAttachmentCarriesItsTarget() {
        String instanceId = launch().path("id");
        String volumeId = createVolume("itiscsi");

        given().contentType("application/json")
                .body(Map.of("type", "iscsi", "instanceId", instanceId, "volumeId", volumeId))
            .when().post("/20160918/volumeAttachments")
            .then()
                .statusCode(200)
                .body("attachmentType", equalTo("iscsi"))
                .body("ipv4", notNullValue())
                .body("iqn", startsWith("iqn."))
                .body("port", equalTo(3260));
    }

    @Test
    void aPreservedBootVolumeIsListedUpdatedRelaunchedAndDeleted() {
        Response instance = launch();
        String bootVolumeId = given().queryParam("availabilityDomain", AD).queryParam("compartmentId", compartment)
                .queryParam("instanceId", instance.<String>path("id"))
            .when().get("/20160918/bootVolumeAttachments")
            .then().statusCode(200).extract().path("[0].bootVolumeId");

        given().contentType("application/json").body(Map.of("sizeInGBs", 100, "displayName", "itroot"))
            .when().put("/20160918/bootVolumes/" + bootVolumeId)
            .then().statusCode(200).header("etag", notNullValue()).body("sizeInGBs", equalTo(100));
        given().queryParam("compartmentId", compartment).queryParam("availabilityDomain", AD)
            .when().get("/20160918/bootVolumes")
            .then().statusCode(200).body("id", hasItem(bootVolumeId));
        given().when().delete("/20160918/bootVolumes/" + bootVolumeId)
            .then().statusCode(409).body("code", equalTo("IncorrectState"));

        given().queryParam("preserveBootVolume", true)
            .when().delete("/20160918/instances/" + instance.path("id"))
            .then().statusCode(204);
        String relaunched = given().contentType("application/json")
                .body(launchDetails(Map.of("sourceType", "bootVolume", "bootVolumeId", bootVolumeId)))
            .when().post("/20160918/instances")
            .then()
                .statusCode(200)
                .body("lifecycleState", equalTo("RUNNING"))
                .body("sourceDetails.sourceType", equalTo("bootVolume"))
                .body("sourceDetails.bootVolumeId", equalTo(bootVolumeId))
                .extract().path("id");
        given().queryParam("preserveBootVolume", true)
            .when().delete("/20160918/instances/" + relaunched).then().statusCode(204);

        given().when().delete("/20160918/bootVolumes/" + bootVolumeId).then().statusCode(204);
        given().when().get("/20160918/bootVolumes/" + bootVolumeId)
            .then().statusCode(200).body("lifecycleState", equalTo("TERMINATED"));
    }
}
