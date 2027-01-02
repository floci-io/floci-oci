package io.floci.oci.services.compute;

import io.floci.oci.testing.TestCompartments;
import io.floci.oci.testing.TestNetworks;
import io.floci.oci.testing.TestRegions;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;

@QuarkusTest
class ComputeVolumeRestIntegrationTest {

    private static final String AD = "Floc:US-ASHBURN-AD-1";
    private static final String PHX_AD = "Floc:PHX-AD-1";
    private static final String PHOENIX = "iaas.us-phoenix-1.oraclecloud.com";
    private static final String TENANCY = "ocid1.tenancy.oc1..flocitesttenancy00000000000000000000000000000000000000000";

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
        TestRegions.subscribe(TENANCY, "PHX");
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

    private static Response createReplicated(String name) {
        return given().contentType("application/json")
                .body(Map.of("compartmentId", compartment, "availabilityDomain", AD, "displayName", name,
                        "sizeInGBs", 50, "freeformTags", Map.of("env", "it"),
                        "blockVolumeReplicas", List.of(Map.of("availabilityDomain", PHX_AD))))
            .when().post("/20160918/volumes")
            .then().statusCode(200).extract().response();
    }

    @Test
    void aVolumeWithoutAReplicaAnswersNullReplicas() {
        String id = createVolume("itnoreplica");

        given().when().get("/20160918/volumes/" + id)
            .then().statusCode(200)
                .body("$", hasKey("blockVolumeReplicas"))
                .body("blockVolumeReplicas", nullValue());
        given().queryParam("compartmentId", compartment).queryParam("displayName", "itnoreplica")
            .when().get("/20160918/volumes")
            .then().statusCode(200).body("[0]", hasKey("blockVolumeReplicas")).body("[0].blockVolumeReplicas", nullValue());
    }

    @Test
    void aReplicaIsListedOnItsVolumeAndServedInItsOwnRegionOnly() {
        Response created = createReplicated("itreplica");
        String volumeId = created.path("id");
        String replicaId = created.path("blockVolumeReplicas[0].blockVolumeReplicaId");
        assertThat(replicaId, startsWith("ocid1.blockvolumereplica.oc1.phx."));
        assertThat(created.path("blockVolumeReplicas[0]"), equalTo(Map.of("availabilityDomain", PHX_AD,
                "blockVolumeReplicaId", replicaId, "displayName", "itreplica")));

        given().when().get("/20160918/blockVolumeReplicas/" + replicaId)
            .then().statusCode(404)
                .header("opc-request-id", notNullValue())
                .body("code", equalTo("NotAuthorizedOrNotFound"));
        String replicaEtag = given().header("Host", PHOENIX).when().get("/20160918/blockVolumeReplicas/" + replicaId)
            .then().statusCode(200)
                .header("opc-request-id", notNullValue())
                .header("etag", notNullValue())
                .body("id", equalTo(replicaId))
                .body("availabilityDomain", equalTo(PHX_AD))
                .body("blockVolumeId", equalTo(volumeId))
                .body("compartmentId", equalTo(compartment))
                .body("displayName", equalTo("itreplica"))
                .body("lifecycleState", equalTo("AVAILABLE"))
                .body("sizeInGBs", equalTo(50))
                .body("timeLastSynced", notNullValue())
                .body("totalDataTransferredInGBs", equalTo(0))
                .body("freeformTags.env", equalTo("it"))
                .extract().header("etag");
        given().header("Host", PHOENIX).when().get("/20160918/blockVolumeReplicas/" + replicaId)
            .then().statusCode(200).header("etag", equalTo(replicaEtag));
        given().header("Host", PHOENIX).queryParam("compartmentId", compartment).queryParam("availabilityDomain", PHX_AD)
                .queryParam("displayName", "itreplica")
            .when().get("/20160918/blockVolumeReplicas")
            .then().statusCode(200).body("$", hasSize(1)).body("[0].id", equalTo(replicaId));
        given().header("Host", PHOENIX).queryParam("compartmentId", compartment).queryParam("displayName", "itreplica")
                .queryParam("lifecycleState", "available")
            .when().get("/20160918/blockVolumeReplicas")
            .then().statusCode(200).body("$", hasSize(1)).body("[0].id", equalTo(replicaId));
        given().header("Host", PHOENIX).queryParam("compartmentId", compartment).queryParam("displayName", "ItReplica")
            .when().get("/20160918/blockVolumeReplicas")
            .then().statusCode(200).body("$", hasSize(0));
        given().queryParam("compartmentId", compartment).queryParam("displayName", "itreplica")
            .when().get("/20160918/blockVolumeReplicas")
            .then().statusCode(200).body("$", hasSize(0));
        given().queryParam("compartmentId", compartment).queryParam("displayName", "itreplica")
            .when().get("/20160918/volumes")
            .then().statusCode(200).body("[0].blockVolumeReplicas[0].blockVolumeReplicaId", equalTo(replicaId));
        given().header("Host", PHOENIX).queryParam("availabilityDomain", PHX_AD)
            .when().get("/20160918/blockVolumeReplicas")
            .then().statusCode(400).body("code", equalTo("MissingParameter")).body("message", equalTo("Missing compartmentId"));
        given().header("Host", PHOENIX).when().get("/20160918/blockVolumeReplicas")
            .then().statusCode(400).body("code", equalTo("MissingParameter")).body("message", equalTo("Missing Parameter"));
    }

    @Test
    void aReplicatedVolumeIsDeletedOnlyAfterItsReplicaIsRemoved() {
        Response created = createReplicated("itremove");
        String volumeId = created.path("id");
        String replicaId = created.path("blockVolumeReplicas[0].blockVolumeReplicaId");
        String replicaEtag = given().header("Host", PHOENIX).when().get("/20160918/blockVolumeReplicas/" + replicaId)
            .then().statusCode(200).header("etag", notNullValue()).extract().header("etag");

        given().when().delete("/20160918/volumes/" + volumeId)
            .then().statusCode(409).body("code", equalTo("Conflict")).body("message", equalTo("Volume " + volumeId
                    + " cannot be deleted while volume replication is enabled. Disable volume replication before"
                    + " deleting the volume."));
        given().contentType("application/json")
                .body(Map.of("blockVolumeReplicas", List.of(Map.of("availabilityDomain", PHX_AD, "displayName", "renamed"))))
            .when().put("/20160918/volumes/" + volumeId)
            .then().statusCode(400).body("code", equalTo("InvalidParameter")).body("message", equalTo("Parameters are"
                    + " invalid or incorrectly formatted. Update volume requires at least one parameter to update."));
        given().contentType("application/json")
                .body(Map.of("blockVolumeReplicas", List.of(Map.of("availabilityDomain", PHX_AD),
                        Map.of("availabilityDomain", PHX_AD))))
            .when().put("/20160918/volumes/" + volumeId)
            .then().statusCode(400).body("code", equalTo("InvalidParameter")).body("message", equalTo("The maximum"
                    + " number of volume replicas you can specify is one. Remove all of the volume replicas from the"
                    + " list except for one and retry the operation.."));

        given().contentType("application/json")
                .body(Map.of("blockVolumeReplicas", List.of(Map.of("availabilityDomain", AD))))
            .when().put("/20160918/volumes/" + volumeId)
            .then().statusCode(409).body("code", equalTo("Conflict")).body("message", equalTo("A volume replica "
                    + replicaId + " already exists for volume " + volumeId + " in a different Availability Domain."));

        String etag = given().when().get("/20160918/volumes/" + volumeId).then().extract().header("etag");
        given().contentType("application/json").body(Map.of("blockVolumeReplicas", List.of()))
            .when().put("/20160918/volumes/" + volumeId)
            .then().statusCode(200)
                .header("etag", equalTo(etag))
                .body("blockVolumeReplicas[0].blockVolumeReplicaId", equalTo(replicaId));
        given().when().get("/20160918/volumes/" + volumeId)
            .then().statusCode(200).header("etag", not(etag)).body("blockVolumeReplicas", nullValue());
        given().header("Host", PHOENIX).when().get("/20160918/blockVolumeReplicas/" + replicaId)
            .then().statusCode(200).header("etag", not(replicaEtag)).body("lifecycleState", equalTo("TERMINATED"));
        given().when().delete("/20160918/volumes/" + volumeId).then().statusCode(204);
    }

    @Test
    void aReplicaIsActivatedAsAVolumeInItsRegionAndStaysAvailable() {
        Response created = createReplicated("itactivate");
        String replicaId = created.path("blockVolumeReplicas[0].blockVolumeReplicaId");

        String activated = given().header("Host", PHOENIX).contentType("application/json")
                .body(Map.of("compartmentId", compartment, "availabilityDomain", PHX_AD, "displayName", "itactivated",
                        "sourceDetails", Map.of("type", "blockVolumeReplica", "id", replicaId)))
            .when().post("/20160918/volumes")
            .then().statusCode(200)
                .body("isHydrated", equalTo(false))
                .body("id", startsWith("ocid1.volume.oc1.phx."))
                .body("availabilityDomain", equalTo(PHX_AD))
                .body("sizeInGBs", equalTo(50))
                .body("sourceDetails", equalTo(Map.of("type", "blockVolumeReplica", "id", replicaId)))
                .extract().path("id");
        given().header("Host", PHOENIX).when().get("/20160918/volumes/" + activated)
            .then().statusCode(200).body("isHydrated", equalTo(true));
        given().header("Host", PHOENIX).when().get("/20160918/blockVolumeReplicas/" + replicaId)
            .then().statusCode(200).body("lifecycleState", equalTo("AVAILABLE"));
        given().contentType("application/json")
                .body(Map.of("compartmentId", compartment, "availabilityDomain", AD,
                        "blockVolumeReplicas", List.of(Map.of("availabilityDomain", "Xxxx:NOWHERE-AD-1"))))
            .when().post("/20160918/volumes")
            .then().statusCode(400).body("code", equalTo("InvalidParameter"))
                .body("message", equalTo("availabilityDomain of volume replica is invalid or incorrectly formatted."));
    }

    @Test
    void launchWithCreatedAndExistingVolumesListsBothAndTerminatesWithPreserveFlag() {
        String existingVolumeId = createVolume("it-launch-existing");
        String secondCompartment = TestCompartments.create("itlaunchvol");

        Map<String, Object> badCompartment = launchDetails(Map.of("sourceType", "image", "imageId", imageId));
        badCompartment.put("launchVolumeAttachments", List.of(Map.of(
                "type", "paravirtualized",
                "launchCreateVolumeDetails", Map.of(
                        "volumeCreationType", "ATTRIBUTES",
                        "sizeInGBs", 50,
                        "compartmentId", "ocid1.compartment.oc1..doesnotexist"))));
        given().contentType("application/json").body(badCompartment)
            .when().post("/20160918/instances")
            .then().statusCode(400).body("code", equalTo("RelatedResourceNotAuthorizedOrNotFound"));

        Map<String, Object> details = launchDetails(Map.of("sourceType", "image", "imageId", imageId));
        details.put("launchVolumeAttachments", List.of(
                Map.of("type", "paravirtualized", "displayName", "it-launch-created-att",
                        "launchCreateVolumeDetails", Map.of(
                                "volumeCreationType", "ATTRIBUTES",
                                "sizeInGBs", 60,
                                "compartmentId", secondCompartment,
                                "displayName", "it-launch-created")),
                Map.of("type", "paravirtualized", "displayName", "it-launch-existing-att",
                        "volumeId", existingVolumeId)));

        String instanceId = given().contentType("application/json").body(details)
            .when().post("/20160918/instances")
            .then().statusCode(200).body("lifecycleState", equalTo("RUNNING")).extract().path("id");

        Response listed = given().queryParam("compartmentId", compartment).queryParam("instanceId", instanceId)
            .when().get("/20160918/volumeAttachments")
            .then()
                .statusCode(200)
                .body("$", hasSize(2))
                .body("lifecycleState", everyItem(equalTo("ATTACHED")))
                .extract().response();

        String createdVolumeId = listed.path("find { it.displayName == 'it-launch-created-att' }.volumeId");
        assertThat(listed.path("find { it.displayName == 'it-launch-created-att' }.isVolumeCreatedDuringLaunch"),
                equalTo(true));
        assertThat(listed.path("find { it.displayName == 'it-launch-existing-att' }.isVolumeCreatedDuringLaunch"),
                equalTo(false));
        assertThat(listed.path("find { it.displayName == 'it-launch-existing-att' }.volumeId"),
                equalTo(existingVolumeId));

        given().when().get("/20160918/volumes/" + createdVolumeId)
            .then().statusCode(200)
                .body("compartmentId", equalTo(secondCompartment))
                .body("sizeInGBs", equalTo(60))
                .body("displayName", equalTo("it-launch-created"))
                .body("lifecycleState", equalTo("AVAILABLE"));

        given().queryParam("preserveDataVolumesCreatedAtLaunch", false)
            .when().delete("/20160918/instances/" + instanceId)
            .then().statusCode(204).header("opc-work-request-id", notNullValue());

        given().when().get("/20160918/volumes/" + createdVolumeId)
            .then().statusCode(200).body("lifecycleState", equalTo("TERMINATED"));
        given().when().get("/20160918/volumes/" + existingVolumeId)
            .then().statusCode(200).body("lifecycleState", equalTo("AVAILABLE"));
    }
}
