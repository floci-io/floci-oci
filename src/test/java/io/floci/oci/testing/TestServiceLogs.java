package io.floci.oci.testing;

import io.restassured.specification.RequestSpecification;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;

/**
 * A {@code SERVICE} log over the REST API, and what a search finds in it.
 *
 * @param authorization the {@code Authorization} header of the tenancy the log is in, or null for the default one
 */
public record TestServiceLogs(String authorization, String compartment, String logGroupId, String logId) {

    public static TestServiceLogs create(String compartment, String service, String category, String resource) {
        return create(null, compartment, service, category, resource);
    }

    public static TestServiceLogs create(String authorization, String compartment, String service, String category,
                                         String resource) {
        String group = created(authorization, request(authorization).contentType("application/json")
                .body(Map.of("compartmentId", compartment, "displayName", "service-logs-" + System.nanoTime()))
            .when().post("/20200531/logGroups")
            .then().statusCode(202).extract().header("opc-work-request-id"));
        String log = created(authorization, request(authorization).contentType("application/json")
                .body(Map.of("displayName", category, "logType", "SERVICE", "configuration", Map.of(
                        "source", Map.of("sourceType", "OCISERVICE", "service", service, "category", category,
                                "resource", resource))))
            .when().post("/20200531/logGroups/" + group + "/logs")
            .then().statusCode(202).extract().header("opc-work-request-id"));
        return new TestServiceLogs(authorization, compartment, group, log);
    }

    private static RequestSpecification request(String authorization) {
        return authorization == null ? given() : given().header("Authorization", authorization);
    }

    private static String created(String authorization, String workRequestId) {
        return request(authorization).when().get("/20200531/workRequests/" + workRequestId)
            .then().statusCode(200).extract().path("resources[0].identifier");
    }

    public void setEnabled(boolean enabled) {
        request(authorization).contentType("application/json").body(Map.of("isEnabled", enabled))
            .when().put("/20200531/logGroups/" + logGroupId + "/logs/" + logId)
            .then().statusCode(202);
    }

    /** The entries of the log, oldest first, in Oracle's logging format. */
    public List<Map<String, Object>> entries() {
        return request(authorization).contentType("application/json")
                .body(Map.of("timeStart", Instant.now().minus(1, ChronoUnit.HOURS).toString(),
                        "timeEnd", Instant.now().plus(1, ChronoUnit.MINUTES).toString(),
                        "searchQuery", "search \"" + compartment + "/" + logGroupId + "/" + logId + "\""))
            .when().post("/20190909/search")
            .then().statusCode(200).extract().path("results.data.logContent");
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> data(Map<String, Object> entry) {
        return (Map<String, Object>) entry.get("data");
    }
}
