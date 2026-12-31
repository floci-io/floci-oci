package io.floci.oci.services.events;

import io.floci.oci.testing.TestCompartments;
import io.floci.oci.testing.TestNetworks;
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
import static org.hamcrest.Matchers.anyOf;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;

/** One rule on everything in a compartment, so each service that produces events is seen to reach a stream. */
@QuarkusTest
class EventProducersRestIntegrationTest {

    private static final String TENANCY = "ocid1.tenancy.oc1..flocilocaltenancy0000000000000000000000000000000000000000";
    private static final String PASSWORD = "BEstrO0ng_#11";

    private String compartment;
    private String streamId;

    @BeforeEach
    void setUp() {
        String name = "itproducers" + System.nanoTime();
        compartment = post("/20160918/compartments", Map.of("name", name, "description", "events",
                "compartmentId", TENANCY)).getString("id");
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

    @Test
    void functions() {
        String subnet = network().subnetId();
        String application = post("/20181201/applications", Map.of("compartmentId", compartment, "displayName",
                "itproducers", "subnetIds", List.of(subnet))).getString("id");
        given().when().delete("/20181201/applications/" + application).then().statusCode(204);

        assertDelivered("functions.createapplication", "functions.deleteapplication");
    }

    @Test
    void notifications() {
        String topic = post("/20181201/topics", Map.of("compartmentId", compartment, "name",
                "itproducers" + System.nanoTime())).getString("topicId");
        given().when().delete("/20181201/topics/" + topic).then().statusCode(anyOf(is(202), is(204)));

        assertDelivered("notification.createtopic", "notification.deletetopic");
    }

    @Test
    void apiGateway() {
        String gateway = post("/20190501/gateways", Map.of("compartmentId", compartment, "endpointType", "PUBLIC",
                "subnetId", network().subnetId())).getString("id");
        given().when().delete("/20190501/gateways/" + gateway).then().statusCode(202);

        assertDelivered("apigateway.creategateway.begin", "apigateway.creategateway.end",
                "apigateway.deletegateway.begin", "apigateway.deletegateway.end");
    }

    @Test
    void kubernetesEngine() {
        given().contentType("application/json").body(Map.of("compartmentId", compartment, "name", "itproducers",
                        "vcnId", network().vcnId(), "kubernetesVersion", "v1.30.1"))
                .when().post("/20180222/clusters").then().statusCode(202);

        assertDelivered("clustersapi.createcluster.begin", "clustersapi.createcluster.end");
    }

    @Test
    void containerRegistry() {
        String repository = post("/20160918/container/repositories", Map.of("compartmentId", compartment,
                "displayName", "itproducers" + System.nanoTime())).getString("id");
        given().when().delete("/20160918/container/repositories/" + repository).then().statusCode(204);

        assertDelivered("artifacts.createcontainerrepository", "artifacts.deletecontainerrepository");
    }

    @Test
    void vault() {
        String vault = post("/20180608/vaults", Map.of("compartmentId", compartment, "displayName", "itproducers",
                "vaultType", "DEFAULT")).getString("id");
        post("/20180608/vaults/" + vault + "/actions/scheduleDeletion", Map.of());

        assertDelivered("keymanagementservice.createvault.begin", "keymanagementservice.createvault.end",
                "keymanagementservice.schedulevaultdeletion.begin", "keymanagementservice.schedulevaultdeletion.end");
    }

    @Test
    void postgresql() {
        String system = post("/20220915/dbSystems", Map.of("compartmentId", compartment, "displayName", "itproducers",
                "dbVersion", "15", "shape", "PostgreSQL.VM.Standard.E4.Flex.2.32GB",
                "storageDetails", Map.of("systemType", "OCI_OPTIMIZED_STORAGE", "isRegionallyDurable", true),
                "networkDetails", Map.of("subnetId", network().subnetId()),
                "credentials", Map.of("username", "adminUser", "passwordDetails",
                        Map.of("passwordType", "PLAIN_TEXT", "password", PASSWORD)))).getString("id");
        given().when().delete("/20220915/dbSystems/" + system).then().statusCode(202);

        assertDelivered("postgresql.createdbsystem.begin", "postgresql.createdbsystem.end",
                "postgresql.deletedbsystem.begin", "postgresql.deletedbsystem.end");
    }

    @Test
    void mysql() {
        String system = post("/20190415/dbSystems", Map.of("compartmentId", compartment, "displayName", "itproducers",
                "shapeName", "MySQL.2", "subnetId", network().subnetId(), "adminUsername", "adminUser",
                "adminPassword", PASSWORD, "availabilityDomain", "Floc:US-ASHBURN-AD-1",
                "deletionPolicy", Map.of("isDeleteProtected", false))).getString("id");
        given().when().delete("/20190415/dbSystems/" + system).then().statusCode(202);

        assertDelivered("mysqlaas.createdbsystem.begin", "mysqlaas.createdbsystem.end",
                "mysqlaas.deletedbsystem.begin", "mysqlaas.deletedbsystem.end");
    }

    @Test
    void autonomousDatabase() {
        String database = post("/20160918/autonomousDatabases", Map.of("compartmentId", compartment,
                "dbName", "itproducers", "adminPassword", PASSWORD)).getString("id");
        given().when().delete("/20160918/autonomousDatabases/" + database).then().statusCode(204);

        assertDelivered("databaseservice.autonomous.database.instance.create.begin",
                "databaseservice.autonomous.database.instance.create.end",
                "databaseservice.deleteautonomousdatabase.begin", "databaseservice.deleteautonomousdatabase.end");
    }

    @Test
    void nosql() {
        given().contentType("application/json").body(Map.of("compartmentId", compartment, "name", "itproducers",
                        "ddlStatement", "CREATE TABLE itproducers (id INTEGER, PRIMARY KEY (id))"))
                .when().post("/20190828/tables").then().statusCode(202);

        assertDelivered("nosql.createtable.begin", "nosql.createtable.end");
    }

    /** In a compartment of its own, so its events do not reach the rule. */
    private static TestNetworks.Network network() {
        return TestNetworks.create(TestCompartments.create("itproducersnet"));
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
