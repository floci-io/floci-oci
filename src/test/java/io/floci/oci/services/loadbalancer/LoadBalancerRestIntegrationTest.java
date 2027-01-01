package io.floci.oci.services.loadbalancer;

import io.floci.oci.core.tls.CertificateGenerator.GeneratedCertificate;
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
import static org.junit.jupiter.api.Assertions.*;

@QuarkusTest
class LoadBalancerRestIntegrationTest {

    private static final String API = "/20170115";

    private static String compartment;
    private static TestNetworks.Network network;

    @BeforeEach
    void createTestCompartment() {
        if (compartment == null) {
            compartment = TestCompartments.create("itlb");
            network = TestNetworks.create(compartment);
        }
    }

    private static Map<String, Object> createDetails(String displayName) {
        Map<String, Object> details = new HashMap<>();
        details.put("compartmentId", compartment);
        details.put("displayName", displayName);
        details.put("shapeName", "flexible");
        details.put("shapeDetails", Map.of("minimumBandwidthInMbps", 10, "maximumBandwidthInMbps", 10));
        details.put("subnetIds", List.of(network.subnetId()));
        return details;
    }

    /** Creates a load balancer and returns its id, read from the work request the way Terraform does. */
    private static String create(String displayName) {
        String workRequestId = given().contentType("application/json").body(createDetails(displayName))
            .when().post(API + "/loadBalancers")
            .then().statusCode(204).extract().header("opc-work-request-id");
        return given().when().get(API + "/loadBalancerWorkRequests/" + workRequestId)
            .then().statusCode(200).extract().path("loadBalancerId");
    }

    private static void mutate(String method, String path, Object body) {
        given().contentType("application/json").body(body == null ? Map.of() : body)
            .when().request(method, API + path)
            .then()
                .statusCode(204)
                .header("opc-work-request-id", notNullValue());
    }

    private static void createBackendSet(String id, String name) {
        mutate("POST", "/loadBalancers/" + id + "/backendSets", Map.of("name", name, "policy", "ROUND_ROBIN",
                "healthChecker", Map.of("protocol", "HTTP", "urlPath", "/health", "port", 8080)));
    }

    @Test
    void createReturnsNoBodyOnlyTheWorkRequest() {
        Response response = given().contentType("application/json").body(createDetails("it-create"))
            .when().post(API + "/loadBalancers")
            .then()
                .statusCode(204)
                .header("opc-request-id", notNullValue())
                .header("opc-work-request-id", notNullValue())
                .extract().response();
        assertEquals("", response.asString());

        String workRequestId = response.header("opc-work-request-id");
        given().when().get(API + "/loadBalancerWorkRequests/" + workRequestId)
            .then()
                .statusCode(200)
                .header("opc-request-id", notNullValue())
                .body("id", equalTo(workRequestId))
                .body("loadBalancerId", startsWith("ocid1.loadbalancer.oc1.iad."))
                .body("type", equalTo("CreateLoadBalancer"))
                .body("lifecycleState", equalTo("SUCCEEDED"))
                .body("compartmentId", equalTo(compartment))
                .body("message", notNullValue())
                .body("timeAccepted", notNullValue())
                .body("errorDetails", empty());
    }

    @Test
    void getServesTheLoadBalancerWithEmbeddedMaps() {
        String id = create("it-get");

        given().when().get(API + "/loadBalancers/" + id)
            .then()
                .statusCode(200)
                .header("etag", notNullValue())
                .body("id", equalTo(id))
                .body("compartmentId", equalTo(compartment))
                .body("displayName", equalTo("it-get"))
                .body("lifecycleState", equalTo("ACTIVE"))
                .body("timeCreated", notNullValue())
                .body("shapeName", equalTo("flexible"))
                .body("shapeDetails.minimumBandwidthInMbps", equalTo(10))
                .body("ipAddresses[0].ipAddress", equalTo("127.0.0.1"))
                .body("ipAddresses[0].isPublic", equalTo(true))
                .body("isPrivate", equalTo(false))
                .body("subnetIds", contains(network.subnetId()))
                .body("listeners", anEmptyMap())
                .body("backendSets", anEmptyMap())
                .body("certificates", anEmptyMap())
                .body("ruleSets", anEmptyMap());
    }

    @Test
    void listsAreBareArrays() {
        String id = create("it-list");
        createBackendSet(id, "bs");
        mutate("POST", "/loadBalancers/" + id + "/backendSets/bs/backends", Map.of("ipAddress", "10.0.0.3",
                "port", 8080));

        given().queryParam("compartmentId", compartment).queryParam("displayName", "it-list")
            .when().get(API + "/loadBalancers")
            .then().statusCode(200).body("$", hasSize(1)).body("[0].id", equalTo(id));
        given().when().get(API + "/loadBalancers/" + id + "/backendSets")
            .then().statusCode(200).header("etag", notNullValue()).body("[0].name", equalTo("bs"));
        given().when().get(API + "/loadBalancers/" + id + "/backendSets/bs/backends")
            .then().statusCode(200).body("[0].name", equalTo("10.0.0.3:8080"));
        given().when().get(API + "/loadBalancers/" + id + "/workRequests")
            .then().statusCode(200).body("$", hasSize(3)).body("loadBalancerId", everyItem(equalTo(id)));
        given().queryParam("compartmentId", compartment)
            .when().get(API + "/loadBalancerHealths")
            .then().statusCode(200).body("loadBalancerId", hasItem(id));
        given().queryParam("compartmentId", compartment)
            .when().get(API + "/loadBalancerShapes")
            .then().statusCode(200).body("name", hasItems("flexible", "100Mbps"));
        given().queryParam("compartmentId", compartment)
            .when().get(API + "/loadBalancerPolicies")
            .then().statusCode(200).body("name", contains("ROUND_ROBIN", "LEAST_CONNECTIONS", "IP_HASH"));
        given().queryParam("compartmentId", compartment)
            .when().get(API + "/loadBalancerProtocols")
            .then().statusCode(200).body("name", hasItems("HTTP", "TCP"));
    }

    @Test
    void listWithoutCompartmentIsAMissingParameter() {
        given().when().get(API + "/loadBalancers")
            .then()
                .statusCode(400)
                .header("opc-request-id", notNullValue())
                .body("code", equalTo("MissingParameter"))
                .body("message", equalTo("Missing required parameter: compartmentId"));
    }

    @Test
    void backendNameWithAColonRoundTrips() {
        String id = create("it-backend");
        createBackendSet(id, "bs");
        mutate("POST", "/loadBalancers/" + id + "/backendSets/bs/backends", Map.of("ipAddress", "10.0.0.3",
                "port", 8080, "weight", 3));

        given().urlEncodingEnabled(false)
            .when().get(API + "/loadBalancers/" + id + "/backendSets/bs/backends/10.0.0.3%3A8080")
            .then()
                .statusCode(200)
                .header("etag", notNullValue())
                .body("name", equalTo("10.0.0.3:8080"))
                .body("ipAddress", equalTo("10.0.0.3"))
                .body("port", equalTo(8080))
                .body("weight", equalTo(3))
                .body("drain", equalTo(false))
                .body("backup", equalTo(false))
                .body("offline", equalTo(false));

        given().urlEncodingEnabled(false).contentType("application/json")
                .body(Map.of("weight", 5, "backup", false, "drain", true, "offline", false))
            .when().put(API + "/loadBalancers/" + id + "/backendSets/bs/backends/10.0.0.3%3A8080")
            .then().statusCode(204);
        given().urlEncodingEnabled(false)
            .when().get(API + "/loadBalancers/" + id + "/backendSets/bs/backends/10.0.0.3%3A8080/health")
            .then().statusCode(200).body("status", equalTo("UNKNOWN")).body("healthCheckResults", empty());
        given().urlEncodingEnabled(false)
            .when().delete(API + "/loadBalancers/" + id + "/backendSets/bs/backends/10.0.0.3%3A8080")
            .then().statusCode(204);
        given().when().get(API + "/loadBalancers/" + id + "/backendSets/bs/backends")
            .then().statusCode(200).body("$", empty());
    }

    @Test
    void healthCheckerGetAndPut() {
        String id = create("it-health");
        createBackendSet(id, "bs");

        given().when().get(API + "/loadBalancers/" + id + "/backendSets/bs/healthChecker")
            .then()
                .statusCode(200)
                .body("protocol", equalTo("HTTP"))
                .body("urlPath", equalTo("/health"))
                .body("port", equalTo(8080))
                .body("returnCode", equalTo(200))
                .body("responseBodyRegex", equalTo(".*"));

        mutate("PUT", "/loadBalancers/" + id + "/backendSets/bs/healthChecker", Map.of("protocol", "TCP",
                "port", 9090, "returnCode", 200, "retries", 2, "timeoutInMillis", 1000, "intervalInMillis", 5000,
                "responseBodyRegex", ".*"));
        given().when().get(API + "/loadBalancers/" + id + "/backendSets/bs")
            .then()
                .statusCode(200)
                .body("healthChecker.protocol", equalTo("TCP"))
                .body("healthChecker.retries", equalTo(2))
                .body("backends", empty());
        given().when().get(API + "/loadBalancers/" + id + "/backendSets/bs/health")
            .then().statusCode(200).body("status", equalTo("UNKNOWN")).body("totalBackendCount", equalTo(0));
    }

    @Test
    void listenersAreReadFromTheLoadBalancer() {
        String id = create("it-listener");
        createBackendSet(id, "bs");
        mutate("POST", "/loadBalancers/" + id + "/listeners", Map.of("name", "http", "defaultBackendSetName", "bs",
                "port", 80, "protocol", "HTTP"));

        given().when().get(API + "/loadBalancers/" + id)
            .then()
                .statusCode(200)
                .body("listeners.http.name", equalTo("http"))
                .body("listeners.http.port", equalTo(80))
                .body("listeners.http.defaultBackendSetName", equalTo("bs"));
        given().when().get(API + "/loadBalancers/" + id + "/listeners/http/rules")
            .then().statusCode(200).body("$", empty());

        mutate("PUT", "/loadBalancers/" + id + "/listeners/http", Map.of("defaultBackendSetName", "bs",
                "port", 8080, "protocol", "TCP"));
        given().when().get(API + "/loadBalancers/" + id)
            .then().statusCode(200).body("listeners.http.port", equalTo(8080)).body("listeners.http.protocol", equalTo("TCP"));

        given().when().delete(API + "/loadBalancers/" + id + "/backendSets/bs")
            .then().statusCode(409).body("code", equalTo("Conflict"));

        given().when().delete(API + "/loadBalancers/" + id + "/listeners/http").then().statusCode(204);
        given().when().get(API + "/loadBalancers/" + id).then().statusCode(200).body("listeners", anEmptyMap());
    }

    @Test
    void unknownSubnetIsRejected() {
        Map<String, Object> details = createDetails("it-bad-subnet");
        details.put("subnetIds", List.of("ocid1.subnet.oc1.iad.doesnotexist"));

        given().contentType("application/json").body(details)
            .when().post(API + "/loadBalancers")
            .then()
                .statusCode(400)
                .header("opc-request-id", notNullValue())
                .body("code", equalTo("RelatedResourceNotAuthorizedOrNotFound"));
    }

    @Test
    void unknownLoadBalancerIsNotFound() {
        given().when().get(API + "/loadBalancers/ocid1.loadbalancer.oc1.iad.missing")
            .then()
                .statusCode(404)
                .header("opc-request-id", notNullValue())
                .body("code", equalTo("NotAuthorizedOrNotFound"))
                .body("message", equalTo("Authorization failed or requested resource not found: load balancer "
                        + "ocid1.loadbalancer.oc1.iad.missing"));
    }

    @Test
    void unemulatedSubResourcesAnswerNotImplemented() {
        String id = create("it-501");

        given().when().get(API + "/loadBalancers/" + id + "/sslCipherSuites")
            .then()
                .statusCode(501)
                .header("opc-request-id", notNullValue())
                .body("code", equalTo("MethodNotImplemented"));
        given().contentType("application/json").body(Map.of("name", "example", "hostname", "example.com"))
            .when().post(API + "/loadBalancers/" + id + "/hostnames")
            .then().statusCode(501).body("code", equalTo("MethodNotImplemented"));
        given().when().delete(API + "/loadBalancers/" + id + "/hostnames/example")
            .then().statusCode(501);
    }

    /** What the Terraform provider sends on an update for the fields a rule leaves out. */
    @Test
    void aZeroInARuleIsNotSet() {
        String ruleSets = "/loadBalancers/" + create("it-rule-zeros") + "/ruleSets";
        mutate("POST", ruleSets, Map.of("name", "zeros", "items", List.of(
                Map.of("action", "REDIRECT", "responseCode", 0, "conditions", List.of(Map.of("attributeName", "PATH",
                        "attributeValue", "/", "operator", "EXACT_MATCH")),
                        "redirectUri", Map.of("protocol", "", "host", "", "port", 0, "path", "/new")),
                Map.of("action", "CONTROL_ACCESS_USING_HTTP_METHODS", "allowedMethods", List.of("GET"),
                        "statusCode", 0),
                Map.of("action", "HTTP_HEADER", "areInvalidCharactersAllowed", true, "httpLargeHeaderSizeInKB", 0))));

        given().when().get(API + ruleSets + "/zeros")
            .then().statusCode(200)
                .body("items[0]", not(hasKey("responseCode")))
                .body("items[0].redirectUri", equalTo(Map.of("path", "/new")))
                .body("items[1].statusCode", equalTo(405))
                .body("items[2]", not(hasKey("httpLargeHeaderSizeInKB")));
    }

    @Test
    void ruleSetsAreCreatedUsedByAListenerUpdatedAndDeleted() {
        String id = create("it-rule-set");
        createBackendSet(id, "bs");
        String ruleSets = "/loadBalancers/" + id + "/ruleSets";
        mutate("POST", ruleSets, Map.of("name", "https", "items", List.of(Map.of("action", "REDIRECT",
                "conditions", List.of(Map.of("attributeName", "PATH", "attributeValue", "/",
                        "operator", "FORCE_LONGEST_PREFIX_MATCH")),
                "redirectUri", Map.of("protocol", "HTTPS", "port", 443)))));

        String etag = given().when().get(API + ruleSets + "/https")
            .then().statusCode(200)
                .body("name", equalTo("https"))
                .body("items[0]", not(hasKey("responseCode")))
                .body("items[0].redirectUri", equalTo(Map.of("protocol", "HTTPS", "port", 443)))
                .extract().header("etag");
        given().when().get(API + ruleSets)
            .then().statusCode(200).body("size()", equalTo(1)).body("[0].name", equalTo("https"));
        given().when().get(API + ruleSets + "/missing")
            .then().statusCode(404).body("code", equalTo("NotAuthorizedOrNotFound"));

        mutate("POST", "/loadBalancers/" + id + "/listeners", Map.of("name", "http", "defaultBackendSetName", "bs",
                "port", 80, "protocol", "HTTP", "ruleSetNames", List.of("https")));
        given().when().get(API + "/loadBalancers/" + id)
            .then().statusCode(200)
                .body("listeners.http.ruleSetNames", contains("https"))
                .body("ruleSets.https.items[0].action", equalTo("REDIRECT"));
        given().when().get(API + "/loadBalancers/" + id + "/listeners/http/rules")
            .then().statusCode(200)
                .body("[0].ruleSetName", equalTo("https"))
                .body("[0].rule.action", equalTo("REDIRECT"));
        given().when().delete(API + ruleSets + "/https")
            .then().statusCode(409).body("code", equalTo("Conflict"));

        given().contentType("application/json").header("if-match", etag).body(Map.of("items", List.of()))
            .when().put(API + ruleSets + "/https")
            .then().statusCode(412).body("code", equalTo("NoEtagMatch"));
        mutate("PUT", ruleSets + "/https", Map.of("items", List.of(Map.of("action", "REMOVE_HTTP_RESPONSE_HEADER",
                "header", "Server"))));
        given().when().get(API + "/loadBalancers/" + id + "/listeners/http/rules")
            .then().statusCode(200).body("rule.action", contains("REMOVE_HTTP_RESPONSE_HEADER"));

        mutate("PUT", "/loadBalancers/" + id + "/listeners/http", Map.of("defaultBackendSetName", "bs", "port", 80,
                "protocol", "HTTP"));
        given().when().delete(API + ruleSets + "/https")
            .then().statusCode(204).header("opc-work-request-id", notNullValue());
        given().when().get(API + ruleSets).then().statusCode(200).body("size()", equalTo(0));
    }

    @Test
    void routingPoliciesAreCreatedListedUpdatedAndDeleted() {
        String id = create("it-routing-policy");
        createBackendSet(id, "web");
        createBackendSet(id, "api");
        String policies = "/loadBalancers/" + id + "/routingPolicies";

        Map<String, Object> rule = Map.of("name", "api_rule",
                "condition", "any(http.request.url.path sw '/api')",
                "actions", List.of(Map.of("name", "FORWARD_TO_BACKENDSET", "backendSetName", "api")));
        mutate("POST", policies, Map.of("name", "rp1", "conditionLanguageVersion", "V1", "rules", List.of(rule)));
        mutate("POST", policies, Map.of("name", "rp2", "conditionLanguageVersion", "V1", "rules", List.of()));

        String etag = given().when().get(API + policies + "/rp1")
            .then().statusCode(200)
                .header("opc-request-id", notNullValue())
                .body("name", equalTo("rp1"))
                .body("conditionLanguageVersion", equalTo("V1"))
                .body("rules[0].name", equalTo("api_rule"))
                .body("rules[0].actions[0].backendSetName", equalTo("api"))
                .extract().header("etag");
        String nextPage = given().queryParam("limit", 1).when().get(API + policies)
            .then().statusCode(200)
                .header("etag", notNullValue())
                .header("opc-next-page", notNullValue())
                .body("size()", equalTo(1))
                .body("[0].name", equalTo("rp1"))
                .extract().header("opc-next-page");
        given().queryParam("limit", 1).queryParam("page", nextPage).when().get(API + policies)
            .then().statusCode(200)
                .header("opc-next-page", nullValue())
                .body("size()", equalTo(1))
                .body("[0].name", equalTo("rp2"));
        given().when().get(API + policies + "/missing")
            .then().statusCode(404).body("code", equalTo("NotAuthorizedOrNotFound"));

        given().contentType("application/json").body(Map.of("name", "bad", "conditionLanguageVersion", "V1",
                "rules", List.of(Map.of("name", "r", "condition", "http.request.headers['Host'] eq 'x'",
                        "actions", List.of(Map.of("name", "FORWARD_TO_BACKENDSET", "backendSetName", "api"))))))
            .when().post(API + policies)
            .then().statusCode(400).body("code", equalTo("InvalidParameter"))
                .body("message", containsString("at position "));
        given().contentType("application/json").body(Map.of("name", "rp1", "conditionLanguageVersion", "V1",
                "rules", List.of()))
            .when().post(API + policies)
            .then().statusCode(409).body("code", equalTo("Conflict"));
        given().when().delete(API + "/loadBalancers/" + id + "/backendSets/api")
            .then().statusCode(409).body("code", equalTo("Conflict"));

        given().contentType("application/json").body(Map.of("name", "bad", "defaultBackendSetName", "web",
                "port", 80, "protocol", "HTTP", "routingPolicyName", "unknown"))
            .when().post(API + "/loadBalancers/" + id + "/listeners")
            .then().statusCode(400).body("code", equalTo("InvalidParameter"));
        given().contentType("application/json").body(Map.of("name", "tcp", "defaultBackendSetName", "web",
                "port", 80, "protocol", "TCP", "routingPolicyName", "rp1"))
            .when().post(API + "/loadBalancers/" + id + "/listeners")
            .then().statusCode(400).body("code", equalTo("InvalidParameter"));

        mutate("POST", "/loadBalancers/" + id + "/listeners", Map.of("name", "http", "defaultBackendSetName", "web",
                "port", 80, "protocol", "HTTP", "routingPolicyName", "rp1"));
        given().when().get(API + "/loadBalancers/" + id)
            .then().statusCode(200)
                .body("listeners.http.routingPolicyName", equalTo("rp1"))
                .body("routingPolicies.rp1.rules[0].name", equalTo("api_rule"));
        given().when().delete(API + policies + "/rp1")
            .then().statusCode(409).body("code", equalTo("Conflict"));

        given().contentType("application/json").header("if-match", etag).body(Map.of("rules", List.of()))
            .when().put(API + policies + "/rp1")
            .then().statusCode(412).body("code", equalTo("NoEtagMatch"));
        mutate("PUT", policies + "/rp1", Map.of("rules", List.of()));

        mutate("PUT", "/loadBalancers/" + id + "/listeners/http", Map.of("defaultBackendSetName", "web", "port", 80,
                "protocol", "HTTP"));
        given().when().get(API + "/loadBalancers/" + id)
            .then().statusCode(200).body("listeners.http", not(hasKey("routingPolicyName")));
        given().when().delete(API + policies + "/rp1")
            .then().statusCode(204).header("opc-work-request-id", notNullValue());
    }

    @Test
    void pathRouteSetsAreCreatedListedUpdatedAndDeleted() {
        String id = create("it-path-route-set");
        createBackendSet(id, "web");
        createBackendSet(id, "assets");
        String routeSets = "/loadBalancers/" + id + "/pathRouteSets";

        Map<String, Object> route = Map.of("path", "/static",
                "pathMatchType", Map.of("matchType", "PREFIX_MATCH"), "backendSetName", "assets");
        mutate("POST", routeSets, Map.of("name", "prs", "pathRoutes", List.of(route)));

        String etag = given().when().get(API + routeSets + "/prs")
            .then().statusCode(200)
                .header("opc-request-id", notNullValue())
                .body("name", equalTo("prs"))
                .body("pathRoutes[0].path", equalTo("/static"))
                .body("pathRoutes[0].pathMatchType.matchType", equalTo("PREFIX_MATCH"))
                .body("pathRoutes[0].backendSetName", equalTo("assets"))
                .extract().header("etag");
        given().when().get(API + routeSets)
            .then().statusCode(200).header("etag", notNullValue())
                .body("size()", equalTo(1)).body("[0].name", equalTo("prs"));
        given().when().get(API + routeSets + "/missing")
            .then().statusCode(404).body("code", equalTo("NotAuthorizedOrNotFound"));

        given().contentType("application/json").body(Map.of("name", "bad", "pathRoutes",
                List.of(Map.of("path", "/static/*", "pathMatchType", Map.of("matchType", "PREFIX_MATCH"),
                        "backendSetName", "assets"))))
            .when().post(API + routeSets)
            .then().statusCode(400).body("code", equalTo("InvalidParameter"));
        given().contentType("application/json").body(Map.of("name", "prs", "pathRoutes", List.of()))
            .when().post(API + routeSets)
            .then().statusCode(409).body("code", equalTo("Conflict"));
        given().when().delete(API + "/loadBalancers/" + id + "/backendSets/assets")
            .then().statusCode(409).body("code", equalTo("Conflict"));

        given().contentType("application/json").body(Map.of("name", "bad", "defaultBackendSetName", "web",
                "port", 80, "protocol", "HTTP", "pathRouteSetName", "unknown"))
            .when().post(API + "/loadBalancers/" + id + "/listeners")
            .then().statusCode(400).body("code", equalTo("InvalidParameter"));
        given().contentType("application/json").body(Map.of("name", "tcp", "defaultBackendSetName", "web",
                "port", 80, "protocol", "TCP", "pathRouteSetName", "prs"))
            .when().post(API + "/loadBalancers/" + id + "/listeners")
            .then().statusCode(400).body("code", equalTo("InvalidParameter"));

        mutate("POST", "/loadBalancers/" + id + "/listeners", Map.of("name", "http", "defaultBackendSetName", "web",
                "port", 80, "protocol", "HTTP", "pathRouteSetName", "prs"));
        given().when().get(API + "/loadBalancers/" + id)
            .then().statusCode(200)
                .body("listeners.http.pathRouteSetName", equalTo("prs"))
                .body("pathRouteSets.prs.pathRoutes[0].path", equalTo("/static"));
        given().when().delete(API + routeSets + "/prs")
            .then().statusCode(409).body("code", equalTo("Conflict"));

        given().contentType("application/json").header("if-match", etag).body(Map.of("pathRoutes", List.of()))
            .when().put(API + routeSets + "/prs")
            .then().statusCode(412).body("code", equalTo("NoEtagMatch"));
        mutate("PUT", routeSets + "/prs", Map.of("pathRoutes", List.of()));

        mutate("PUT", "/loadBalancers/" + id + "/listeners/http", Map.of("defaultBackendSetName", "web", "port", 80,
                "protocol", "HTTP"));
        given().when().get(API + "/loadBalancers/" + id)
            .then().statusCode(200).body("listeners.http", not(hasKey("pathRouteSetName")));
        given().when().delete(API + routeSets + "/prs")
            .then().statusCode(204).header("opc-work-request-id", notNullValue());
        given().when().get(API + routeSets).then().statusCode(200).body("size()", equalTo(0));
    }

    @Test
    void certificatesAreListedAndUsedByAListener() {
        String id = create("it-certificate");
        createBackendSet(id, "bs");
        GeneratedCertificate authority = LoadBalancerTestCertificates.authority("it-ca");
        GeneratedCertificate server = LoadBalancerTestCertificates.issue("it-server", authority);
        mutate("POST", "/loadBalancers/" + id + "/certificates",
                LoadBalancerTestCertificates.bundle("cert", server, authority.certificatePem()));
        mutate("POST", "/loadBalancers/" + id + "/listeners", Map.of("name", "https", "defaultBackendSetName", "bs",
                "port", 443, "protocol", "HTTP", "sslConfiguration", Map.of("certificateName", "cert")));

        Response certificates = given().when().get(API + "/loadBalancers/" + id + "/certificates")
            .then()
                .statusCode(200)
                .header("etag", notNullValue())
                .body("$", hasSize(1))
                .body("[0].certificateName", equalTo("cert"))
                .body("[0].publicCertificate", equalTo(server.certificatePem()))
                .body("[0].caCertificate", equalTo(authority.certificatePem()))
                .extract().response();
        Response loadBalancer = given().when().get(API + "/loadBalancers/" + id)
            .then()
                .statusCode(200)
                .body("certificates.cert.publicCertificate", equalTo(server.certificatePem()))
                .body("listeners.https.sslConfiguration.certificateName", equalTo("cert"))
                .body("listeners.https.sslConfiguration.protocols", contains("TLSv1.2"))
                .extract().response();
        assertFalse(certificates.asString().contains("rivateKey"), "the private key is never returned");
        assertFalse(loadBalancer.asString().contains("rivateKey"), "the private key is never returned");

        given().when().delete(API + "/loadBalancers/" + id + "/certificates/cert")
            .then().statusCode(409).body("code", equalTo("Conflict"));
        given().when().delete(API + "/loadBalancers/" + id + "/listeners/https").then().statusCode(204);
        given().when().delete(API + "/loadBalancers/" + id + "/certificates/cert")
            .then().statusCode(204).header("opc-work-request-id", notNullValue());
        given().when().get(API + "/loadBalancers/" + id + "/certificates")
            .then().statusCode(200).body("$", empty());
    }

    @Test
    void updateShapeNsgsCompartmentAndDelete() {
        String id = create("it-update");
        String etag = given().when().get(API + "/loadBalancers/" + id).then().extract().header("etag");

        given().contentType("application/json").header("if-match", "stale").body(Map.of("displayName", "x"))
            .when().put(API + "/loadBalancers/" + id)
            .then().statusCode(412).body("code", equalTo("NoEtagMatch"));
        given().contentType("application/json").header("if-match", etag)
                .body(Map.of("displayName", "it-renamed", "freeformTags", Map.of("env", "test")))
            .when().put(API + "/loadBalancers/" + id)
            .then().statusCode(204);
        mutate("PUT", "/loadBalancers/" + id + "/updateShape", Map.of("shapeName", "flexible",
                "shapeDetails", Map.of("minimumBandwidthInMbps", 10, "maximumBandwidthInMbps", 500)));
        mutate("PUT", "/loadBalancers/" + id + "/networkSecurityGroups", Map.of("networkSecurityGroupIds",
                List.of(network.nsgId())));
        String other = TestCompartments.create("itlbmove");
        mutate("POST", "/loadBalancers/" + id + "/changeCompartment", Map.of("compartmentId", other));

        given().when().get(API + "/loadBalancers/" + id)
            .then()
                .statusCode(200)
                .body("displayName", equalTo("it-renamed"))
                .body("freeformTags.env", equalTo("test"))
                .body("shapeDetails.maximumBandwidthInMbps", equalTo(500))
                .body("networkSecurityGroupIds", contains(network.nsgId()))
                .body("compartmentId", equalTo(other));

        given().when().delete(API + "/loadBalancers/" + id).then().statusCode(204);
        given().when().get(API + "/loadBalancers/" + id)
            .then().statusCode(200).body("lifecycleState", equalTo("DELETED"));
        given().when().get(API + "/loadBalancers/" + id + "/backendSets")
            .then().statusCode(404);
    }

    @Test
    void subnetInUseByALoadBalancerCannotBeDeleted() {
        String subnet = TestNetworks.subnet(compartment, network.vcnId(), "10.0.7.0/24");
        Map<String, Object> details = createDetails("it-subnet-use");
        details.put("subnetIds", List.of(subnet));
        String workRequestId = given().contentType("application/json").body(details)
            .when().post(API + "/loadBalancers")
            .then().statusCode(204).extract().header("opc-work-request-id");
        String id = given().when().get(API + "/loadBalancerWorkRequests/" + workRequestId)
            .then().extract().path("loadBalancerId");

        given().when().delete("/20160918/subnets/" + subnet).then().statusCode(409);

        given().when().delete(API + "/loadBalancers/" + id).then().statusCode(204);
        given().when().delete("/20160918/subnets/" + subnet).then().statusCode(204);
    }
}
