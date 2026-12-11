package io.floci.oci.services.recovery;

import io.floci.oci.testing.TestCompartments;
import io.floci.oci.testing.TestNetworks;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class RecoveryRestIntegrationTest {

    private static final String API = "/20210216";

    private static String compartment;
    /** A VCN of its own for each test: a VCN has a single Recovery Service subnet. */
    private TestNetworks.Network network;
    private String secondSubnet;

    @BeforeEach
    void createTestNetwork() {
        if (compartment == null) {
            compartment = TestCompartments.create("itrecovery");
        }
        network = TestNetworks.create(compartment);
        secondSubnet = TestNetworks.subnet(compartment, network.vcnId(), "10.0.1.0/24");
    }

    private Map<String, Object> createDetails(String displayName) {
        Map<String, Object> details = new HashMap<>();
        details.put("compartmentId", compartment);
        details.put("displayName", displayName);
        details.put("vcnId", network.vcnId());
        details.put("subnets", List.of(network.subnetId()));
        return details;
    }

    private static String create(Map<String, Object> details) {
        return given().contentType("application/json").body(details)
            .when().post(API + "/recoveryServiceSubnets")
            .then().statusCode(201).extract().path("id");
    }

    /** The identifier of the work request's resource with {@code actionType}, as Terraform reads it. */
    private static void assertWorkRequest(String workRequestId, String operationType, String actionType,
                                          String subnetId) {
        given().when().get(API + "/workRequests/" + workRequestId)
            .then()
                .statusCode(200)
                .header("opc-request-id", notNullValue())
                .body("id", equalTo(workRequestId))
                .body("operationType", equalTo(operationType))
                .body("status", equalTo("SUCCEEDED"))
                .body("compartmentId", notNullValue())
                .body("percentComplete", equalTo(100.0f))
                .body("timeAccepted", notNullValue())
                .body("timeFinished", notNullValue())
                .body("$", not(hasKey("errors")))
                .body("resources", hasSize(1))
                .body("resources[0].entityType", equalToIgnoringCase("recoveryservicesubnet"))
                .body("resources[0].actionType", equalTo(actionType))
                .body("resources[0].identifier", equalTo(subnetId))
                .body("resources[0].entityUri", equalTo(API + "/recoveryServiceSubnets/" + subnetId));
    }

    @Test
    void createReturnsTheSubnetAndAWorkRequestTerraformCanFollow() {
        Map<String, Object> details = createDetails("it-create");
        details.put("nsgIds", List.of(network.nsgId()));
        details.put("freeformTags", Map.of("team", "dba"));
        Response response = given().contentType("application/json").body(details)
            .when().post(API + "/recoveryServiceSubnets")
            .then()
                .statusCode(201)
                .header("opc-request-id", notNullValue())
                .header("etag", notNullValue())
                .header("opc-work-request-id", notNullValue())
                .body("id", startsWith("ocid1.recoveryservicesubnet.oc1.iad."))
                .body("compartmentId", equalTo(compartment))
                .body("displayName", equalTo("it-create"))
                .body("vcnId", equalTo(network.vcnId()))
                .body("subnetId", equalTo(network.subnetId()))
                .body("subnets", contains(network.subnetId()))
                .body("nsgIds", contains(network.nsgId()))
                .body("lifecycleState", equalTo("ACTIVE"))
                .body("lifecycleDetails", equalTo("RecoveryServiceSubnet was created successfully"))
                .body("timeCreated", notNullValue())
                .body("timeUpdated", notNullValue())
                .body("freeformTags.team", equalTo("dba"))
                .body("definedTags", anEmptyMap())
                .body("systemTags", anEmptyMap())
                .extract().response();

        String id = response.path("id");
        // OCI's Location is absolute and has no API version prefix.
        assertEquals(RestAssured.baseURI + ":" + RestAssured.port + "/recoveryServiceSubnets/" + id,
                response.header("location"));
        assertWorkRequest(response.header("opc-work-request-id"), "CREATE_RECOVERY_SERVICE_SUBNET", "CREATED", id);
        given().when().get(API + "/recoveryServiceSubnets/" + id)
            .then()
                .statusCode(200)
                .header("etag", equalTo(response.header("etag")))
                .body("id", equalTo(id))
                .body("lifecycleState", equalTo("ACTIVE"));
    }

    @Test
    void subnetIdAndSubnetsEachDefaultFromTheOther() {
        Map<String, Object> single = createDetails("it-single");
        single.remove("subnets");
        single.put("subnetId", secondSubnet);
        String id = create(single);
        given().when().get(API + "/recoveryServiceSubnets/" + id)
            .then().statusCode(200)
                .body("subnetId", equalTo(secondSubnet))
                .body("subnets", contains(secondSubnet));
        given().when().delete(API + "/recoveryServiceSubnets/" + id).then().statusCode(202);

        Map<String, Object> both = createDetails("it-both");
        both.put("subnets", List.of(secondSubnet, network.subnetId()));
        given().contentType("application/json").body(both)
            .when().post(API + "/recoveryServiceSubnets")
            .then().statusCode(201)
                .body("subnetId", equalTo(secondSubnet))
                .body("subnets", contains(secondSubnet, network.subnetId()));
    }

    @Test
    void createRefusesMissingAndUnknownReferences() {
        Map<String, Object> noVcn = createDetails("it-refused");
        noVcn.remove("vcnId");
        given().contentType("application/json").body(noVcn)
            .when().post(API + "/recoveryServiceSubnets")
            .then().statusCode(400).body("code", equalTo("MissingParameter"));

        Map<String, Object> noSubnet = createDetails("it-refused");
        noSubnet.remove("subnets");
        given().contentType("application/json").body(noSubnet)
            .when().post(API + "/recoveryServiceSubnets")
            .then().statusCode(400).body("code", equalTo("MissingParameter"));

        Map<String, Object> unknownVcn = createDetails("it-refused");
        unknownVcn.put("vcnId", "ocid1.vcn.oc1.iad.doesnotexist");
        given().contentType("application/json").body(unknownVcn)
            .when().post(API + "/recoveryServiceSubnets")
            .then().statusCode(400).body("code", equalTo("RelatedResourceNotAuthorizedOrNotFound"));

        Map<String, Object> unknownCompartment = createDetails("it-refused");
        unknownCompartment.put("compartmentId", "ocid1.compartment.oc1..doesnotexist");
        given().contentType("application/json").body(unknownCompartment)
            .when().post(API + "/recoveryServiceSubnets")
            .then().statusCode(400).body("code", equalTo("RelatedResourceNotAuthorizedOrNotFound"));

        TestNetworks.Network other = TestNetworks.create(compartment);
        Map<String, Object> foreignSubnet = createDetails("it-refused");
        foreignSubnet.put("subnets", List.of(other.subnetId()));
        given().contentType("application/json").body(foreignSubnet)
            .when().post(API + "/recoveryServiceSubnets")
            .then().statusCode(400).body("code", equalTo("InvalidParameter"));

        given().queryParam("compartmentId", compartment).queryParam("displayName", "it-refused")
            .when().get(API + "/recoveryServiceSubnets")
            .then().statusCode(200).body("items", empty());
    }

    @Test
    void subnetIdMustBeOneOfSubnetsWhenBothAreGiven() {
        Map<String, Object> details = createDetails("it-mismatch");
        details.put("subnetId", secondSubnet);
        given().contentType("application/json").body(details)
            .when().post(API + "/recoveryServiceSubnets")
            .then().statusCode(400)
                .body("code", equalTo("InvalidParameter"))
                .body("message", containsString("must be one of subnets"));
    }

    @Test
    void nsgsMustBeInTheVcnAndAtMostFive() {
        TestNetworks.Network other = TestNetworks.create(compartment);
        Map<String, Object> foreign = createDetails("it-foreign-nsg");
        foreign.put("nsgIds", List.of(other.nsgId()));
        given().contentType("application/json").body(foreign)
            .when().post(API + "/recoveryServiceSubnets")
            .then().statusCode(400).body("code", equalTo("InvalidParameter"));

        List<String> six = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            six.add(nsg(network.vcnId()));
        }
        Map<String, Object> tooMany = createDetails("it-six-nsgs");
        tooMany.put("nsgIds", six);
        given().contentType("application/json").body(tooMany)
            .when().post(API + "/recoveryServiceSubnets")
            .then().statusCode(400)
                .body("code", equalTo("InvalidParameter"))
                .body("message", containsString("at most 5"));

        Map<String, Object> five = createDetails("it-five-nsgs");
        five.put("nsgIds", six.subList(0, 5));
        String id = create(five);
        given().contentType("application/json").body(Map.of("nsgIds", six))
            .when().put(API + "/recoveryServiceSubnets/" + id)
            .then().statusCode(400).body("code", equalTo("InvalidParameter"));
        given().contentType("application/json").body(Map.of("nsgIds", List.of(other.nsgId())))
            .when().put(API + "/recoveryServiceSubnets/" + id)
            .then().statusCode(400).body("code", equalTo("InvalidParameter"));
        given().when().get(API + "/recoveryServiceSubnets/" + id)
            .then().statusCode(200).body("nsgIds", hasSize(5));
    }

    private static String nsg(String vcnId) {
        return given().contentType("application/json")
            .body(Map.of("compartmentId", compartment, "vcnId", vcnId))
            .when().post("/20160918/networkSecurityGroups")
            .then().statusCode(200).extract().path("id");
    }

    @Test
    void listFiltersSortsAndWrapsItsItems() {
        String listCompartment = TestCompartments.create("itrecoverylist");
        TestNetworks.Network listNetwork = null;
        for (String name : List.of("b-subnet", "a-subnet", "c-subnet")) {
            listNetwork = TestNetworks.create(listCompartment);
            Map<String, Object> details = createDetails(name);
            details.put("compartmentId", listCompartment);
            details.put("vcnId", listNetwork.vcnId());
            details.put("subnets", List.of(listNetwork.subnetId()));
            create(details);
        }

        given().queryParam("compartmentId", listCompartment)
                .queryParam("sortBy", "displayName").queryParam("sortOrder", "ASC")
            .when().get(API + "/recoveryServiceSubnets")
            .then()
                .statusCode(200)
                .header("opc-request-id", notNullValue())
                .body("items.displayName", contains("a-subnet", "b-subnet", "c-subnet"));
        given().queryParam("compartmentId", listCompartment).queryParam("vcnId", listNetwork.vcnId())
            .when().get(API + "/recoveryServiceSubnets")
            .then().statusCode(200).body("items.displayName", contains("c-subnet"));
        given().queryParam("compartmentId", listCompartment).queryParam("displayName", "b-subnet")
            .when().get(API + "/recoveryServiceSubnets")
            .then().statusCode(200).body("items", hasSize(1));
        given().queryParam("compartmentId", listCompartment).queryParam("vcnId", network.vcnId())
            .when().get(API + "/recoveryServiceSubnets")
            .then().statusCode(200).body("items", empty());
        given().queryParam("compartmentId", listCompartment).queryParam("limit", 2)
            .when().get(API + "/recoveryServiceSubnets")
            .then().statusCode(200).body("items", hasSize(2)).header("opc-next-page", notNullValue());
        given().queryParam("compartmentId", listCompartment).queryParam("sortBy", "TIMECREATED")
            .when().get(API + "/recoveryServiceSubnets")
            .then().statusCode(400).body("code", equalTo("InvalidParameter"));
        given().queryParam("compartmentId", listCompartment).queryParam("lifecycleState", "GONE")
            .when().get(API + "/recoveryServiceSubnets")
            .then().statusCode(400).body("code", equalTo("InvalidParameter"));
    }

    @Test
    void updateReplacesTheFieldsItNamesAndHonoursIfMatch() {
        Map<String, Object> details = createDetails("it-update");
        details.put("freeformTags", Map.of("team", "dba"));
        String id = create(details);
        String etag = given().when().get(API + "/recoveryServiceSubnets/" + id)
            .then().extract().header("etag");

        given().contentType("application/json").header("if-match", "stale")
                .body(Map.of("displayName", "it-renamed"))
            .when().put(API + "/recoveryServiceSubnets/" + id)
            .then().statusCode(412);

        String workRequestId = given().contentType("application/json").header("if-match", etag)
                .body(Map.of("displayName", "it-renamed", "subnets", List.of(secondSubnet),
                        "nsgIds", List.of(network.nsgId())))
            .when().put(API + "/recoveryServiceSubnets/" + id)
            .then().statusCode(202).header("opc-work-request-id", notNullValue())
                .extract().header("opc-work-request-id");
        assertWorkRequest(workRequestId, "UPDATE_RECOVERY_SERVICE_SUBNET", "UPDATED", id);

        given().when().get(API + "/recoveryServiceSubnets/" + id)
            .then()
                .statusCode(200)
                .header("etag", not(equalTo(etag)))
                .body("displayName", equalTo("it-renamed"))
                .body("subnets", contains(secondSubnet))
                .body("subnetId", equalTo(secondSubnet))
                .body("nsgIds", contains(network.nsgId()))
                .body("freeformTags.team", equalTo("dba"));

        TestNetworks.Network other = TestNetworks.create(compartment);
        given().contentType("application/json").body(Map.of("subnets", List.of(other.subnetId())))
            .when().put(API + "/recoveryServiceSubnets/" + id)
            .then().statusCode(400).body("code", equalTo("InvalidParameter"));
        given().when().get(API + "/recoveryServiceSubnets/" + id)
            .then().statusCode(200).body("subnets", contains(secondSubnet));
    }

    @Test
    void changeCompartmentMovesTheSubnet() {
        String id = create(createDetails("it-move"));
        String target = TestCompartments.create("itrecoverymove");

        String workRequestId = given().contentType("application/json").body(Map.of("compartmentId", target))
            .when().post(API + "/recoveryServiceSubnets/" + id + "/actions/changeCompartment")
            .then().statusCode(202).extract().header("opc-work-request-id");
        assertWorkRequest(workRequestId, "MOVE_RECOVERY_SERVICE_SUBNET", "UPDATED", id);
        given().when().get(API + "/recoveryServiceSubnets/" + id)
            .then().statusCode(200).body("compartmentId", equalTo(target));

        given().contentType("application/json").body(Map.of("compartmentId", "ocid1.compartment.oc1..doesnotexist"))
            .when().post(API + "/recoveryServiceSubnets/" + id + "/actions/changeCompartment")
            .then().statusCode(400).body("code", equalTo("RelatedResourceNotAuthorizedOrNotFound"));
    }

    @Test
    void aVcnHasASingleRecoveryServiceSubnetUntilItIsDeleted() {
        String id = create(createDetails("it-first"));

        given().contentType("application/json").body(createDetails("it-second"))
            .when().post(API + "/recoveryServiceSubnets")
            .then().statusCode(409)
                .body("code", equalTo("Conflict"))
                .body("message", equalTo("Backup Network for this VCN already exists. Please use Backup Network "
                        + "it-first in Compartment " + compartment));

        given().when().delete(API + "/recoveryServiceSubnets/" + id).then().statusCode(202);
        create(createDetails("it-second"));
    }

    @Test
    void deleteLeavesTheSubnetReadableAsDeletedAndFreesTheNetwork() {
        String subnet = TestNetworks.subnet(compartment, network.vcnId(), "10.0.2.0/24");
        Map<String, Object> details = createDetails("it-delete");
        details.put("subnets", List.of(subnet));
        String id = create(details);

        given().when().delete("/20160918/subnets/" + subnet).then().statusCode(409);

        String workRequestId = given().when().delete(API + "/recoveryServiceSubnets/" + id)
            .then().statusCode(202).extract().header("opc-work-request-id");
        assertWorkRequest(workRequestId, "DELETE_RECOVERY_SERVICE_SUBNET", "DELETED", id);
        given().when().get(API + "/recoveryServiceSubnets/" + id)
            .then().statusCode(200)
                .body("lifecycleState", equalTo("DELETED"))
                .body("lifecycleDetails", equalTo("RecoveryServiceSubnet was deleted successfully"));
        given().queryParam("compartmentId", compartment).queryParam("vcnId", network.vcnId())
            .when().get(API + "/recoveryServiceSubnets")
            .then().statusCode(200).body("items.lifecycleState", contains("DELETED"));
        given().when().delete(API + "/recoveryServiceSubnets/" + id)
            .then().statusCode(405)
                .body("code", equalTo("MethodNotAllowed"))
                .body("message", equalTo("Cannot delete a deleted resource"));
        given().contentType("application/json").body(Map.of("displayName", "late"))
            .when().put(API + "/recoveryServiceSubnets/" + id)
            .then().statusCode(404);

        given().when().delete("/20160918/subnets/" + subnet).then().statusCode(204);
    }

    @Test
    void workRequestsAreListedFilteredAndServeEmptyErrorsAndLogs() {
        String workRequestId = given().contentType("application/json").body(createDetails("it-workrequests"))
            .when().post(API + "/recoveryServiceSubnets")
            .then().statusCode(201).extract().header("opc-work-request-id");
        String id = given().when().get(API + "/workRequests/" + workRequestId)
            .then().extract().path("resources[0].identifier");

        given().queryParam("compartmentId", compartment).queryParam("resourceId", id)
            .when().get(API + "/workRequests")
            .then().statusCode(200).body("items", hasSize(1)).body("items[0].id", equalTo(workRequestId));
        given().queryParam("compartmentId", compartment).queryParam("status", "DONE")
            .when().get(API + "/workRequests")
            .then().statusCode(400).body("code", equalTo("InvalidParameter"));
        given().when().get(API + "/workRequests/" + workRequestId + "/errors")
            .then().statusCode(200).body("items", empty());
        given().when().get(API + "/workRequests/" + workRequestId + "/logs")
            .then().statusCode(200).body("items", empty());
        given().when().get(API + "/workRequests/ocid1.coreservicesworkrequest.oc1..doesnotexist")
            .then().statusCode(404).body("code", equalTo("NotAuthorizedOrNotFound"));
        given().when().get(API + "/recoveryServiceSubnets/ocid1.recoveryservicesubnet.oc1.iad.doesnotexist")
            .then().statusCode(404).body("code", equalTo("NotAuthorizedOrNotFound"));
    }
}
