package io.floci.oci.services.compute;

import io.floci.oci.testing.TestCompartments;
import io.floci.oci.testing.TestNetworks;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;

@QuarkusTest
class ComputeVnicRestIntegrationTest {

    private static final String AD = "Floc:US-ASHBURN-AD-1";

    private static String compartment;
    private static TestNetworks.Network network;
    private static String secondSubnet;
    private static String imageId;

    @BeforeEach
    void createNetwork() {
        if (compartment == null) {
            compartment = TestCompartments.create("itcomputevnic");
            network = TestNetworks.create(compartment);
            secondSubnet = TestNetworks.subnet(compartment, network.vcnId(), "10.0.5.0/24");
            imageId = given().queryParam("compartmentId", compartment)
                    .queryParam("operatingSystem", "Oracle Linux")
                .when().get("/20160918/images")
                .then().statusCode(200).extract().path("[0].id");
        }
    }

    private static String launch(String name) {
        Map<String, Object> details = new HashMap<>();
        details.put("compartmentId", compartment);
        details.put("availabilityDomain", AD);
        details.put("displayName", name);
        details.put("shape", "VM.Standard.E4.Flex");
        details.put("shapeConfig", Map.of("ocpus", 2, "memoryInGBs", 8));
        details.put("sourceDetails", Map.of("sourceType", "image", "imageId", imageId));
        details.put("createVnicDetails", Map.of("subnetId", network.subnetId()));
        return given().contentType("application/json").body(details)
            .when().post("/20160918/instances")
            .then().statusCode(200).extract().path("id");
    }

    private static Response attach(String instanceId, Map<String, Object> vnic) {
        return given().contentType("application/json")
                .body(Map.of("instanceId", instanceId, "displayName", "secondary", "createVnicDetails", vnic))
            .when().post("/20160918/vnicAttachments");
    }

    @Test
    void attachVnicCreatesASecondaryVnicThatDetachDeletes() {
        String instanceId = launch("itvnic");

        Response attached = attach(instanceId, Map.of("subnetId", secondSubnet, "displayName", "eth1",
                "hostnameLabel", "itvnic2", "nsgIds", List.of(network.nsgId())))
            .then()
                .statusCode(200)
                .header("opc-request-id", notNullValue())
                .header("etag", notNullValue())
                .body("id", startsWith("ocid1.vnicattachment.oc1.iad."))
                .body("instanceId", equalTo(instanceId))
                .body("subnetId", equalTo(secondSubnet))
                .body("displayName", equalTo("secondary"))
                .body("nicIndex", equalTo(0))
                .body("lifecycleState", equalTo("ATTACHED"))
                .body("compartmentId", equalTo(compartment))
                .body("availabilityDomain", equalTo(AD))
                .extract().response();
        String attachmentId = attached.path("id");
        String vnicId = attached.path("vnicId");

        given().when().get("/20160918/vnics/" + vnicId)
            .then()
                .statusCode(200)
                .body("isPrimary", equalTo(false))
                .body("subnetId", equalTo(secondSubnet))
                .body("displayName", equalTo("eth1"))
                .body("hostnameLabel", equalTo("itvnic2"))
                .body("nsgIds", contains(network.nsgId()))
                .body("privateIp", startsWith("10.0.5."));
        given().queryParam("compartmentId", compartment).queryParam("instanceId", instanceId)
            .when().get("/20160918/vnicAttachments")
            .then().statusCode(200).body("size()", equalTo(2));

        given().header("if-match", "stale")
            .when().delete("/20160918/vnicAttachments/" + attachmentId)
            .then().statusCode(412).body("code", equalTo("NoEtagMatch"));
        given().header("if-match", attached.header("etag"))
            .when().delete("/20160918/vnicAttachments/" + attachmentId)
            .then().statusCode(204).header("opc-request-id", notNullValue());

        given().when().get("/20160918/vnicAttachments/" + attachmentId)
            .then().statusCode(200).body("lifecycleState", equalTo("DETACHED"));
        given().when().get("/20160918/vnics/" + vnicId)
            .then().statusCode(404).body("code", equalTo("NotAuthorizedOrNotFound"));
    }

    @Test
    void thePrimaryVnicCannotBeDetachedAndASubnetMustExist() {
        String instanceId = launch("itvnicprimary");
        String primary = given().queryParam("compartmentId", compartment).queryParam("instanceId", instanceId)
            .when().get("/20160918/vnicAttachments")
            .then().statusCode(200).extract().path("[0].id");

        given().when().delete("/20160918/vnicAttachments/" + primary)
            .then().statusCode(409).body("code", equalTo("Conflict"));
        attach(instanceId, Map.of("subnetId", "ocid1.subnet.oc1.iad.nope"))
            .then().statusCode(400).body("code", equalTo("RelatedResourceNotAuthorizedOrNotFound"));
        attach(instanceId, Map.of("displayName", "x"))
            .then().statusCode(400).body("code", equalTo("MissingParameter"));
        given().contentType("application/json")
                .body(Map.of("instanceId", instanceId, "nicIndex", 1, "createVnicDetails",
                        Map.of("subnetId", secondSubnet)))
            .when().post("/20160918/vnicAttachments")
            .then().statusCode(400).body("code", equalTo("InvalidParameter"));
    }

    @Test
    void changeCompartmentMovesTheInstanceAndItsAttachments() {
        String target = TestCompartments.create("itcomputemove");
        String instanceId = launch("itmove");
        String etag = given().when().get("/20160918/instances/" + instanceId)
            .then().statusCode(200).extract().header("etag");

        given().contentType("application/json").header("if-match", "stale")
                .body(Map.of("compartmentId", target))
            .when().post("/20160918/instances/" + instanceId + "/actions/changeCompartment")
            .then().statusCode(412).body("code", equalTo("NoEtagMatch"));
        String workRequestId = given().contentType("application/json").header("if-match", etag)
                .body(Map.of("compartmentId", target))
            .when().post("/20160918/instances/" + instanceId + "/actions/changeCompartment")
            .then()
                .statusCode(202)
                .header("opc-request-id", notNullValue())
                .header("etag", not(equalTo(etag)))
                .header("opc-work-request-id", notNullValue())
                .extract().header("opc-work-request-id");

        given().when().get("/20160918/instances/" + instanceId)
            .then().statusCode(200).body("compartmentId", equalTo(target));
        given().queryParam("compartmentId", target).queryParam("instanceId", instanceId)
            .when().get("/20160918/vnicAttachments")
            .then().statusCode(200).body("size()", equalTo(1)).body("[0].compartmentId", equalTo(target));
        given().queryParam("compartmentId", target).queryParam("availabilityDomain", AD)
                .queryParam("instanceId", instanceId)
            .when().get("/20160918/bootVolumeAttachments")
            .then().statusCode(200).body("size()", equalTo(1));
        given().when().get("/20160918/workRequests/" + workRequestId)
            .then().statusCode(200)
                .body("status", equalTo("SUCCEEDED"))
                .body("operationType", equalTo("ChangeInstanceCompartment"));

        given().contentType("application/json")
                .body(Map.of("compartmentId", "ocid1.compartment.oc1..doesnotexist"))
            .when().post("/20160918/instances/" + instanceId + "/actions/changeCompartment")
            .then().statusCode(400).body("code", equalTo("RelatedResourceNotAuthorizedOrNotFound"));
    }
}
