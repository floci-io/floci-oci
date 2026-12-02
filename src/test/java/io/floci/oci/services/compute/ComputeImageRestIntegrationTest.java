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
class ComputeImageRestIntegrationTest {

    private static final String AD = "Floc:US-ASHBURN-AD-1";

    private static String compartment;
    private static TestNetworks.Network network;
    private static String platformImageId;

    @BeforeEach
    void createNetwork() {
        if (compartment == null) {
            compartment = TestCompartments.create("itcomputeimage");
            network = TestNetworks.create(compartment);
            platformImageId = given().queryParam("compartmentId", compartment)
                    .queryParam("operatingSystem", "Canonical Ubuntu").queryParam("operatingSystemVersion", "24.04")
                .when().get("/20160918/images")
                .then().statusCode(200).extract().path("[0].id");
        }
    }

    private static String launch(String name, String imageId) {
        Map<String, Object> details = new HashMap<>();
        details.put("compartmentId", compartment);
        details.put("availabilityDomain", AD);
        details.put("displayName", name);
        details.put("shape", "VM.Standard.E4.Flex");
        details.put("sourceDetails", Map.of("sourceType", "image", "imageId", imageId));
        details.put("createVnicDetails", Map.of("subnetId", network.subnetId()));
        return given().contentType("application/json").body(details)
            .when().post("/20160918/instances")
            .then().statusCode(200).extract().path("id");
    }

    private static Response createImage(String instanceId, String name) {
        return given().contentType("application/json")
                .body(Map.of("compartmentId", compartment, "instanceId", instanceId, "displayName", name,
                        "freeformTags", Map.of("team", "web")))
            .when().post("/20160918/images");
    }

    @Test
    void createImageReturnsTheImageAndAWorkRequestAndItLaunches() {
        String instanceId = launch("itimagesource", platformImageId);

        Response created = createImage(instanceId, "it-golden")
            .then()
                .statusCode(200)
                .header("opc-request-id", notNullValue())
                .header("etag", notNullValue())
                .header("opc-work-request-id", notNullValue())
                .body("id", startsWith("ocid1.image.oc1.iad."))
                .body("compartmentId", equalTo(compartment))
                .body("displayName", equalTo("it-golden"))
                .body("baseImageId", equalTo(platformImageId))
                .body("operatingSystem", equalTo("Canonical Ubuntu"))
                .body("operatingSystemVersion", equalTo("24.04"))
                .body("lifecycleState", equalTo("AVAILABLE"))
                .body("launchMode", equalTo("PARAVIRTUALIZED"))
                .body("listingType", equalTo("NONE"))
                .body("createImageAllowed", equalTo(true))
                .body("freeformTags.team", equalTo("web"))
                .extract().response();
        String imageId = created.path("id");

        given().when().get("/20160918/workRequests/" + created.header("opc-work-request-id"))
            .then().statusCode(200)
                .body("status", equalTo("SUCCEEDED"))
                .body("resources[0].entityType", equalTo("image"))
                .body("resources[0].actionType", equalTo("CREATED"))
                .body("resources[0].identifier", equalTo(imageId));
        given().when().get("/20160918/images/" + imageId)
            .then().statusCode(200).header("etag", equalTo(created.header("etag")))
                .body("lifecycleState", equalTo("AVAILABLE"));
        given().queryParam("compartmentId", compartment).queryParam("displayName", "it-golden")
            .when().get("/20160918/images")
            .then().statusCode(200).body("size()", equalTo(1)).body("[0].id", equalTo(imageId));

        String launched = launch("itimagelaunch", imageId);
        given().when().get("/20160918/instances/" + launched)
            .then().statusCode(200)
                .body("imageId", equalTo(imageId))
                .body("sourceDetails.imageId", equalTo(imageId))
                .body("lifecycleState", equalTo("RUNNING"));
        given().queryParam("compartmentId", compartment).queryParam("imageId", imageId)
            .when().get("/20160918/shapes")
            .then().statusCode(200).body("size()", greaterThan(0));
    }

    @Test
    void updateMoveAndDeleteACustomImage() {
        String instanceId = launch("itimageupdate", platformImageId);
        Response created = createImage(instanceId, "it-update").then().statusCode(200).extract().response();
        String imageId = created.path("id");

        given().contentType("application/json").header("if-match", "stale").body(Map.of("displayName", "x"))
            .when().put("/20160918/images/" + imageId)
            .then().statusCode(412).body("code", equalTo("NoEtagMatch"));
        String etag = given().contentType("application/json").header("if-match", created.header("etag"))
                .body(Map.of("displayName", "it-renamed", "operatingSystemVersion", "24.04.1"))
            .when().put("/20160918/images/" + imageId)
            .then().statusCode(200)
                .body("displayName", equalTo("it-renamed"))
                .body("operatingSystemVersion", equalTo("24.04.1"))
                .extract().header("etag");

        String target = TestCompartments.create("itcomputeimagemove");
        given().contentType("application/json").header("if-match", etag).body(Map.of("compartmentId", target))
            .when().post("/20160918/images/" + imageId + "/actions/changeCompartment")
            .then().statusCode(200).header("etag", notNullValue());
        given().when().get("/20160918/images/" + imageId)
            .then().statusCode(200).body("compartmentId", equalTo(target));

        given().when().delete("/20160918/images/" + imageId)
            .then().statusCode(204).header("opc-request-id", notNullValue());
        given().when().get("/20160918/images/" + imageId)
            .then().statusCode(200).body("lifecycleState", equalTo("DELETED"));
        given().queryParam("compartmentId", target)
            .when().get("/20160918/images")
            .then().statusCode(200).body("id", not(hasItem(imageId)));
        Map<String, Object> details = new HashMap<>();
        details.put("compartmentId", compartment);
        details.put("availabilityDomain", AD);
        details.put("shape", "VM.Standard.E4.Flex");
        details.put("sourceDetails", Map.of("sourceType", "image", "imageId", imageId));
        details.put("createVnicDetails", Map.of("subnetId", network.subnetId()));
        given().contentType("application/json").body(details)
            .when().post("/20160918/instances")
            .then().statusCode(400).body("code", equalTo("RelatedResourceNotAuthorizedOrNotFound"));
    }

    @Test
    void platformImagesCannotBeChangedAndAnInstanceMustExist() {
        given().when().delete("/20160918/images/" + platformImageId)
            .then().statusCode(404).body("code", equalTo("NotAuthorizedOrNotFound"));
        given().contentType("application/json").body(Map.of("displayName", "x"))
            .when().put("/20160918/images/" + platformImageId)
            .then().statusCode(404).body("code", equalTo("NotAuthorizedOrNotFound"));
        createImage("ocid1.instance.oc1.iad.nope", "x")
            .then().statusCode(400).body("code", equalTo("RelatedResourceNotAuthorizedOrNotFound"));
        given().contentType("application/json")
                .body(Map.of("compartmentId", compartment, "imageSourceDetails",
                        Map.of("sourceType", "objectStorageUri", "sourceUri", "https://objectstorage/x")))
            .when().post("/20160918/images")
            .then().statusCode(501).body("code", equalTo("MethodNotImplemented"));
    }
}
