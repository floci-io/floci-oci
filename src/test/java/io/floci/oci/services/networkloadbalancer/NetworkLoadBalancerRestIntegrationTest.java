package io.floci.oci.services.networkloadbalancer;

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
import static org.hamcrest.Matchers.aMapWithSize;
import static org.hamcrest.Matchers.anEmptyMap;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class NetworkLoadBalancerRestIntegrationTest {

    private static final String API = "/20200501";
    private static final String NLBS = API + "/networkLoadBalancers";
    private static final String PHOENIX = "network-load-balancer-api.us-phoenix-1.oci.oraclecloud.com";
    private static final String TENANCY = "ocid1.tenancy.oc1..flocitesttenancy00000000000000000000000000000000000000000";

    private static String compartment;
    private static TestNetworks.Network network;

    @BeforeEach
    void createNetwork() {
        if (compartment == null) {
            compartment = TestCompartments.create("itnlb");
            network = TestNetworks.create(compartment);
        }
    }

    private static Map<String, Object> details(String displayName) {
        return new HashMap<>(Map.of("compartmentId", compartment, "displayName", displayName, "subnetId",
                network.subnetId()));
    }

    private static Response post(Map<String, Object> details) {
        return given().contentType("application/json").body(details).when().post(NLBS);
    }

    private static String create(String displayName) {
        return post(details(displayName)).then().statusCode(201).extract().path("id");
    }

    /** Sends a change and returns the type of its work request. */
    private static String mutate(String method, String path, Map<String, Object> body) {
        Response response = given().contentType("application/json").body(body)
            .when().request(method, NLBS + "/" + path)
            .then().statusCode(202).header("opc-work-request-id", notNullValue()).extract().response();
        assertEquals("", response.asString());
        return given().when().get(API + "/workRequests/" + response.header("opc-work-request-id"))
            .then().statusCode(200).body("status", equalTo("SUCCEEDED")).extract().path("operationType");
    }

    private static void createBackendSet(String id, String name) {
        assertEquals("CREATE_BACKENDSET", mutate("POST", id + "/backendSets", Map.of("name", name, "policy",
                "FIVE_TUPLE", "healthChecker", Map.of("protocol", "TCP", "port", 22))));
    }

    @Test
    void createAnswersWithTheResourceAndAWorkRequest() {
        Map<String, Object> details = details("it-create");
        details.put("networkSecurityGroupIds", List.of(network.nsgId()));
        details.put("freeformTags", Map.of("env", "test"));
        details.put("backendSets", Map.of("web", Map.of("policy", "TWO_TUPLE", "healthChecker",
                Map.of("protocol", "HTTP", "urlPath", "/live"),
                "backends", List.of(Map.of("ipAddress", "10.0.0.3", "port", 8080)))));
        details.put("listeners", Map.of("http", Map.of("name", "http", "defaultBackendSetName", "web", "port", 80,
                "protocol", "TCP")));

        Response created = post(details)
            .then()
                .statusCode(201)
                .header("opc-request-id", notNullValue())
                .header("etag", notNullValue())
                .header("opc-work-request-id", startsWith("ocid1."))
                .body("id", startsWith("ocid1.networkloadbalancer.oc1.iad."))
                .body("lifecycleState", equalTo("ACTIVE"))
                .body("compartmentId", equalTo(compartment))
                .body("subnetId", equalTo(network.subnetId()))
                .body("networkSecurityGroupIds", contains(network.nsgId()))
                .body("freeformTags.env", equalTo("test"))
                .body("isPrivate", equalTo(true))
                .body("nlbIpVersion", equalTo("IPV4"))
                .body("ipAddresses[0].isPublic", equalTo(false))
                .body("backendSets.web.backends[0].name", equalTo("10.0.0.3:8080"))
                .body("backendSets.web.healthChecker.urlPath", equalTo("/live"))
                .body("listeners.http.defaultBackendSetName", equalTo("web"))
                .body("listeners.http.hostPort", nullValue())
                .extract().response();
        String id = created.path("id");

        given().when().get(API + "/workRequests/" + created.header("opc-work-request-id"))
            .then()
                .statusCode(200)
                .body("operationType", equalTo("CREATE_NETWORK_LOAD_BALANCER"))
                .body("status", equalTo("SUCCEEDED"))
                .body("percentComplete", equalTo(100.0f))
                .body("compartmentId", equalTo(compartment))
                .body("resources[0].entityType", equalTo("networkloadbalancer"))
                .body("resources[0].actionType", equalTo("CREATED"))
                .body("resources[0].identifier", equalTo(id));
        given().when().get(API + "/workRequests/" + created.header("opc-work-request-id") + "/errors")
            .then().statusCode(200).body("items", empty());
        given().when().get(NLBS + "/" + id)
            .then().statusCode(200).header("etag", equalTo(created.header("etag"))).body("id", equalTo(id));
    }

    @Test
    void everyPartCanBeCreatedReadChangedAndDeleted() {
        String id = create("it-parts");
        createBackendSet(id, "web");
        String set = id + "/backendSets/web";
        assertEquals("CREATE_BACKEND", mutate("POST", set + "/backends", Map.of("ipAddress", "10.0.0.3",
                "port", 8080)));
        assertEquals("CREATE_LISTENER", mutate("POST", id + "/listeners", Map.of("name", "tcp",
                "defaultBackendSetName", "web", "port", 80, "protocol", "TCP")));

        given().urlEncodingEnabled(false).when().get(NLBS + "/" + set + "/backends/10.0.0.3%3A8080")
            .then().statusCode(200).header("etag", notNullValue()).body("port", equalTo(8080))
                .body("weight", equalTo(1)).body("isDrain", equalTo(false));
        given().when().get(NLBS + "/" + set + "/healthChecker")
            .then().statusCode(200).header("etag", notNullValue()).body("port", equalTo(22));
        given().when().get(NLBS + "/" + id + "/listeners/tcp")
            .then().statusCode(200).header("etag", notNullValue()).body("tcpIdleTimeout", equalTo(360));
        given().when().delete(NLBS + "/" + set).then().statusCode(409).body("code", equalTo("Conflict"));

        assertEquals("UPDATE_BACKEND", mutate("PUT", set + "/backends/10.0.0.3:8080", Map.of("weight", 9)));
        assertEquals("UPDATE_HEALTH_CHECKER", mutate("PUT", set + "/healthChecker", Map.of("port", 23)));
        assertEquals("UPDATE_BACKENDSET", mutate("PUT", set, Map.of("policy", "THREE_TUPLE")));
        assertEquals("UPDATE_LISTENER", mutate("PUT", id + "/listeners/tcp", Map.of("port", 81)));
        given().when().get(NLBS + "/" + id)
            .then()
                .statusCode(200)
                .body("backendSets.web.policy", equalTo("THREE_TUPLE"))
                .body("backendSets.web.backends[0].weight", equalTo(9))
                .body("backendSets.web.healthChecker.port", equalTo(23))
                .body("listeners.tcp.port", equalTo(81));

        assertEquals("DELETE_LISTENER", mutate("DELETE", id + "/listeners/tcp", Map.of()));
        assertEquals("DELETE_BACKEND", mutate("DELETE", set + "/backends/10.0.0.3:8080", Map.of()));
        assertEquals("DELETE_BACKENDSET", mutate("DELETE", set, Map.of()));
        given().when().get(NLBS + "/" + id)
            .then().statusCode(200).body("backendSets", anEmptyMap()).body("listeners", anEmptyMap());
        for (String gone : List.of("/listeners/tcp", "/backendSets/web", "/backendSets/web/backends",
                "/backendSets/web/health")) {
            given().when().get(NLBS + "/" + id + gone)
                .then().statusCode(404).body("code", equalTo("NotAuthorizedOrNotFound"));
        }
    }

    @Test
    void listenerChangesAndBackendSetHealthAnswerTheEtag() {
        String id = create("it-listener-etag");
        createBackendSet(id, "web");

        String created = given().contentType("application/json").body(Map.of("name", "tcp",
                        "defaultBackendSetName", "web", "port", 80, "protocol", "TCP"))
            .when().post(NLBS + "/" + id + "/listeners")
            .then().statusCode(202).header("opc-work-request-id", notNullValue()).extract().header("etag");
        given().when().get(NLBS + "/" + id + "/listeners/tcp").then().statusCode(200).header("etag", equalTo(created));
        given().when().get(NLBS + "/" + id + "/backendSets/web/health")
            .then().statusCode(200).header("etag", equalTo(created));

        String deleted = given().header("if-match", created).when().delete(NLBS + "/" + id + "/listeners/tcp")
            .then().statusCode(202).header("opc-work-request-id", notNullValue()).extract().header("etag");
        given().when().get(NLBS + "/" + id).then().statusCode(200).header("etag", equalTo(deleted));
    }

    @Test
    void listsAreItemCollectionsInPages() {
        String id = create("it-pages");
        for (String name : List.of("b", "c", "a")) {
            createBackendSet(id, name);
        }
        String path = NLBS + "/" + id + "/backendSets";

        given().when().get(path).then().statusCode(200).body("$", aMapWithSize(1))
            .body("items.name", contains("b", "c", "a"));
        given().queryParam("sortBy", "displayName").queryParam("sortOrder", "DESC").when().get(path)
            .then().statusCode(200).body("items.name", contains("c", "b", "a"));
        String next = given().queryParam("limit", 2).when().get(path)
            .then().statusCode(200).body("items.name", contains("b", "c")).extract().header("opc-next-page");
        given().queryParam("limit", 2).queryParam("page", next).when().get(path)
            .then().statusCode(200).body("items.name", contains("a")).header("opc-next-page", nullValue());
        given().queryParam("sortBy", "size").when().get(path)
            .then().statusCode(400).body("code", equalTo("InvalidParameter"));
        given().queryParam("compartmentId", compartment).queryParam("displayName", "it-pages").when().get(NLBS)
            .then().statusCode(200).body("items.id", contains(id));
        given().when().get(API + "/networkLoadBalancersPolicies")
            .then().statusCode(200).body("items", contains("TWO_TUPLE", "THREE_TUPLE", "FIVE_TUPLE"));
        given().when().get(API + "/networkLoadBalancersProtocols")
            .then().statusCode(200).body("items", contains("ANY", "TCP", "UDP", "TCP_AND_UDP", "L3IP"));
    }

    @Test
    void healthIsReportedAtEveryLevel() {
        String id = create("it-health");
        createBackendSet(id, "web");
        mutate("POST", id + "/backendSets/web/backends", Map.of("name", "a", "ipAddress", "10.0.0.3", "port", 80));

        given().when().get(NLBS + "/" + id + "/health")
            .then().statusCode(200).body("status", equalTo("UNKNOWN")).body("totalBackendSetCount", equalTo(1))
                .body("unknownStateBackendSetNames", contains("web"));
        given().when().get(NLBS + "/" + id + "/backendSets/web/health")
            .then().statusCode(200).body("totalBackendCount", equalTo(1))
                .body("unknownStateBackendNames", contains("a"));
        given().when().get(NLBS + "/" + id + "/backendSets/web/backends/a/health")
            .then().statusCode(200).body("healthCheckResults", empty());
        given().when().get(NLBS + "/" + id + "/backendSets/web/backends/a/operationalStatus")
            .then().statusCode(200).body("status", equalTo("UNKNOWN"));
        given().queryParam("compartmentId", compartment).when().get(NLBS + "/health")
            .then().statusCode(200).body("items.networkLoadBalancerId", hasItem(id));
    }

    @Test
    void whatIsMissingOrUnknownIsRefused() {
        given().when().get(NLBS).then().statusCode(400).body("code", equalTo("MissingParameter"));
        given().queryParam("compartmentId", "ocid1.compartment.oc1..missing").when().get(NLBS)
            .then().statusCode(404).body("code", equalTo("NotAuthorizedOrNotFound"));
        given().when().get(NLBS + "/ocid1.networkloadbalancer.oc1.iad.missing")
            .then().statusCode(404).body("code", equalTo("NotAuthorizedOrNotFound"));
        given().when().get(API + "/workRequests/ocid1.networkloadbalancerworkrequest.oc1.iad.missing")
            .then().statusCode(404);
        for (Map.Entry<String, Object> unknown : Map.<String, Object>of("subnetId", "ocid1.subnet.oc1.iad.missing",
                "networkSecurityGroupIds", List.of("ocid1.networksecuritygroup.oc1.iad.missing")).entrySet()) {
            Map<String, Object> details = details("it-unknown");
            details.put(unknown.getKey(), unknown.getValue());
            post(details).then().statusCode(400).body("code", equalTo("RelatedResourceNotAuthorizedOrNotFound"));
        }
        Map<String, Object> reserved = details("it-reserved");
        reserved.put("reservedIps", List.of(Map.of("id", "ocid1.publicip.oc1.iad.x")));
        post(reserved).then().statusCode(501).body("code", equalTo("MethodNotImplemented"))
            .body("message", containsString("reservedIps"));
        String id = create("it-etag");
        given().header("if-match", "stale").when().delete(NLBS + "/" + id)
            .then().statusCode(412).body("code", equalTo("NoEtagMatch"));
    }

    @Test
    void itsSubnetNsgAndCompartmentCannotBeDeletedWhileItLives() {
        String home = TestCompartments.create("itnlbinuse");
        TestNetworks.Network used = TestNetworks.create(home);
        Map<String, Object> details = details("it-in-use");
        details.put("compartmentId", home);
        details.put("subnetId", used.subnetId());
        String id = post(details).then().statusCode(201).extract().path("id");
        assertEquals("UPDATE_NSGS", mutate("PUT", id + "/networkSecurityGroups",
                Map.of("networkSecurityGroupIds", List.of(used.nsgId()))));

        given().when().delete("/20160918/subnets/" + used.subnetId()).then().statusCode(409);
        given().when().delete("/20160918/networkSecurityGroups/" + used.nsgId()).then().statusCode(409);

        assertEquals("DELETE_NETWORK_LOAD_BALANCER", mutate("DELETE", id, Map.of()));
        given().when().get(NLBS + "/" + id).then().statusCode(200).body("lifecycleState", equalTo("DELETED"));
        given().when().delete("/20160918/networkSecurityGroups/" + used.nsgId()).then().statusCode(204);
        given().when().delete("/20160918/subnets/" + used.subnetId()).then().statusCode(204);
    }

    @Test
    void itIsListedOnlyInItsCompartmentAndRegion() {
        TestRegions.subscribe(TENANCY, "PHX");
        String id = create("it-isolated");
        String other = TestCompartments.create("itnlbother");

        given().queryParam("compartmentId", other).when().get(NLBS).then().statusCode(200).body("items", empty());
        given().header("Host", PHOENIX).queryParam("compartmentId", compartment).when().get(NLBS)
            .then().statusCode(200).body("items.id", not(hasItem(id)));
        given().header("Host", PHOENIX).when().get(NLBS + "/" + id).then().statusCode(404);
        given().header("Host", PHOENIX).when().delete(NLBS + "/" + id).then().statusCode(404);

        assertEquals("CHANGE_COMPARTMENT", mutate("POST", id + "/actions/changeCompartment",
                Map.of("compartmentId", other)));
        given().queryParam("compartmentId", other).when().get(NLBS)
            .then().statusCode(200).body("items.id", contains(id));
        given().queryParam("compartmentId", compartment).when().get(NLBS)
            .then().statusCode(200).body("items.id", not(hasItem(id)));
    }

    @Test
    void aTargetHasToBeAnInstanceOrPrivateIpOfTheRegion() {
        String imageId = given().queryParam("compartmentId", compartment)
            .when().get("/20160918/images").then().statusCode(200).extract().path("[0].id");
        String instanceId = given().contentType("application/json").body(Map.of("compartmentId", compartment,
                    "availabilityDomain", "Floc:US-ASHBURN-AD-1", "shape", "VM.Standard.E4.Flex",
                    "sourceDetails", Map.of("sourceType", "image", "imageId", imageId),
                    "createVnicDetails", Map.of("subnetId", network.subnetId())))
            .when().post("/20160918/instances").then().statusCode(200).extract().path("id");
        String vnicId = given().queryParam("compartmentId", compartment).queryParam("instanceId", instanceId)
            .when().get("/20160918/vnicAttachments").then().statusCode(200).extract().path("[0].vnicId");
        String privateIpId = given().queryParam("vnicId", vnicId)
            .when().get("/20160918/privateIps").then().statusCode(200).extract().path("[0].id");
        String id = create("it-target");
        createBackendSet(id, "web");
        String backends = id + "/backendSets/web/backends";

        mutate("POST", backends, Map.of("targetId", instanceId, "port", 80));
        mutate("POST", backends, Map.of("targetId", privateIpId, "port", 80));
        given().when().get(NLBS + "/" + backends)
            .then().statusCode(200).body("items.targetId", contains(instanceId, privateIpId))
                .body("items.name", contains(instanceId + ":80", privateIpId + ":80"));

        given().when().delete("/20160918/instances/" + instanceId).then().statusCode(204);
        for (String unknown : List.of(instanceId, vnicId, "ocid1.instance.oc1.iad.missing",
                "ocid1.privateip.oc1.iad.missing", "web")) {
            given().contentType("application/json").body(Map.of("name", "x", "targetId", unknown, "port", 81))
                .when().post(NLBS + "/" + backends)
                .then().statusCode(400).body("code", equalTo("RelatedResourceNotAuthorizedOrNotFound"));
        }
        given().when().get(NLBS + "/" + backends).then().statusCode(200).body("items", hasSize(2));
    }
}
