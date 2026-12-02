package io.floci.oci.services.redis;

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
class RedisRestIntegrationTest {

    private static String compartment;
    private static TestNetworks.Network network;

    @BeforeEach
    void createTestCompartment() {
        if (compartment == null) {
            compartment = TestCompartments.create("itredis");
            network = TestNetworks.create(compartment);
        }
    }

    private static Map<String, Object> createDetails(String displayName) {
        Map<String, Object> details = new HashMap<>();
        details.put("displayName", displayName);
        details.put("compartmentId", compartment);
        details.put("nodeCount", 2);
        details.put("softwareVersion", "VALKEY_7_2");
        details.put("nodeMemoryInGBs", 2);
        details.put("subnetId", network.subnetId());
        return details;
    }

    private static Response create(String displayName) {
        return given().contentType("application/json").body(createDetails(displayName))
            .when().post("/20220315/redisClusters")
            .then().statusCode(200).extract().response();
    }

    @Test
    void createReturnsTheClusterWithItsEtagAndWorkRequest() {
        given().contentType("application/json").body(createDetails("it-create"))
            .when().post("/20220315/redisClusters")
            .then()
                .statusCode(200)
                .header("opc-request-id", notNullValue())
                .header("etag", notNullValue())
                .header("opc-work-request-id", notNullValue())
                .body("id", startsWith("ocid1.rediscluster.oc1.iad."))
                .body("displayName", equalTo("it-create"))
                .body("compartmentId", equalTo(compartment))
                .body("lifecycleState", equalTo("ACTIVE"))
                .body("nodeCount", equalTo(2))
                .body("nodeMemoryInGBs", equalTo(2.0f))
                .body("softwareVersion", equalTo("VALKEY_7_2"))
                .body("clusterMode", equalTo("NONSHARDED"))
                .body("subnetId", equalTo(network.subnetId()))
                .body("primaryFqdn", endsWith("-p.redis.us-ashburn-1.oci.oraclecloud.com"))
                .body("primaryEndpointIpAddress", notNullValue())
                .body("replicasFqdn", notNullValue())
                .body("replicasEndpointIpAddress", notNullValue())
                .body("nodeCollection.items", hasSize(2))
                .body("nodeCollection.items[0].privateEndpointFqdn", notNullValue())
                .body("nsgIds", empty())
                .body("systemTags", anEmptyMap());
    }

    @Test
    void aShardedClusterHasADiscoveryEndpointAndNodesPerShard() {
        Map<String, Object> details = createDetails("it-sharded");
        details.put("clusterMode", "SHARDED");
        details.put("shardCount", 3);
        details.put("nodeCount", 1);
        String id = given().contentType("application/json").body(details)
            .when().post("/20220315/redisClusters")
            .then()
                .statusCode(200)
                .body("clusterMode", equalTo("SHARDED"))
                .body("shardCount", equalTo(3))
                .body("discoveryFqdn", endsWith(".redis.us-ashburn-1.oci.oraclecloud.com"))
                .body("discoveryEndpointIpAddress", notNullValue())
                .body("primaryFqdn", equalTo(""))
                .body("replicasFqdn", equalTo(""))
                .body("nodeCollection.items", hasSize(3))
                .extract().path("id");

        given().queryParam("compartmentId", compartment).queryParam("displayName", "it-sharded")
            .when().get("/20220315/redisClusters")
            .then()
                .statusCode(200)
                .body("items[0].discoveryFqdn", endsWith(".redis.us-ashburn-1.oci.oraclecloud.com"));

        given().when().get("/20220315/redisClusters/" + id + "/nodes")
            .then()
                .statusCode(200)
                .body("items.shardNumber", contains(1, 2, 3));
    }

    @Test
    void theCreateWorkRequestNamesTheClusterAsCreated() {
        Response created = create("it-workrequest");
        String id = created.path("id");
        String workRequestId = created.header("opc-work-request-id");

        given().when().get("/20220315/workRequests/" + workRequestId)
            .then()
                .statusCode(200)
                .header("opc-request-id", notNullValue())
                .body("id", equalTo(workRequestId))
                .body("operationType", equalTo("CREATE_REDIS_CLUSTER"))
                .body("status", equalTo("SUCCEEDED"))
                .body("compartmentId", equalTo(compartment))
                .body("percentComplete", equalTo(100.0f))
                .body("timeFinished", notNullValue())
                .body("resources[0].entityType", equalTo("redisCluster"))
                .body("resources[0].actionType", equalTo("CREATED"))
                .body("resources[0].identifier", equalTo(id))
                .body("resources[0].entityUri", equalTo("/20220315/redisClusters/" + id))
                .body("$", not(hasKey("errors")));

        given().queryParam("compartmentId", compartment).queryParam("resourceId", id)
            .when().get("/20220315/workRequests")
            .then()
                .statusCode(200)
                .body("items", hasSize(1))
                .body("items[0].id", equalTo(workRequestId));

        given().when().get("/20220315/workRequests/" + workRequestId + "/errors")
            .then().statusCode(200).body("items", empty());
        given().when().get("/20220315/workRequests/" + workRequestId + "/logs")
            .then().statusCode(200).body("items", empty());
        given().when().delete("/20220315/workRequests/" + workRequestId)
            .then().statusCode(409).body("code", equalTo("Conflict"));
    }

    @Test
    void getListAndNodesServeCollections() {
        String id = create("it-get").path("id");

        given().when().get("/20220315/redisClusters/" + id)
            .then()
                .statusCode(200)
                .header("etag", notNullValue())
                .body("id", equalTo(id));

        given().queryParam("compartmentId", compartment).queryParam("displayName", "it-get")
            .when().get("/20220315/redisClusters")
            .then()
                .statusCode(200)
                .header("opc-request-id", notNullValue())
                .body("items", hasSize(1))
                .body("items[0].id", equalTo(id))
                .body("items[0].primaryFqdn", notNullValue())
                .body("items[0]", not(hasKey("nodeCollection")));

        given().when().get("/20220315/redisClusters/" + id + "/nodes")
            .then()
                .statusCode(200)
                .body("items", hasSize(2))
                .body("items[0].redisClusterId", equalTo(id))
                .body("items[0].displayName", equalTo("it-get-1"));

        given().queryParam("compartmentId", compartment).queryParam("limit", 1)
            .when().get("/20220315/redisClusters")
            .then()
                .statusCode(200)
                .body("items", hasSize(1))
                .header("opc-next-page", notNullValue());
    }

    @Test
    void updateAndChangeCompartmentAnswer202WithAWorkRequest() {
        String id = create("it-update").path("id");

        String update = given().contentType("application/json")
                .body(Map.of("displayName", "it-updated", "nodeCount", 3, "nsgIds", List.of(network.nsgId())))
            .when().put("/20220315/redisClusters/" + id)
            .then()
                .statusCode(202)
                .header("opc-work-request-id", notNullValue())
                .extract().header("opc-work-request-id");

        given().when().get("/20220315/workRequests/" + update)
            .then()
                .body("operationType", equalTo("UPDATE_REDIS_CLUSTER"))
                .body("resources[0].actionType", equalTo("UPDATED"));
        given().when().get("/20220315/redisClusters/" + id)
            .then()
                .body("displayName", equalTo("it-updated"))
                .body("nodeCount", equalTo(3))
                .body("nodeCollection.items", hasSize(3))
                .body("nsgIds", contains(network.nsgId()));

        String other = TestCompartments.create("itredismove");
        String move = given().contentType("application/json").body(Map.of("compartmentId", other))
            .when().post("/20220315/redisClusters/" + id + "/actions/changeCompartment")
            .then().statusCode(202).extract().header("opc-work-request-id");
        given().when().get("/20220315/workRequests/" + move)
            .then().body("operationType", equalTo("MOVE_REDIS_CLUSTER"));
        given().when().get("/20220315/redisClusters/" + id)
            .then().body("compartmentId", equalTo(other));
    }

    @Test
    void deleteRemovesTheCluster() {
        String id = create("it-delete").path("id");

        String delete = given().when().delete("/20220315/redisClusters/" + id)
            .then().statusCode(202).extract().header("opc-work-request-id");

        given().when().get("/20220315/workRequests/" + delete)
            .then()
                .body("operationType", equalTo("DELETE_REDIS_CLUSTER"))
                .body("status", equalTo("SUCCEEDED"))
                .body("resources[0].actionType", equalTo("DELETED"));
        given().when().get("/20220315/redisClusters/" + id)
            .then()
                .statusCode(404)
                .header("opc-request-id", notNullValue())
                .body("code", equalTo("NotAuthorizedOrNotFound"));
    }

    @Test
    void invalidRequestsAnswerExactErrors() {
        Map<String, Object> missing = createDetails("it-missing");
        missing.remove("nodeCount");
        given().contentType("application/json").body(missing)
            .when().post("/20220315/redisClusters")
            .then()
                .statusCode(400)
                .header("opc-request-id", notNullValue())
                .body("code", equalTo("MissingParameter"))
                .body("message", equalTo("Missing required parameter: nodeCount"));

        Map<String, Object> badVersion = createDetails("it-bad-version");
        badVersion.put("softwareVersion", "REDIS_9");
        given().contentType("application/json").body(badVersion)
            .when().post("/20220315/redisClusters")
            .then()
                .statusCode(400)
                .body("code", equalTo("InvalidParameter"))
                .body("message", equalTo("Invalid softwareVersion: REDIS_9"));

        Map<String, Object> badSubnet = createDetails("it-bad-subnet");
        badSubnet.put("subnetId", "ocid1.subnet.oc1.iad.doesnotexist");
        given().contentType("application/json").body(badSubnet)
            .when().post("/20220315/redisClusters")
            .then()
                .statusCode(400)
                .body("code", equalTo("RelatedResourceNotAuthorizedOrNotFound"));

        Map<String, Object> badCompartment = createDetails("it-bad-compartment");
        badCompartment.put("compartmentId", "ocid1.compartment.oc1..doesnotexist");
        given().contentType("application/json").body(badCompartment)
            .when().post("/20220315/redisClusters")
            .then()
                .statusCode(400)
                .body("code", equalTo("RelatedResourceNotAuthorizedOrNotFound"));

        given().when().get("/20220315/redisClusters/ocid1.rediscluster.oc1.iad.missing")
            .then()
                .statusCode(404)
                .body("code", equalTo("NotAuthorizedOrNotFound"));

        given().queryParam("lifecycleState", "RUNNING")
            .when().get("/20220315/redisClusters")
            .then()
                .statusCode(400)
                .body("code", equalTo("InvalidParameter"));
    }

    @Test
    void aStaleEtagIsRefused() {
        String id = create("it-etag").path("id");

        given().contentType("application/json").header("if-match", "stale").body(Map.of("displayName", "x"))
            .when().put("/20220315/redisClusters/" + id)
            .then()
                .statusCode(412)
                .body("code", equalTo("NoEtagMatch"));
    }

    @Test
    void theSubnetCannotBeDeletedWhileAClusterUsesIt() {
        String vcnId = network.vcnId();
        String subnetId = TestNetworks.subnet(compartment, vcnId, "10.0.7.0/24");
        Map<String, Object> details = createDetails("it-subnet-use");
        details.put("subnetId", subnetId);
        String id = given().contentType("application/json").body(details)
            .when().post("/20220315/redisClusters")
            .then().statusCode(200).extract().path("id");

        given().when().delete("/20160918/subnets/" + subnetId)
            .then().statusCode(409);

        given().when().delete("/20220315/redisClusters/" + id).then().statusCode(202);
        given().when().delete("/20160918/subnets/" + subnetId).then().statusCode(204);
    }
}
