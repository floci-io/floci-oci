package io.floci.oci.services.compute;

import io.floci.oci.testing.TestCompartments;
import io.floci.oci.testing.TestNetworks;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class ComputeRestIntegrationTest {

    private static final String AD = "Floc:US-ASHBURN-AD-1";

    private static String compartment;
    private static TestNetworks.Network network;
    private static String imageId;

    @BeforeEach
    void createNetwork() {
        if (compartment == null) {
            compartment = TestCompartments.create("itcompute");
            network = TestNetworks.create(compartment);
            imageId = given().queryParam("compartmentId", compartment)
                    .queryParam("operatingSystem", "Oracle Linux")
                    .queryParam("operatingSystemVersion", "9")
                .when().get("/20160918/images")
                .then().statusCode(200).extract().path("[0].id");
        }
    }

    private static Map<String, Object> details(String name) {
        Map<String, Object> details = new HashMap<>();
        details.put("compartmentId", compartment);
        details.put("availabilityDomain", AD);
        details.put("displayName", name);
        details.put("shape", "VM.Standard.E4.Flex");
        details.put("shapeConfig", Map.of("ocpus", 1, "memoryInGBs", 4));
        details.put("sourceDetails", Map.of("sourceType", "image", "imageId", imageId));
        details.put("createVnicDetails", Map.of("subnetId", network.subnetId(), "hostnameLabel", name,
                "nsgIds", List.of(network.nsgId())));
        details.put("metadata", Map.of("ssh_authorized_keys", "ssh-ed25519 AAAA it", "role", "web"));
        return details;
    }

    private static Response launch(String name) {
        return given().contentType("application/json").body(details(name))
            .when().post("/20160918/instances")
            .then().statusCode(200).extract().response();
    }

    @Test
    void launchReturnsTheInstanceWithItsEtagAndAWorkRequest() {
        Response launched = given().contentType("application/json").body(details("itlaunch"))
            .when().post("/20160918/instances")
            .then()
                .statusCode(200)
                .header("opc-request-id", notNullValue())
                .header("etag", notNullValue())
                .header("opc-work-request-id", notNullValue())
                .body("id", startsWith("ocid1.instance.oc1.iad."))
                .body("lifecycleState", equalTo("RUNNING"))
                .body("availabilityDomain", equalTo(AD))
                .body("compartmentId", equalTo(compartment))
                .body("region", equalTo("iad"))
                .body("shape", equalTo("VM.Standard.E4.Flex"))
                .body("shapeConfig.ocpus", equalTo(1.0f))
                .body("shapeConfig.memoryInGBs", equalTo(4.0f))
                .body("sourceDetails.sourceType", equalTo("image"))
                .body("sourceDetails.imageId", equalTo(imageId))
                .body("imageId", equalTo(imageId))
                .body("metadata.role", equalTo("web"))
                .body("metadata.ssh_authorized_keys", equalTo("ssh-ed25519 AAAA it"))
                .body("faultDomain", equalTo("FAULT-DOMAIN-1"))
                .body("securityAttributes", equalTo(Map.of()))
                .body("systemTags", equalTo(Map.of()))
                .body("timeCreated", notNullValue())
                .extract().response();

        given().when().get("/20160918/workRequests/" + launched.header("opc-work-request-id"))
            .then()
                .statusCode(200)
                .body("status", equalTo("SUCCEEDED"))
                .body("resources[0].entityType", equalTo("instance"))
                .body("resources[0].actionType", equalTo("CREATED"))
                .body("resources[0].identifier", equalTo(launched.path("id")));
    }

    @Test
    void theVnicAndBootVolumeChainsReadBackAsTerraformWalksThem() {
        String id = launch("itchain").path("id");

        List<Map<String, Object>> attachments = given().queryParam("compartmentId", compartment)
                .queryParam("instanceId", id)
            .when().get("/20160918/vnicAttachments")
            .then()
                .statusCode(200)
                .body("$", hasSize(1))
                .body("[0].lifecycleState", equalTo("ATTACHED"))
                .body("[0].compartmentId", equalTo(compartment))
                .body("[0].subnetId", equalTo(network.subnetId()))
                .body("[0].nicIndex", equalTo(0))
                .extract().path("$");
        String vnicId = String.valueOf(attachments.get(0).get("vnicId"));
        given().when().get("/20160918/vnics/" + vnicId)
            .then()
                .statusCode(200)
                .body("isPrimary", equalTo(true))
                .body("hostnameLabel", equalTo("itchain"))
                .body("subnetId", equalTo(network.subnetId()))
                .body("privateIp", startsWith("10.0.0."))
                .body("nsgIds", contains(network.nsgId()));
        given().when().get("/20160918/vnicAttachments/" + attachments.get(0).get("id"))
            .then().statusCode(200).body("vnicId", equalTo(vnicId));

        String bootVolumeId = given().queryParam("availabilityDomain", AD).queryParam("compartmentId", compartment)
                .queryParam("instanceId", id)
            .when().get("/20160918/bootVolumeAttachments")
            .then()
                .statusCode(200)
                .body("$", hasSize(1))
                .body("[0].lifecycleState", equalTo("ATTACHED"))
                .extract().path("[0].bootVolumeId");
        given().when().get("/20160918/bootVolumes/" + bootVolumeId)
            .then()
                .statusCode(200)
                .body("lifecycleState", equalTo("AVAILABLE"))
                .body("sizeInGBs", equalTo(47))
                .body("vpusPerGB", equalTo(10))
                .body("imageId", equalTo(imageId));
    }

    @Test
    void listBootVolumeAttachmentsRequiresTheAvailabilityDomain() {
        given().queryParam("compartmentId", compartment)
            .when().get("/20160918/bootVolumeAttachments")
            .then()
                .statusCode(400)
                .header("opc-request-id", notNullValue())
                .body("code", equalTo("MissingParameter"))
                .body("message", equalTo("Missing required parameter: availabilityDomain"));
    }

    @Test
    void listInstancesIsABareArrayWithPaging() {
        String first = launch("itlist-a").path("id");
        String second = launch("itlist-b").path("id");

        given().queryParam("compartmentId", compartment).queryParam("sortBy", "DISPLAYNAME")
                .queryParam("sortOrder", "ASC").queryParam("displayName", "itlist-a")
            .when().get("/20160918/instances")
            .then()
                .statusCode(200)
                .header("opc-request-id", notNullValue())
                .body("$", hasSize(1))
                .body("[0].id", equalTo(first));
        given().queryParam("compartmentId", compartment).queryParam("limit", 1)
            .when().get("/20160918/instances")
            .then().statusCode(200).header("opc-next-page", notNullValue()).body("$", hasSize(1));
        given().queryParam("compartmentId", compartment).queryParam("displayName", "itlist-b")
            .when().get("/20160918/instances")
            .then().statusCode(200).body("[0].id", equalTo(second));
        given().when().get("/20160918/instances")
            .then().statusCode(400).body("code", equalTo("MissingParameter"));
    }

    @Test
    void instanceActionsReturnTheInstanceAndHonourIfMatch() {
        Response launched = launch("itaction");
        String id = launched.path("id");

        given().header("if-match", "stale").when().post("/20160918/instances/" + id + "?action=STOP")
            .then().statusCode(412).body("code", equalTo("NoEtagMatch"));
        String etag = given().header("if-match", launched.header("etag"))
            .when().post("/20160918/instances/" + id + "?action=STOP")
            .then()
                .statusCode(200)
                .header("etag", notNullValue())
                .body("id", equalTo(id))
                .body("lifecycleState", equalTo("STOPPED"))
                .extract().header("etag");
        given().when().post("/20160918/instances/" + id + "?action=RESET")
            .then()
                .statusCode(409)
                .header("opc-request-id", notNullValue())
                .body("code", equalTo("IncorrectState"))
                .body("message", equalTo("Instance " + id + " is STOPPED"));
        given().header("if-match", etag).when().post("/20160918/instances/" + id + "?action=START")
            .then().statusCode(200).body("lifecycleState", equalTo("RUNNING"));
        given().when().post("/20160918/instances/" + id + "?action=NAP")
            .then().statusCode(400).body("code", equalTo("InvalidParameter"));
    }

    @Test
    void updateReturnsTheInstanceAndAnUpdatedWorkRequest() {
        String id = launch("itupdate").path("id");

        Response updated = given().contentType("application/json")
                .body(Map.of("displayName", "itupdated", "freeformTags", Map.of("env", "dev"),
                        "shapeConfig", Map.of("ocpus", 2, "memoryInGBs", 8)))
            .when().put("/20160918/instances/" + id)
            .then()
                .statusCode(200)
                .header("etag", notNullValue())
                .header("opc-work-request-id", notNullValue())
                .body("displayName", equalTo("itupdated"))
                .body("freeformTags.env", equalTo("dev"))
                .body("shapeConfig.ocpus", equalTo(2.0f))
                .body("metadata.role", equalTo("web"))
                .extract().response();
        given().when().get("/20160918/workRequests/" + updated.header("opc-work-request-id"))
            .then().statusCode(200)
                .body("resources[0].entityType", equalTo("instance"))
                .body("resources[0].actionType", equalTo("UPDATED"));
    }

    @Test
    void terminateAnswers204AndTheInstanceStaysReadableAsTerminated() {
        String id = launch("itterminate").path("id");

        given().when().delete("/20160918/instances/" + id)
            .then()
                .statusCode(204)
                .header("opc-request-id", notNullValue())
                .header("opc-work-request-id", notNullValue());
        given().when().get("/20160918/instances/" + id)
            .then().statusCode(200).body("lifecycleState", equalTo("TERMINATED"));
        given().queryParam("compartmentId", compartment).queryParam("instanceId", id)
            .when().get("/20160918/vnicAttachments")
            .then().statusCode(200).body("[0].lifecycleState", equalTo("DETACHED"));
        given().when().post("/20160918/instances/" + id + "?action=START")
            .then().statusCode(409).body("code", equalTo("IncorrectState"));
    }

    @Test
    void anUnknownInstanceIsNotAuthorizedOrNotFound() {
        given().when().get("/20160918/instances/ocid1.instance.oc1.iad.nope")
            .then()
                .statusCode(404)
                .header("opc-request-id", notNullValue())
                .body("code", equalTo("NotAuthorizedOrNotFound"))
                .body("message", equalTo(
                        "Authorization failed or requested resource not found: instance ocid1.instance.oc1.iad.nope"));
    }

    @Test
    void launchChecksTheSubnetAndTheImage() {
        Map<String, Object> badSubnet = details("itbadsubnet");
        badSubnet.put("createVnicDetails", Map.of("subnetId", "ocid1.subnet.oc1.iad.nope"));
        given().contentType("application/json").body(badSubnet)
            .when().post("/20160918/instances")
            .then().statusCode(400).body("code", equalTo("RelatedResourceNotAuthorizedOrNotFound"));

        Map<String, Object> badImage = details("itbadimage");
        badImage.put("sourceDetails", Map.of("sourceType", "image", "imageId", "ocid1.image.oc1.iad.nope"));
        given().contentType("application/json").body(badImage)
            .when().post("/20160918/instances")
            .then()
                .statusCode(400)
                .body("code", equalTo("RelatedResourceNotAuthorizedOrNotFound"))
                .body("message", equalTo(
                        "Authorization failed or requested resource not found: image ocid1.image.oc1.iad.nope"));
    }

    @Test
    void imagesAndShapesAreBareArrays() {
        given().queryParam("compartmentId", compartment).queryParam("sortBy", "DISPLAYNAME")
                .queryParam("sortOrder", "ASC")
            .when().get("/20160918/images")
            .then()
                .statusCode(200)
                .body("$", hasSize(4))
                .body("[0].displayName", startsWith("Canonical-Ubuntu-22.04"))
                .body("[0].lifecycleState", equalTo("AVAILABLE"))
                .body("[0].operatingSystem", equalTo("Canonical Ubuntu"));
        given().when().get("/20160918/images/" + imageId)
            .then().statusCode(200).body("operatingSystemVersion", equalTo("9"));
        given().queryParam("compartmentId", compartment)
            .when().get("/20160918/shapes")
            .then()
                .statusCode(200)
                .body("shape", hasItems("VM.Standard.E4.Flex", "VM.Standard.A1.Flex", "VM.Standard.E2.1.Micro"))
                .body("find { it.shape == 'VM.Standard.E4.Flex' }.isFlexible", equalTo(true))
                .body("find { it.shape == 'VM.Standard.E4.Flex' }.ocpuOptions.max", equalTo(64.0f));
    }

    @Test
    void anInstancesLifecycleIsDeliveredToAStream() {
        String name = "itevents" + System.nanoTime();
        String streamId = given().contentType("application/json")
                .body(Map.of("name", name, "partitions", 1, "compartmentId", compartment))
            .when().post("/20180418/streams")
            .then().statusCode(200).extract().path("id");
        given().contentType("application/json")
                .body(Map.of("compartmentId", compartment, "displayName", name, "isEnabled", true,
                        "condition", "{\"eventType\":\"com.oraclecloud.computeapi.*\",\"data\":{\"resourceName\":\""
                                + name + "\"}}",
                        "actions", Map.of("actions", List.of(Map.of(
                                "actionType", "OSS", "isEnabled", true, "streamId", streamId)))))
            .when().post("/20181201/rules")
            .then().statusCode(200);

        String id = launch(name).path("id");
        given().contentType("application/json").queryParam("action", "STOP")
            .when().post("/20160918/instances/" + id)
            .then().statusCode(200);
        given().when().delete("/20160918/instances/" + id).then().statusCode(204);

        String cursor = given().contentType("application/json").body(Map.of("partition", "0", "type", "TRIM_HORIZON"))
            .when().post("/20180418/streams/" + streamId + "/cursors")
            .then().statusCode(200).extract().path("value");
        List<String> values = await().atMost(Duration.ofSeconds(10)).until(
                () -> given().queryParam("cursor", cursor)
                        .when().get("/20180418/streams/" + streamId + "/messages")
                        .then().statusCode(200).extract().path("value"),
                hasSize(6));

        List<JsonPath> envelopes = values.stream()
                .map(value -> JsonPath.from(new String(Base64.getDecoder().decode(value), StandardCharsets.UTF_8)))
                .toList();
        assertThat(envelopes.stream().map(envelope -> envelope.getString("eventType")).toList(), containsInAnyOrder(
                "com.oraclecloud.computeapi.launchinstance.begin", "com.oraclecloud.computeapi.launchinstance.end",
                "com.oraclecloud.computeapi.instanceaction.begin", "com.oraclecloud.computeapi.instanceaction.end",
                "com.oraclecloud.computeapi.terminateinstance.begin",
                "com.oraclecloud.computeapi.terminateinstance.end"));
        for (JsonPath envelope : envelopes) {
            assertEquals("ComputeApi", envelope.getString("source"));
            assertEquals(id, envelope.getString("data.resourceId"));
            assertEquals(compartment, envelope.getString("data.compartmentId"));
            assertEquals(AD, envelope.getString("data.availabilityDomain"));
            assertEquals(imageId, envelope.getString("data.additionalDetails.imageId"));
        }
    }
}
