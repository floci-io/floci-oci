package io.floci.oci.services.networking;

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

/** Private IPs of the VNIC a Compute instance (mock mode) gets at launch. */
@QuarkusTest
class NetworkingPrivateIpRestIntegrationTest {

    private static String compartment;
    private static TestNetworks.Network network;
    private static String vnicId;

    @BeforeEach
    void launchInstance() {
        if (compartment != null) {
            return;
        }
        compartment = TestCompartments.create("itprivateip");
        network = TestNetworks.create(compartment);
        String imageId = given().queryParam("compartmentId", compartment)
                .queryParam("operatingSystem", "Oracle Linux")
            .when().get("/20160918/images")
            .then().statusCode(200).extract().path("[0].id");
        Map<String, Object> details = new HashMap<>();
        details.put("compartmentId", compartment);
        details.put("availabilityDomain", "Floc:US-ASHBURN-AD-1");
        details.put("shape", "VM.Standard.E4.Flex");
        details.put("sourceDetails", Map.of("sourceType", "image", "imageId", imageId));
        details.put("createVnicDetails", Map.of("subnetId", network.subnetId(), "hostnameLabel", "ipweb"));
        String instanceId = given().contentType("application/json").body(details)
            .when().post("/20160918/instances")
            .then().statusCode(200).extract().path("id");
        vnicId = given().queryParam("compartmentId", compartment).queryParam("instanceId", instanceId)
            .when().get("/20160918/vnicAttachments")
            .then().statusCode(200).extract().path("[0].vnicId");
    }

    @Test
    void listPrivateIpsFindsTheInstancesPrimaryPrivateIp() {
        String privateIp = given().when().get("/20160918/vnics/" + vnicId)
            .then().statusCode(200).extract().path("privateIp");

        String id = given().queryParam("vnicId", vnicId)
            .when().get("/20160918/privateIps")
            .then()
                .statusCode(200)
                .header("opc-request-id", notNullValue())
                .body("size()", equalTo(1))
                .body("[0].id", startsWith("ocid1.privateip.oc1.iad."))
                .body("[0].ipAddress", equalTo(privateIp))
                .body("[0].isPrimary", equalTo(true))
                .body("[0].vnicId", equalTo(vnicId))
                .body("[0].subnetId", equalTo(network.subnetId()))
                .body("[0].hostnameLabel", equalTo("ipweb"))
                .body("[0].compartmentId", equalTo(compartment))
                .body("[0].ipState", equalTo("ASSIGNED"))
                .body("[0].lifetime", equalTo("EPHEMERAL"))
                .extract().path("[0].id");
        given().queryParam("subnetId", network.subnetId()).queryParam("ipAddress", privateIp)
            .when().get("/20160918/privateIps")
            .then().statusCode(200).body("[0].id", equalTo(id));
        given().when().get("/20160918/privateIps/" + id)
            .then().statusCode(200).header("etag", notNullValue()).body("isPrimary", equalTo(true));
        given().when().delete("/20160918/privateIps/" + id)
            .then().statusCode(409).body("code", equalTo("Conflict"));
        given().when().get("/20160918/privateIps")
            .then().statusCode(400).body("code", equalTo("MissingParameter"));
    }

    @Test
    void secondaryPrivateIpsAreCreatedUpdatedAndDeleted() {
        Response created = given().contentType("application/json")
                .body(Map.of("vnicId", vnicId, "displayName", "extra", "ipAddress", "10.0.0.77"))
            .when().post("/20160918/privateIps")
            .then()
                .statusCode(200)
                .header("etag", notNullValue())
                .body("ipAddress", equalTo("10.0.0.77"))
                .body("isPrimary", equalTo(false))
                .body("displayName", equalTo("extra"))
                .body("vnicId", equalTo(vnicId))
                .extract().response();
        String id = created.path("id");

        given().contentType("application/json").header("if-match", created.header("etag"))
                .body(Map.of("displayName", "renamed", "freeformTags", Map.of("team", "net")))
            .when().put("/20160918/privateIps/" + id)
            .then().statusCode(200).body("displayName", equalTo("renamed")).body("freeformTags.team", equalTo("net"));
        given().queryParam("vnicId", vnicId)
            .when().get("/20160918/privateIps")
            .then().statusCode(200).body("ipAddress", hasItem("10.0.0.77"));
        given().contentType("application/json").body(Map.of("vnicId", vnicId, "ipAddress", "10.0.0.77"))
            .when().post("/20160918/privateIps")
            .then().statusCode(409).body("code", equalTo("Conflict"));

        given().when().delete("/20160918/privateIps/" + id).then().statusCode(204);
        given().when().get("/20160918/privateIps/" + id)
            .then().statusCode(404).body("code", equalTo("NotAuthorizedOrNotFound"));
    }

    @Test
    void aReservedPrivateIpIsAssignedDetachedAndDeleted() {
        Response created = given().contentType("application/json")
                .body(Map.of("subnetId", network.subnetId(), "lifetime", "RESERVED", "displayName", "held",
                        "ipAddress", "10.0.0.88"))
            .when().post("/20160918/privateIps")
            .then()
                .statusCode(200)
                .header("etag", notNullValue())
                .body("ipAddress", equalTo("10.0.0.88"))
                .body("lifetime", equalTo("RESERVED"))
                .body("ipState", equalTo("AVAILABLE"))
                .body("compartmentId", equalTo(compartment))
                .body("$", not(hasKey("vnicId")))
                .extract().response();
        String id = created.path("id");

        given().queryParam("subnetId", network.subnetId()).queryParam("lifetime", "RESERVED")
            .when().get("/20160918/privateIps")
            .then().statusCode(200).body("id", hasItem(id));
        given().contentType("application/json").body(Map.of("vnicId", vnicId, "lifetime", "RESERVED"))
            .when().put("/20160918/privateIps/" + id)
            .then().statusCode(200).body("ipState", equalTo("ASSIGNED")).body("vnicId", equalTo(vnicId));
        given().queryParam("vnicId", vnicId)
            .when().get("/20160918/privateIps")
            .then().statusCode(200).body("ipAddress", hasItem("10.0.0.88"));

        given().when().post("/20160918/privateIps/" + id + "/actions/detach")
            .then()
                .statusCode(200)
                .header("etag", notNullValue())
                .header("opc-request-id", notNullValue())
                .body("id", equalTo(id))
                .body("ipState", equalTo("AVAILABLE"))
                .body("$", not(hasKey("vnicId")));
        given().contentType("application/json").body(Map.of("subnetId", network.subnetId(), "lifetime", "FOREVER"))
            .when().post("/20160918/privateIps")
            .then().statusCode(400).body("code", equalTo("InvalidParameter"));

        given().when().delete("/20160918/privateIps/" + id).then().statusCode(204);
        given().when().get("/20160918/privateIps/" + id)
            .then().statusCode(404).body("code", equalTo("NotAuthorizedOrNotFound"));
    }

    @Test
    void noVnicHasAnIpv6Address() {
        given().queryParam("vnicId", vnicId)
            .when().get("/20160918/ipv6")
            .then().statusCode(200).header("opc-request-id", notNullValue()).body("size()", equalTo(0));
        given().when().get("/20160918/ipv6/ocid1.ipv6.oc1.iad.nope")
            .then().statusCode(404).body("code", equalTo("NotAuthorizedOrNotFound"));
    }
}
