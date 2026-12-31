package io.floci.oci.services.events;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.hasSize;

/** One rule on everything in a compartment, so each service that produces events is seen to reach a stream. */
@QuarkusTest
class EventProducersRestIntegrationTest {

    private String compartment;
    private String streamId;

    @BeforeEach
    void setUp() {
        String name = "itproducers" + System.nanoTime();
        compartment = post("/20160918/compartments", Map.of("name", name, "description", "events",
                "compartmentId", "ocid1.tenancy.oc1..flocilocaltenancy0000000000000000000000000000000000000000"))
                .getString("id");
        streamId = post("/20180418/streams", Map.of("name", name, "partitions", 1, "compartmentId", compartment))
                .getString("id");
        post("/20181201/rules", Map.of("compartmentId", compartment, "displayName", name, "isEnabled", true,
                "condition", "{}", "actions", Map.of("actions", List.of(Map.of("actionType", "OSS",
                        "isEnabled", true, "streamId", streamId)))));
    }

    @Test
    void networking() {
        String vcn = post("/20160918/vcns", Map.of("compartmentId", compartment, "cidrBlock", "10.0.0.0/16"))
                .getString("id");
        given().when().delete("/20160918/vcns/" + vcn).then().statusCode(204);

        assertDelivered("virtualnetwork.createvcn", "virtualnetwork.deletevcn");
    }

    @Test
    void identity() {
        String policy = post("/20160918/policies", Map.of("compartmentId", compartment, "name",
                "itproducers" + System.nanoTime(), "description", "events",
                "statements", List.of("Allow group Administrators to manage all-resources in tenancy")))
                .getString("id");
        given().when().delete("/20160918/policies/" + policy).then().statusCode(204);

        assertDelivered("identityControlPlane.CreatePolicy", "identityControlPlane.DeletePolicy");
    }

    private static JsonPath post(String path, Map<String, Object> body) {
        return given().contentType("application/json").body(body).when().post(path)
                .then().statusCode(200).extract().jsonPath();
    }

    private void assertDelivered(String... types) {
        String cursor = post("/20180418/streams/" + streamId + "/cursors",
                Map.of("partition", "0", "type", "TRIM_HORIZON")).getString("value");
        List<String> values = await().atMost(Duration.ofSeconds(10)).until(
                () -> given().queryParam("cursor", cursor)
                        .when().get("/20180418/streams/" + streamId + "/messages")
                        .then().statusCode(200).extract().path("value"),
                hasSize(types.length));
        assertThat(values.stream()
                .map(value -> JsonPath.from(new String(Base64.getDecoder().decode(value), StandardCharsets.UTF_8))
                        .getString("eventType").replace("com.oraclecloud.", ""))
                .toList(), containsInAnyOrder(types));
    }
}
