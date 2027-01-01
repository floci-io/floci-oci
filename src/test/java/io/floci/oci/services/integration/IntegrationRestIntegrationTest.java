package io.floci.oci.services.integration;

import io.floci.oci.testing.TestCompartments;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class IntegrationRestIntegrationTest {

    private static final String API = "/20190131";
    private static final String INSTANCES = API + "/integrationInstances";
    private static final String UNKNOWN = "ocid1.integrationinstance.oc1.iad.unknown";
    private static final String UNKNOWN_COMPARTMENT = "ocid1.compartment.oc1..unknown";

    /** One of its own for each test, so lists only show what the test created. */
    private String compartment;

    @BeforeEach
    void createCompartment() {
        compartment = TestCompartments.create("itintegration");
    }

    private Map<String, Object> details(String displayName) {
        Map<String, Object> details = new HashMap<>();
        details.put("displayName", displayName);
        details.put("compartmentId", compartment);
        details.put("integrationInstanceType", "ENTERPRISEX");
        details.put("isByol", false);
        details.put("messagePacks", 1);
        details.put("domainId", "ocid1.domain.oc1..itintegration");
        return details;
    }

    /** Creates an instance the way Terraform does: its identifier comes from the work request. */
    private static String create(Map<String, Object> details) {
        String workRequestId = accepted(given().contentType("application/json").body(details)
                .when().post(INSTANCES));
        return given().when().get(API + "/workRequests/" + workRequestId)
            .then().statusCode(200).extract().path("resources[0].identifier");
    }

    /** Checks a 202 with no body and returns its work request. */
    private static String accepted(Response response) {
        response.then()
            .statusCode(202)
            .header("opc-request-id", notNullValue())
            .header("opc-work-request-id", notNullValue())
            .header("etag", nullValue());
        assertEquals("", response.body().asString());
        return response.header("opc-work-request-id");
    }

    private static Response action(String id, String action, Map<String, Object> body) {
        return given().contentType("application/json").body(body).when().post(INSTANCES + "/" + id + "/actions/" + action);
    }

    private static void assertWorkRequest(String workRequestId, String operationType, String action, String id) {
        given().when().get(API + "/workRequests/" + workRequestId)
            .then()
                .statusCode(200)
                .body("id", equalTo(workRequestId))
                .body("operationType", equalTo(operationType))
                .body("status", equalTo("SUCCEEDED"))
                .body("percentComplete", equalTo(100.0f))
                .body("timeFinished", notNullValue())
                .body("$", not(hasKey("errors")))
                .body("resources", hasSize(1))
                .body("resources[0].entityType", equalTo("integrationInstance"))
                .body("resources[0].actionType", equalTo(action))
                .body("resources[0].identifier", equalTo(id))
                .body("resources[0].entityUri", equalTo("/integrationInstances/" + id));
    }

    @Test
    void anInstanceIsFoundThroughItsWorkRequestAndReadBack() {
        Map<String, Object> details = details("it-create");
        details.put("freeformTags", Map.of("team", "apps"));
        String workRequestId = accepted(given().contentType("application/json").body(details)
                .when().post(INSTANCES));
        String id = given().when().get(API + "/workRequests/" + workRequestId)
            .then().extract().path("resources[0].identifier");
        assertWorkRequest(workRequestId, "CREATE_INTEGRATION_INSTANCE", "CREATED", id);

        given().when().get(INSTANCES + "/" + id)
            .then()
                .statusCode(200)
                .header("etag", notNullValue())
                .body("id", equalTo(id))
                .body("displayName", equalTo("it-create"))
                .body("compartmentId", equalTo(compartment))
                .body("integrationInstanceType", equalTo("ENTERPRISEX"))
                .body("isByol", equalTo(false))
                .body("messagePacks", equalTo(1))
                .body("instanceUrl", startsWith("https://it-create-"))
                .body("instanceDesignTimeUrl", startsWith("https://design."))
                .body("lifecycleState", equalTo("ACTIVE"))
                .body("shape", equalTo("PRODUCTION"))
                .body("consumptionModel", equalTo("UCM"))
                .body("isFileServerEnabled", equalTo(false))
                .body("isVisualBuilderEnabled", equalTo(false))
                .body("lifecycleDetails", equalTo("ACTIVE"))
                .body("$", hasKey("stateMessage"))
                .body("stateMessage", nullValue())
                .body("dataRetentionPeriod", equalTo("MONTHS_1"))
                .body("timeCreated", notNullValue())
                .body("timeUpdated", notNullValue())
                .body("freeformTags.team", equalTo("apps"))
                .body("definedTags", anEmptyMap())
                .body("securityAttributes", anEmptyMap())
                .body("idcsInfo.keySet()", containsInAnyOrder("idcsAppLocationUrl", "idcsAppDisplayName", "idcsAppId",
                        "idcsAppName", "instancePrimaryAudienceUrl"))
                .body("$", allOf(not(hasKey("customEndpoint")), not(hasKey("alternateCustomEndpoints")),
                        not(hasKey("networkEndpointDetails")), not(hasKey("etag"))));
    }

    @Test
    void listsAreBareArraysOfSummariesInPages() {
        create(details("it-a"));
        create(details("it-b"));

        Response first = given().queryParam("compartmentId", compartment).queryParam("limit", 1)
                .queryParam("sortBy", "DISPLAYNAME").when().get(INSTANCES);
        first.then()
            .statusCode(200)
            .header("opc-next-page", notNullValue())
            .body("$", hasSize(1))
            .body("[0].displayName", equalTo("it-a"))
            .body("[0].lifecycleDetails", equalTo("ACTIVE"))
            .body("[0]", allOf(not(hasKey("idcsInfo")), not(hasKey("freeformTags")), not(hasKey("definedTags"))));
        given().queryParam("compartmentId", compartment).queryParam("limit", 1)
            .queryParam("sortBy", "DISPLAYNAME").queryParam("page", first.header("opc-next-page"))
            .when().get(INSTANCES)
            .then()
                .statusCode(200)
                .header("opc-next-page", nullValue())
                .body("displayName", contains("it-b"));
        given().queryParam("compartmentId", compartment).queryParam("displayName", "it-b")
            .queryParam("lifecycleState", "ACTIVE").queryParam("sortOrder", "ASC")
            .when().get(INSTANCES)
            .then().statusCode(200).body("displayName", contains("it-b"));
        given().queryParam("compartmentId", compartment).queryParam("lifecycleState", "NOPE").when().get(INSTANCES)
            .then().statusCode(400).body("code", equalTo("InvalidParameter"));
        given().queryParam("compartmentId", compartment).queryParam("sortBy", "NOPE").when().get(INSTANCES)
            .then().statusCode(404).body("code", equalTo("NotAuthorizedOrNotFound"));
        given().queryParam("compartmentId", compartment).queryParam("limit", 0).when().get(INSTANCES)
            .then().statusCode(404).body("code", equalTo("NotAuthorizedOrNotFound"));
    }

    @Test
    void listsNeedACompartmentThatExists() {
        for (String path : List.of("/integrationInstances", "/workRequests")) {
            given().when().get(API + path)
                .then().statusCode(400).body("code", equalTo("MissingParameter"));
            given().queryParam("compartmentId", UNKNOWN_COMPARTMENT).when().get(API + path)
                .then().statusCode(404).body("code", equalTo("NotAuthorizedOrNotFound"));
        }
    }

    @Test
    void aCreateInAnUnknownCompartmentIsRefused() {
        Map<String, Object> details = details("it-nowhere");
        details.put("compartmentId", UNKNOWN_COMPARTMENT);
        given().contentType("application/json").body(details).when().post(INSTANCES)
            .then().statusCode(404).body("code", equalTo("NotAuthorizedOrNotFound"));
        given().contentType("application/json").when().post(INSTANCES)
            .then().statusCode(400).body("code", equalTo("InvalidParameter"));
    }

    @Test
    void updateStopStartAndDeleteEachAnswerWithAWorkRequest() {
        String id = create(details("it-life"));
        String etag = given().when().get(INSTANCES + "/" + id).header("etag");
        given().contentType("application/json").header("if-match", "stale").body(Map.of("displayName", "x"))
            .when().put(INSTANCES + "/" + id)
            .then().statusCode(412).body("code", equalTo("NoEtagMatch"));

        assertWorkRequest(accepted(given().contentType("application/json").header("if-match", etag)
                .body(Map.of("displayName", "it-renamed")).when().put(INSTANCES + "/" + id)),
                "UPDATE_INTEGRATION_INSTANCE", "UPDATED", id);
        // The SDKs send start and stop without a body or a content type.
        assertWorkRequest(accepted(given().when().post(INSTANCES + "/" + id + "/actions/stop")),
                "STOP_INTEGRATION_INSTANCE", "UPDATED", id);
        given().when().get(INSTANCES + "/" + id)
            .then().body("lifecycleState", equalTo("INACTIVE")).body("displayName", equalTo("it-renamed"));
        given().when().post(INSTANCES + "/" + id + "/actions/stop")
            .then().statusCode(409).body("code", equalTo("Conflict"));
        assertWorkRequest(accepted(given().when().post(INSTANCES + "/" + id + "/actions/start")),
                "START_INTEGRATION_INSTANCE", "UPDATED", id);
        for (String action : List.of("start", "stop")) {
            given().header("if-match", "stale").when().post(INSTANCES + "/" + id + "/actions/" + action)
                .then().statusCode(412);
        }
        given().header("if-match", "stale").when().delete(INSTANCES + "/" + id)
            .then().statusCode(400).body("code", equalTo("RelatedResourceNotAuthorizedOrNotFound"));
        assertWorkRequest(accepted(given().when().delete(INSTANCES + "/" + id)),
                "DELETE_INTEGRATION_INSTANCE", "DELETED", id);
        given().when().get(INSTANCES + "/" + id)
            .then().statusCode(404).body("code", equalTo("NotAuthorizedOrNotFound"));
        given().when().delete(INSTANCES + "/" + id)
            .then().statusCode(404).body("code", equalTo("NotAuthorizedOrNotFound"));
    }

    @Test
    void actionsWithABodyChangeTheInstance() {
        String id = create(details("it-actions"));
        String target = TestCompartments.create("itintegrationtarget");

        accepted(action(id, "changeNetworkEndpoint", Map.of("networkEndpointDetails",
                Map.of("networkEndpointType", "PUBLIC", "allowlistedHttpIps", List.of("192.0.2.0/24")))));
        accepted(action(id, "extendDataRetention", Map.of("dataRetentionPeriod", "MONTHS_3")));
        accepted(action(id, "changeCompartment", Map.of("compartmentId", target)));

        given().when().get(INSTANCES + "/" + id)
            .then()
                .body("networkEndpointDetails.allowlistedHttpIps", contains("192.0.2.0/24"))
                .body("dataRetentionPeriod", equalTo("MONTHS_3"))
                .body("compartmentId", equalTo(target));
        action(id, "changeCompartment", Map.of("compartmentId", UNKNOWN_COMPARTMENT))
            .then().statusCode(404).body("code", equalTo("NotAuthorizedOrNotFound"));
        action(id, "changeCompartment", Map.of())
            .then().statusCode(400).body("code", equalTo("InvalidParameter"));
        for (String action : List.of("changeNetworkEndpoint", "extendDataRetention", "changeCompartment")) {
            given().contentType("application/json").header("if-match", "stale")
                .body(Map.of("compartmentId", target)).when().post(INSTANCES + "/" + id + "/actions/" + action)
                .then().statusCode(412);
        }
    }

    @Test
    void aCompartmentWithAnInstanceCannotBeDeleted() {
        String id = create(details("it-usage"));
        assertEquals("FAILED", deleteCompartment());
        accepted(given().when().delete(INSTANCES + "/" + id));
        assertEquals("SUCCEEDED", deleteCompartment());
    }

    /** Deletes the test's compartment and returns the status of the work request, where OCI reports the outcome. */
    private String deleteCompartment() {
        String workRequestId = given().when().delete("/20160918/compartments/" + compartment)
            .then().statusCode(202).extract().header("opc-work-request-id");
        return given().when().get("/20160918/workRequests/" + workRequestId)
            .then().statusCode(200).extract().path("status");
    }

    @ParameterizedTest
    @ValueSource(strings = {"addLogAnalyticsLogGroup", "removeLogAnalyticsLogGroup", "addOracleManagedCustomEndpoint",
            "removeOracleManagedCustomEndpoint", "changePrivateEndpointOutboundConnection", "convertInstance",
            "enableProcessAutomation", "disableProcessAutomation", "failover"})
    void otherActionsAre501OnAnInstanceThatExists(String action) {
        String id = create(details("it-501"));
        action(id, action, Map.of()).then().statusCode(501).body("code", equalTo("MethodNotImplemented"));
        given().when().post(INSTANCES + "/" + id + "/actions/" + action).then().statusCode(501);
        action(UNKNOWN, action, Map.of()).then().statusCode(404);
    }

    @Test
    void workRequestsAreListedForOneInstanceNewestFirst() {
        String id = create(details("it-wr"));
        create(details("it-wr-other"));
        String deleted = accepted(given().when().delete(INSTANCES + "/" + id));

        given().queryParam("compartmentId", compartment).when().get(API + "/workRequests")
            .then().statusCode(200).body("$", hasSize(3));
        given().queryParam("compartmentId", compartment).queryParam("integrationInstanceId", id)
            .when().get(API + "/workRequests")
            .then()
                .statusCode(200)
                .body("operationType", contains("DELETE_INTEGRATION_INSTANCE", "CREATE_INTEGRATION_INSTANCE"));
        given().queryParam("compartmentId", compartment).queryParam("limit", 2).when().get(API + "/workRequests")
            .then().header("opc-next-page", notNullValue()).body("$", hasSize(2));
        for (String part : List.of("errors", "logs")) {
            given().queryParam("compartmentId", compartment)
                .when().get(API + "/workRequests/" + deleted + "/" + part)
                .then().statusCode(200).body("$", empty());
            given().queryParam("compartmentId", UNKNOWN_COMPARTMENT)
                .when().get(API + "/workRequests/" + deleted + "/" + part)
                .then().statusCode(200).body("$", empty());
            given().when().get(API + "/workRequests/" + deleted + "/" + part)
                .then().statusCode(200).body("$", empty());
            given().queryParam("compartmentId", compartment)
                .when().get(API + "/workRequests/ocid1.coreservicesworkrequest.oc1..unknown/" + part)
                .then().statusCode(404);
        }
    }

    @Test
    void workRequestsOfOtherServicesAreNotServed() {
        String identityWorkRequest = given().when().delete("/20160918/compartments/" + compartment)
                .header("opc-work-request-id");
        given().when().get(API + "/workRequests/" + identityWorkRequest)
            .then().statusCode(404).body("code", equalTo("NotAuthorizedOrNotFound"));
    }

    @Test
    void aRetryTokenCreatesOneInstance() {
        Map<String, Object> details = details("it-retry");
        String token = "it-retry-" + System.nanoTime();
        String first = accepted(given().contentType("application/json").header("opc-retry-token", token)
                .body(details).when().post(INSTANCES));
        String second = accepted(given().contentType("application/json").header("opc-retry-token", token)
                .body(details).when().post(INSTANCES));
        assertEquals(first, second);
        given().queryParam("compartmentId", compartment).when().get(INSTANCES).then().body("$", hasSize(1));
    }
}
