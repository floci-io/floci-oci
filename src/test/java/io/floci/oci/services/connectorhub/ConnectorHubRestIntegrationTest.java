package io.floci.oci.services.connectorhub;

import io.floci.core.json.CoreJackson;
import io.floci.oci.testing.TestCompartments;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class ConnectorHubRestIntegrationTest {

    private static final String CONNECTORS = "/20200909/serviceConnectors";

    private static String compartment;

    @BeforeEach
    void createTestCompartment() {
        if (compartment == null) {
            compartment = TestCompartments.create("itsch");
        }
    }

    private static Map<String, Object> details(Object source, Object target) {
        Map<String, Object> details = new HashMap<>();
        details.put("compartmentId", compartment);
        details.put("displayName", "it-connector-" + System.nanoTime());
        details.put("source", source);
        details.put("target", target);
        return details;
    }

    private static ValidatableResponse post(String path, Object body) {
        return given().contentType("application/json").body(body).when().post(path).then();
    }

    /** What an accepted change did, read from its work request the way Terraform does. */
    private static String finished(ValidatableResponse response, String operation, String action) {
        String workRequestId = response.statusCode(202)
                .header("opc-request-id", notNullValue())
                .body(emptyString())
                .extract().header("opc-work-request-id");
        return given().when().get("/20200909/workRequests/" + workRequestId)
            .then().statusCode(200)
                .body("operationType", equalTo(operation))
                .body("status", equalTo("SUCCEEDED"))
                .body("timeFinished", notNullValue())
                .body("resources[0].entityType", equalTo("serviceConnector"))
                .body("resources[0].actionType", equalTo(action))
                .extract().path("resources[0].identifier");
    }

    private static String create(Object source, Object target) {
        return finished(post(CONNECTORS, details(source, target)), "CREATE_SERVICE_CONNECTOR", "CREATED");
    }

    private static String stream() {
        return post("/20180418/streams", Map.of("name", "it-sch-" + System.nanoTime(), "partitions", 1,
                "compartmentId", compartment)).statusCode(200).extract().path("id");
    }

    private static void publish(String streamId, String key, String value) {
        post("/20180418/streams/" + streamId + "/messages", Map.of("messages", List.of(Map.of(
                "key", base64(key), "value", base64(value))))).statusCode(200);
    }

    private static List<Map<String, Object>> messages(String streamId) {
        String cursor = post("/20180418/streams/" + streamId + "/cursors",
                Map.of("partition", "0", "type", "TRIM_HORIZON")).statusCode(200).extract().path("value");
        return given().queryParam("cursor", cursor).when().get("/20180418/streams/" + streamId + "/messages")
            .then().statusCode(200).extract().jsonPath().getList("$");
    }

    private static String base64(String text) {
        return Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }

    private static Map<String, Object> streaming(String streamId) {
        return Map.of("kind", "streaming", "streamId", streamId);
    }

    @Test
    void connectorLifecycle() {
        String streamId = stream();
        String id = create(streaming(streamId), Map.of("kind", "streaming", "streamId", streamId));

        String etag = given().when().get(CONNECTORS + "/" + id)
            .then().statusCode(200)
                .body("id", startsWith("ocid1.serviceconnector.oc1."))
                .body("compartmentId", equalTo(compartment))
                .body("lifecycleState", equalTo("ACTIVE"))
                .body("source.kind", equalTo("streaming"))
                .body("source.streamId", equalTo(streamId))
                .body("tasks", empty())
                .body("target.kind", equalTo("streaming"))
                .body("$", not(hasKey("generation")))
                .body("$", not(hasKey("positions")))
                .extract().header("etag");

        given().queryParam("compartmentId", compartment)
            .when().get(CONNECTORS)
            .then().statusCode(200)
                .body("items.find { it.id == '" + id + "' }.lifecycleState", equalTo("ACTIVE"))
                .body("items.find { it.id == '" + id + "' }.source", nullValue());
        given().when().get(CONNECTORS).then().statusCode(400).body("code", equalTo("MissingParameter"));

        finished(given().contentType("application/json").when().post(CONNECTORS + "/" + id + "/actions/deactivate")
                .then(), "DEACTIVATE_SERVICE_CONNECTOR", "UPDATED");
        given().when().get(CONNECTORS + "/" + id).then().body("lifecycleState", equalTo("INACTIVE"));
        given().header("if-match", etag).contentType("application/json").body(Map.of("displayName", "stale"))
            .when().put(CONNECTORS + "/" + id)
            .then().statusCode(412).body("code", equalTo("NoEtagMatch"));
        finished(given().contentType("application/json").body(Map.of("displayName", "renamed"))
                .when().put(CONNECTORS + "/" + id).then(), "UPDATE_SERVICE_CONNECTOR", "UPDATED");

        String other = TestCompartments.create("itsch-other");
        finished(post(CONNECTORS + "/" + id + "/actions/changeCompartment", Map.of("compartmentId", other)),
                "UPDATE_SERVICE_CONNECTOR", "UPDATED");
        String refused = given().when().delete("/20160918/compartments/" + other)
            .then().statusCode(202).extract().header("opc-work-request-id");
        given().when().get("/20160918/workRequests/" + refused + "/errors")
            .then().statusCode(200).body("[0].message", containsString("connector " + id));

        finished(given().when().delete(CONNECTORS + "/" + id).then(), "DELETE_SERVICE_CONNECTOR", "DELETED");
        given().when().get(CONNECTORS + "/" + id)
            .then().statusCode(200)
                .body("displayName", equalTo("renamed"))
                .body("lifecycleState", equalTo("DELETED"));
        given().when().get(CONNECTORS + "/ocid1.serviceconnector.oc1.iad.missing")
            .then().statusCode(404).body("code", equalTo("NotAuthorizedOrNotFound"));
    }

    @Test
    void aStreamIsArchivedToABucket() throws IOException {
        String namespace = given().when().get("/n").then().statusCode(200).extract().asString().replace("\"", "");
        String bucket = "it-sch-" + System.nanoTime();
        post("/n/" + namespace + "/b", Map.of("compartmentId", compartment, "name", bucket)).statusCode(200);
        String streamId = stream();
        publish(streamId, "k1", "first");
        publish(streamId, "k2", "second");

        String id = create(Map.of("kind", "streaming", "streamId", streamId, "cursor", Map.of("kind", "TRIM_HORIZON")),
                Map.of("kind", "objectStorage", "bucketName", bucket, "objectNamePrefix", "orders"));

        String objects = "/n/" + namespace + "/b/" + bucket + "/o";
        List<String> names = await().atMost(Duration.ofSeconds(20)).until(() ->
                given().when().get(objects).then().statusCode(200).extract().jsonPath().getList("objects.name"),
                hasSize(1));
        assertThat(names.getFirst(), matchesPattern("orders/" + id + "/\\d{8}T\\d{6}Z_\\d{8}T\\d{6}Z\\.0\\.data\\.gz"));
        byte[] content = given().when().get(objects + "/" + names.getFirst()).then().statusCode(200)
                .extract().asByteArray();
        List<JsonNode> lines = new String(new GZIPInputStream(new ByteArrayInputStream(content)).readAllBytes(),
                StandardCharsets.UTF_8).lines().map(line -> CoreJackson.jsonMapper().readTree(line)).toList();
        assertEquals(List.of(base64("first"), base64("second")),
                lines.stream().map(line -> line.get("value").asString()).toList());
        assertEquals(base64("k1"), lines.getFirst().get("key").asString());
        assertEquals("0", lines.getFirst().get("partition").asString());
    }

    @Test
    void filteredLogEntriesReachAStream() {
        String groupId = given().when().get("/20200531/workRequests/" + post("/20200531/logGroups",
                Map.of("compartmentId", compartment, "displayName", "it-sch-" + System.nanoTime())).statusCode(202)
                .extract().header("opc-work-request-id")).then().extract().path("resources[0].identifier");
        String logId = given().when().get("/20200531/workRequests/" + post("/20200531/logGroups/" + groupId + "/logs",
                Map.of("displayName", "app", "logType", "CUSTOM")).statusCode(202)
                .extract().header("opc-work-request-id")).then().extract().path("resources[0].identifier");
        String streamId = stream();
        Map<String, Object> details = details(Map.of("kind", "logging", "logSources", List.of(Map.of(
                        "compartmentId", compartment, "logGroupId", groupId, "logId", logId))),
                streaming(streamId));
        details.put("tasks", List.of(Map.of("kind", "logRule", "condition", "data.level = 'ERROR'")));
        finished(post(CONNECTORS, details), "CREATE_SERVICE_CONNECTOR", "CREATED");

        post("/20200831/logs/" + logId + "/actions/push", Map.of("specversion", "1.0", "logEntryBatches",
                List.of(Map.of("source", "web-1", "type", "app", "defaultlogentrytime", Instant.now().toString(),
                        "entries", List.of(Map.of("id", "1", "data", "{\"level\":\"INFO\"}"),
                                Map.of("id", "2", "data", "{\"level\":\"ERROR\"}")))))).statusCode(200);

        List<Map<String, Object>> messages = await().atMost(Duration.ofSeconds(20))
                .until(() -> messages(streamId), hasSize(1));
        JsonNode entry = CoreJackson.jsonMapper().readTree(
                Base64.getDecoder().decode((String) messages.getFirst().get("value")));
        assertEquals("2", entry.get("id").asString());
        assertEquals(logId, entry.get("oracle").get("logid").asString());
    }

    @Test
    void aMissingFunctionDoesNotFailTheCreate() {
        String streamId = stream();
        String id = create(streaming(streamId), Map.of("kind", "functions", "functionId", "ocid1.fnfunc.oc1.iad.missing",
                "batchSizeInNum", 10, "batchTimeInSec", 5));

        given().when().get(CONNECTORS + "/" + id)
            .then().statusCode(200)
                .body("target.batchSizeInNum", equalTo(10))
                .body("target.batchTimeInSec", equalTo(5))
                .body("lifecycleState", equalTo("ACTIVE"));
    }

    @Test
    void whatIsNotEmulatedIsRefused() {
        post(CONNECTORS, details(streaming(stream()), Map.of("kind", "notifications", "topicId", "t")))
                .statusCode(501).body("code", equalTo("MethodNotImplemented"));
        Map<String, Object> elsewhere = details(streaming("s"), streaming("t"));
        elsewhere.put("compartmentId", "ocid1.compartment.oc1..missing");
        post(CONNECTORS, elsewhere).statusCode(400)
                .body("code", equalTo("RelatedResourceNotAuthorizedOrNotFound"));
    }
}
