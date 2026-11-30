package io.floci.oci.services.apigateway;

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
class ApiGatewayRestIntegrationTest {

    private static String compartment;
    private static TestNetworks.Network network;

    @BeforeEach
    void createTestCompartment() {
        if (compartment == null) {
            compartment = TestCompartments.create("itapigw");
            network = TestNetworks.create(compartment);
        }
    }

    private static Map<String, Object> gatewayDetails() {
        Map<String, Object> details = new HashMap<>();
        details.put("compartmentId", compartment);
        details.put("endpointType", "PUBLIC");
        details.put("subnetId", network.subnetId());
        details.put("displayName", "it-gateway");
        return details;
    }

    private static Response createGateway(Map<String, Object> details) {
        return given().contentType("application/json").body(details)
            .when().post("/20190501/gateways")
            .then().statusCode(200).extract().response();
    }

    private static Map<String, Object> stockSpec() {
        return Map.of("routes", List.of(Map.of("path", "/hello", "methods", List.of("GET"),
                "backend", Map.of("type", "STOCK_RESPONSE_BACKEND", "status", 200, "body", "hi"))));
    }

    private static Response createDeployment(String gatewayId, String pathPrefix) {
        return given().contentType("application/json")
                .body(Map.of("gatewayId", gatewayId, "compartmentId", compartment, "pathPrefix", pathPrefix,
                        "specification", stockSpec()))
            .when().post("/20190501/deployments")
            .then().statusCode(200).extract().response();
    }

    @Test
    void createGatewayReturnsTheGatewayItsEtagAndAWorkRequest() {
        Map<String, Object> details = gatewayDetails();
        details.put("networkSecurityGroupIds", List.of(network.nsgId()));
        details.put("freeformTags", Map.of("team", "edge"));

        given().contentType("application/json").body(details)
            .when().post("/20190501/gateways")
            .then()
                .statusCode(200)
                .header("opc-request-id", notNullValue())
                .header("etag", notNullValue())
                .header("opc-work-request-id", startsWith("ocid1.coreservicesworkrequest."))
                .body("id", startsWith("ocid1.apigateway.oc1.iad."))
                .body("compartmentId", equalTo(compartment))
                .body("endpointType", equalTo("PUBLIC"))
                .body("subnetId", equalTo(network.subnetId()))
                .body("networkSecurityGroupIds", contains(network.nsgId()))
                .body("lifecycleState", equalTo("ACTIVE"))
                .body("hostname", matchesPattern("[a-z2-7]{26}\\.apigateway\\.us-ashburn-1\\.oci\\.localhost\\.floci\\.io"))
                .body("ipAddresses[0].ipAddress", equalTo("127.0.0.1"))
                .body("freeformTags.team", equalTo("edge"))
                .body("responseCacheDetails.type", equalTo("NONE"));
    }

    @Test
    void gatewayCrudAndTheWorkRequestsTerraformPolls() {
        Response created = createGateway(gatewayDetails());
        String gatewayId = created.path("id");
        String workRequestId = created.header("opc-work-request-id");

        given().when().get("/20190501/workRequests/" + workRequestId)
            .then()
                .statusCode(200)
                .body("id", equalTo(workRequestId))
                .body("operationType", equalTo("CREATE_GATEWAY"))
                .body("status", equalTo("SUCCEEDED"))
                .body("timeFinished", notNullValue())
                .body("resources[0].entityType", equalTo("gateway"))
                .body("resources[0].actionType", equalTo("CREATED"))
                .body("resources[0].identifier", equalTo(gatewayId));

        given().queryParam("compartmentId", compartment).queryParam("resourceId", gatewayId)
            .when().get("/20190501/workRequests")
            .then()
                .statusCode(200)
                .body("items.workRequestId", hasItem(workRequestId))
                .body("items[0].resources", nullValue());
        given().when().get("/20190501/workRequests/" + workRequestId + "/errors")
            .then().statusCode(200).body("items", empty());

        String etag = given().when().get("/20190501/gateways/" + gatewayId)
            .then().statusCode(200).body("displayName", equalTo("it-gateway"))
                .extract().header("etag");
        given().contentType("application/json").header("if-match", etag)
                .body(Map.of("displayName", "renamed"))
            .when().put("/20190501/gateways/" + gatewayId)
            .then().statusCode(202).header("opc-work-request-id", notNullValue());

        given().queryParam("compartmentId", compartment).queryParam("displayName", "renamed")
            .when().get("/20190501/gateways")
            .then()
                .statusCode(200)
                .body("items.id", contains(gatewayId))
                .body("items[0].ipAddresses", nullValue());

        String deleteWorkRequest = given().when().delete("/20190501/gateways/" + gatewayId)
            .then().statusCode(202).extract().header("opc-work-request-id");
        given().when().get("/20190501/workRequests/" + deleteWorkRequest)
            .then().statusCode(200).body("resources[0].actionType", equalTo("DELETED"));
        given().when().get("/20190501/gateways/" + gatewayId)
            .then().statusCode(200).body("lifecycleState", equalTo("DELETED"));
        given().contentType("application/json").body(Map.of("displayName", "late"))
            .when().put("/20190501/gateways/" + gatewayId)
            .then().statusCode(404).body("code", equalTo("NotAuthorizedOrNotFound"));
    }

    @Test
    void anUnknownSubnetIsA400AndAMissingOneA400() {
        Map<String, Object> details = gatewayDetails();
        details.put("subnetId", "ocid1.subnet.oc1.iad.doesnotexist");
        given().contentType("application/json").body(details)
            .when().post("/20190501/gateways")
            .then()
                .statusCode(400)
                .header("opc-request-id", notNullValue())
                .body("code", equalTo("RelatedResourceNotAuthorizedOrNotFound"));

        details.remove("subnetId");
        given().contentType("application/json").body(details)
            .when().post("/20190501/gateways")
            .then().statusCode(400).body("code", equalTo("MissingParameter"));
    }

    @Test
    void deploymentCrudKeepsTheSpecificationAndComputesTheEndpoint() {
        Response gateway = createGateway(gatewayDetails());
        String gatewayId = gateway.path("id");
        String hostname = gateway.path("hostname");

        Response created = createDeployment(gatewayId, "/v1");
        String deploymentId = created.path("id");
        created.then()
                .header("opc-work-request-id", notNullValue())
                .header("etag", notNullValue())
                .body("id", startsWith("ocid1.apideployment.oc1.iad."))
                .body("endpoint", matchesPattern("http://" + hostname.replace(".", "\\.") + "(:\\d+)?/v1"))
                .body("specification.routes[0].backend.type", equalTo("STOCK_RESPONSE_BACKEND"))
                .body("lifecycleState", equalTo("ACTIVE"));

        given().contentType("application/json")
                .body(Map.of("gatewayId", gatewayId, "compartmentId", compartment, "pathPrefix", "/v1",
                        "specification", stockSpec()))
            .when().post("/20190501/deployments")
            .then().statusCode(409).body("code", equalTo("Conflict"));

        given().queryParam("compartmentId", compartment).queryParam("gatewayId", gatewayId)
            .when().get("/20190501/deployments")
            .then()
                .statusCode(200)
                .body("items.id", contains(deploymentId))
                .body("items[0].specification", nullValue());

        given().when().delete("/20190501/gateways/" + gatewayId)
            .then().statusCode(409).body("code", equalTo("Conflict"));

        given().contentType("application/json")
                .body(Map.of("specification", Map.of("routes", List.of(Map.of("path", "/hello",
                        "backend", Map.of("type", "NOT_A_BACKEND"))))))
            .when().put("/20190501/deployments/" + deploymentId)
            .then().statusCode(400).body("code", equalTo("InvalidParameter"));

        given().when().delete("/20190501/deployments/" + deploymentId).then().statusCode(202);
        given().when().get("/20190501/deployments/" + deploymentId)
            .then().statusCode(200).body("lifecycleState", equalTo("DELETED"));
        given().when().delete("/20190501/gateways/" + gatewayId).then().statusCode(202);
    }

    @Test
    void aDeploymentOnAnUnknownGatewayIsA400() {
        given().contentType("application/json")
                .body(Map.of("gatewayId", "ocid1.apigateway.oc1.iad.missing", "compartmentId", compartment,
                        "pathPrefix", "/v1", "specification", stockSpec()))
            .when().post("/20190501/deployments")
            .then().statusCode(400).body("code", equalTo("RelatedResourceNotAuthorizedOrNotFound"));
    }

    @Test
    void changeCompartmentMovesTheGatewayAndRecordsAnUpdatedWorkRequest() {
        String gatewayId = createGateway(gatewayDetails()).path("id");
        String target = TestCompartments.create("itapigwmove");

        String workRequestId = given().contentType("application/json").body(Map.of("compartmentId", target))
            .when().post("/20190501/gateways/" + gatewayId + "/actions/changeCompartment")
            .then().statusCode(202).extract().header("opc-work-request-id");

        given().when().get("/20190501/workRequests/" + workRequestId)
            .then().statusCode(200)
                .body("resources[0].actionType", equalTo("UPDATED"))
                .body("resources[0].identifier", equalTo(gatewayId));
        given().when().get("/20190501/gateways/" + gatewayId)
            .then().statusCode(200).body("compartmentId", equalTo(target));
        given().contentType("application/json")
                .body(Map.of("compartmentId", "ocid1.compartment.oc1..doesnotexist"))
            .when().post("/20190501/gateways/" + gatewayId + "/actions/changeCompartment")
            .then().statusCode(400).body("code", equalTo("RelatedResourceNotAuthorizedOrNotFound"));
    }

    @Test
    void locksAreReturnedAndRefuseTheDelete() {
        String gatewayId = createGateway(gatewayDetails()).path("id");

        given().contentType("application/json").body(Map.of("type", "DELETE", "message", "keep it"))
            .when().post("/20190501/gateways/" + gatewayId + "/actions/addLock")
            .then()
                .statusCode(200)
                .header("etag", notNullValue())
                .body("locks[0].type", equalTo("DELETE"))
                .body("locks[0].message", equalTo("keep it"))
                .body("locks[0].timeCreated", notNullValue());
        given().when().delete("/20190501/gateways/" + gatewayId)
            .then().statusCode(409).body("code", equalTo("ResourceLocked"));
        given().queryParam("isLockOverride", true)
            .when().delete("/20190501/gateways/" + gatewayId)
            .then().statusCode(202);
    }

    @Test
    void listsNeedAKnownCompartment() {
        given().when().get("/20190501/gateways")
            .then().statusCode(400).body("code", equalTo("MissingParameter"));
        given().queryParam("compartmentId", "ocid1.compartment.oc1..doesnotexist")
            .when().get("/20190501/deployments")
            .then().statusCode(404).body("code", equalTo("NotAuthorizedOrNotFound"));
        given().queryParam("compartmentId", compartment).queryParam("sortBy", "name")
            .when().get("/20190501/gateways")
            .then().statusCode(400).body("code", equalTo("InvalidParameter"));
    }

    @Test
    void aWorkRequestCannotBeCanceledAndAnotherServicesOneIsNotFound() {
        String workRequestId = createGateway(gatewayDetails()).header("opc-work-request-id");

        given().when().delete("/20190501/workRequests/" + workRequestId)
            .then().statusCode(409).body("code", equalTo("Conflict"));
        given().when().get("/20190501/workRequests/ocid1.coreservicesworkrequest.oc1..missing")
            .then().statusCode(404).body("code", equalTo("NotAuthorizedOrNotFound"));
    }
}
