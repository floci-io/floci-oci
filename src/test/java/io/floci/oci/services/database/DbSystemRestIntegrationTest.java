package io.floci.oci.services.database;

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
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** DB systems over HTTP, in the order the Terraform provider calls the operations. */
@QuarkusTest
class DbSystemRestIntegrationTest {

    private static final String API = "/20160918";
    private static final String PASSWORD = "FlociTest#12_ab";

    private static String compartment;
    private TestNetworks.Network network;

    @BeforeEach
    void createTestNetwork() {
        if (compartment == null) {
            compartment = TestCompartments.create("itdbsystems");
        }
        network = TestNetworks.create(compartment);
    }

    private Map<String, Object> launchDetails(String displayName) {
        Map<String, Object> database = new HashMap<>(Map.of("dbName", "ORCL", "adminPassword", PASSWORD));
        Map<String, Object> details = new HashMap<>();
        details.put("compartmentId", compartment);
        details.put("availabilityDomain", "FLOC:US-ASHBURN-AD-1");
        details.put("subnetId", network.subnetId());
        details.put("shape", "VM.BaseDB.x86");
        details.put("computeCount", 4);
        details.put("hostname", "dbhost");
        details.put("displayName", displayName);
        details.put("databaseEdition", "STANDARD_EDITION");
        details.put("sshPublicKeys", List.of("ssh-rsa AAAAB3NzaC1yc2E= test"));
        details.put("dbSystemOptions", Map.of("storageManagement", "LVM"));
        details.put("dbHome", new HashMap<>(Map.of("dbVersion", "19.0.0.0", "database", database)));
        return details;
    }

    private static Response launch(Map<String, Object> details) {
        return given().contentType("application/json").body(details).when().post(API + "/dbSystems");
    }

    private String launched(String displayName) {
        return launch(launchDetails(displayName)).then().statusCode(200).extract().path("id");
    }

    private static Response get(String path) {
        return given().when().get(API + path);
    }

    private static String first(String path) {
        return get(path).then().statusCode(200).body("$", hasSize(1)).extract().path("[0].id");
    }

    @Test
    void launchReturnsTheSystemAndAWorkRequestNamingEverythingInIt() {
        Response response = launch(launchDetails("it-launch"));
        response.then().statusCode(200)
                .header("etag", notNullValue())
                .body("id", startsWith("ocid1.dbsystem.oc1.iad."))
                .body("lifecycleState", equalTo("AVAILABLE"))
                .body("shape", equalTo("VM.BaseDB.x86"))
                .body("computeModel", equalTo("ECPU"))
                .body("dataStorageSizeInGBs", equalTo(256))
                .body("dbSystemOptions.storageManagement", equalTo("LVM"))
                .body("licenseModel", equalTo("LICENSE_INCLUDED"))
                .body("systemTags", equalTo(Map.of()));
        String id = response.path("id");

        get("/workRequests/" + response.getHeader("opc-work-request-id")).then().statusCode(200)
                .body("operationType", equalTo("Create DB System"))
                .body("status", equalTo("SUCCEEDED"))
                .body("resources.entityType", contains("dbSystem", "dbHome", "database", "node"))
                .body("resources.actionType", contains("CREATED", "CREATED", "CREATED", "CREATED"))
                .body("resources[0].identifier", equalTo(id))
                .body("resources[0].entityUri", equalTo(API + "/dbSystems/" + id));
        get("/dbSystems/" + id).then().statusCode(200).body("displayName", equalTo("it-launch"));
    }

    @Test
    void theHomeDatabaseAndNodeAreFoundTheWayTerraformLooksForThem() {
        String id = launched("it-related");
        String inCompartment = "?compartmentId=" + compartment;

        String homeId = first("/dbHomes" + inCompartment + "&dbSystemId=" + id + "&sortBy=TIMECREATED&sortOrder=ASC");
        get("/dbHomes/" + homeId).then().statusCode(200).header("etag", notNullValue())
                .body("dbSystemId", equalTo(id))
                .body("compartmentId", equalTo(compartment))
                .body("dbVersion", equalTo("19.33.0.0.0"))
                .body("dbHomeLocation", equalTo("/u01/app/oracle/product/19.0.0/dbhome_1"));

        String databaseId = first("/databases" + inCompartment + "&dbHomeId=" + homeId + "&sortBy=TIMECREATED");
        String body = get("/databases/" + databaseId).then().statusCode(200).header("etag", notNullValue())
                .body("dbName", equalTo("ORCL"))
                .body("dbHomeId", equalTo(homeId))
                .body("dbSystemId", equalTo(id))
                .body("dbUniqueName", startsWith("ORCL_"))
                .body("connectionStrings.cdbDefault", containsString("dbhost"))
                .extract().asString();
        assertFalse(body.contains(PASSWORD));
        get("/databases" + inCompartment + "&systemId=" + id).then().body("id", contains(databaseId));

        String nodeId = first("/dbNodes" + inCompartment + "&dbSystemId=" + id);
        String vnicId = get("/dbNodes/" + nodeId).then().statusCode(200)
                .body("hostname", equalTo("dbhost"))
                .body("lifecycleState", equalTo("AVAILABLE"))
                .extract().path("vnicId");
        String address = get("/vnics/" + vnicId).then().statusCode(200)
                .body("subnetId", equalTo(network.subnetId())).extract().path("privateIp");
        get("/privateIps/" + get("/dbNodes/" + nodeId).path("hostIpId")).then().statusCode(200)
                .body("ipAddress", equalTo(address));
        get("/databases/" + databaseId).then()
                .body("connectionStrings.allConnectionStrings.cdbIpDefault", containsString("(HOST=" + address + ")"));
    }

    @Test
    void updateChangesTheSystemAndRefusesAnotherEtagWithAConflict() {
        String id = launched("it-update");
        Response updated = given().contentType("application/json")
                .body(Map.of("freeformTags", Map.of("team", "dba"), "dataStorageSizeInGBs", 512))
                .when().put(API + "/dbSystems/" + id);
        updated.then().statusCode(200).body("freeformTags.team", equalTo("dba"))
                .body("dataStorageSizeInGBs", equalTo(512));
        get("/workRequests/" + updated.getHeader("opc-work-request-id")).then()
                .body("operationType", equalTo("Scale Storage"))
                .body("resources[0].actionType", equalTo("UPDATED"));

        given().contentType("application/json").header("if-match", "wrong").body(Map.of("freeformTags", Map.of()))
                .when().put(API + "/dbSystems/" + id)
                .then().statusCode(409).body("code", equalTo("Conflict"));
        given().contentType("application/json").body(Map.of())
                .when().put(API + "/dbSystems/" + id)
                .then().statusCode(200).header("opc-work-request-id", nullValue());
    }

    @Test
    void terminateKeepsTheRecordsAndFreesTheSubnet() {
        String id = launched("it-terminate");
        String nodeId = first("/dbNodes?compartmentId=" + compartment + "&dbSystemId=" + id);
        given().when().delete(API + "/subnets/" + network.subnetId()).then().statusCode(409);

        given().when().delete(API + "/dbSystems/" + id).then().statusCode(204)
                .header("opc-work-request-id", notNullValue());
        get("/dbSystems/" + id).then().statusCode(200).body("lifecycleState", equalTo("TERMINATED"));
        get("/dbNodes/" + nodeId).then().statusCode(200).body("lifecycleState", equalTo("TERMINATED"));
        given().when().delete(API + "/subnets/" + network.subnetId()).then().statusCode(204);
    }

    @Test
    void aNodeStopsAndStarts() {
        String id = launched("it-node");
        String node = API + "/dbNodes/" + first("/dbNodes?compartmentId=" + compartment + "&dbSystemId=" + id);
        given().when().post(node + "?action=STOP").then().statusCode(200)
                .header("opc-work-request-id", notNullValue()).body("lifecycleState", equalTo("STOPPED"));
        given().when().post(node + "?action=STOP").then().statusCode(409).body("code", equalTo("IncorrectState"));
        get("/dbSystems/" + id).then().body("lifecycleState", equalTo("AVAILABLE"));
        given().when().post(node + "?action=START").then().statusCode(200)
                .body("lifecycleState", equalTo("AVAILABLE"));
        given().when().post(node + "?action=NOPE").then().statusCode(400)
                .body("message", equalTo("action must be one of [start, stop, reset, softreset]."));
        given().when().post(node).then().statusCode(400).body("code", equalTo("InvalidParameter"));
    }

    @Test
    void aSystemMovesToAnotherCompartmentWithItsHomeAndDatabase() {
        String target = TestCompartments.create("itdbsystemstarget");
        String id = launched("it-move");
        String move = API + "/dbSystems/" + id + "/actions/changeCompartment";
        given().contentType("application/json").body(Map.of("compartmentId", compartment)).when().post(move)
                .then().statusCode(400)
                .body("message", equalTo("Destination compartment should be different from source compartment."));
        given().contentType("application/json").body(Map.of("compartmentId", "ocid1.compartment.oc1..unknown"))
                .when().post(move).then().statusCode(404);
        given().contentType("application/json").body(Map.of()).when().post(move).then().statusCode(400)
                .body("message", equalTo("compartmentId is not available"));
        given().contentType("application/json").body(Map.of("compartmentId", target)).when().post(move)
                .then().statusCode(200).header("opc-work-request-id", notNullValue());
        get("/dbHomes?compartmentId=" + target + "&dbSystemId=" + id).then().body("$", hasSize(1));
        get("/dbSystems?compartmentId=" + compartment).then().body("id", not(hasItem(id)));
    }

    @Test
    void aDryRunIsRefusedAndChangesNothing() {
        given().contentType("application/json").header("opc-dry-run", "true").body(launchDetails("it-dry-launch"))
                .when().post(API + "/dbSystems")
                .then().statusCode(501).body("code", equalTo("MethodNotImplemented"));
        get("/dbSystems?compartmentId=" + compartment).then().statusCode(200)
                .body("displayName", not(hasItem("it-dry-launch")));

        String id = launched("it-dry-update");
        String etag = get("/dbSystems/" + id).getHeader("etag");
        Map<String, Object> tags = Map.of("freeformTags", Map.of("dry", "run"));
        given().contentType("application/json").header("opc-dry-run", "true").body(tags)
                .when().put(API + "/dbSystems/" + id)
                .then().statusCode(501).body("code", equalTo("MethodNotImplemented"));
        get("/dbSystems/" + id).then().header("etag", equalTo(etag)).body("freeformTags", equalTo(Map.of()));

        given().contentType("application/json").header("opc-dry-run", "false").body(tags)
                .when().put(API + "/dbSystems/" + id)
                .then().statusCode(200).body("freeformTags.dry", equalTo("run"));
    }

    @Test
    void listsNeedTheirParameters() {
        for (String path : List.of("/dbSystems", "/dbHomes", "/databases", "/dbNodes", "/dbSystemShapes",
                "/dbVersions")) {
            get(path).then().statusCode(400).body("message", equalTo("compartmentId is not available"));
            get(path + "?compartmentId=ocid1.compartment.oc1..unknown").then().statusCode(404);
        }
        get("/databases?compartmentId=" + compartment).then().statusCode(400)
                .body("code", equalTo("MissingParameter")).body("message", containsString("dbHomeId,systemId"));
        get("/dbNodes?compartmentId=" + compartment).then().statusCode(400)
                .body("code", equalTo("MissingParameter")).body("message", containsString("dbSystemId,vmClusterId"));
        get("/dbSystems?compartmentId=" + compartment + "&sortBy=NOPE").then().statusCode(400)
                .body("message", equalTo("ListDbSystemsSortByQueryParam NOPE is not valid"));
    }

    @Test
    void listsArePagedArrays() {
        String first = launched("it-page-a");
        String second = launched("it-page-b");
        Response page = get("/dbSystems?compartmentId=" + compartment + "&limit=1");
        page.then().statusCode(200).body("$", hasSize(1)).header("opc-next-page", notNullValue());
        get("/dbSystems?compartmentId=" + compartment + "&displayName=IT-PAGE-A").then().body("id", contains(first));
        get("/dbSystems?compartmentId=" + compartment).then()
                .body("findAll { it.displayName.startsWith('it-page') }.id", containsInAnyOrder(first, second));
    }

    @Test
    void shapesAndVersionsAreListed() {
        get("/dbSystemShapes?compartmentId=" + compartment).then().statusCode(200)
                .body("shape", contains("VM.BaseDB.x86")).body("[0].coreCountIncrement", equalTo(4));
        get("/dbVersions?compartmentId=" + compartment + "&storageManagement=LVM").then().statusCode(200)
                .body("version", hasItem("19.0.0.0")).body("version", not(hasItem("11.2.0.4")))
                .body("[0]", not(hasKey("isUpgradeSupported")));
        get("/dbVersions?compartmentId=" + compartment + "&dbSystemShape=VM.BaseDB.x86").then().statusCode(200)
                .body("version", hasItem("19.33.0.0.0"));
    }

    @Test
    void unknownIdsAreNotFoundAndMissingFieldsAreNamed() {
        for (String path : List.of("/dbSystems/", "/dbHomes/", "/databases/", "/dbNodes/")) {
            get(path + "ocid1.unknown.oc1.iad.nope").then().statusCode(404)
                    .body("code", equalTo("NotAuthorizedOrNotFound"));
        }
        given().contentType("application/json").when().post(API + "/dbSystems")
                .then().statusCode(400).body("code", equalTo("CannotParseRequest"));
        Map<String, Object> details = launchDetails("it-missing");
        details.remove("shape");
        launch(details).then().statusCode(400).body("code", equalTo("InvalidParameter"))
                .body("message", equalTo("shape cannot be null."));
    }
}
