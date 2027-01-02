package io.floci.oci.services.database;

import io.floci.oci.testing.TestCompartments;
import io.floci.oci.testing.TestNetworks;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** A Data Guard association over HTTP, from the create to the end of both systems. */
@QuarkusTest
class DataGuardRestIntegrationTest {

    private static final String API = "/20160918";
    private static final String PASSWORD = "FlociTest#12_ab";

    private static Response get(String path) {
        return given().when().get(API + path);
    }

    private static Response post(String path, Map<String, Object> body) {
        return given().contentType("application/json").body(body).when().post(API + path);
    }

    private static String primarySystem(String compartment, TestNetworks.Network network) {
        return post("/dbSystems", Map.of("compartmentId", compartment, "availabilityDomain", "FLOC:US-ASHBURN-AD-1",
                "subnetId", network.subnetId(), "shape", "VM.BaseDB.x86", "computeCount", 4, "hostname", "primary",
                "databaseEdition", "ENTERPRISE_EDITION", "dbSystemOptions", Map.of("storageManagement", "LVM"),
                "dbHome", Map.of("dbVersion", "19.0.0.0", "database",
                        Map.of("dbName", "ORCL", "adminPassword", PASSWORD))))
                .then().statusCode(200).extract().path("id");
    }

    private static Map<String, Object> standby(String subnetId) {
        return new HashMap<>(Map.of("creationType", "NewDbSystem", "databaseAdminPassword", PASSWORD,
                "protectionMode", "MAXIMUM_PERFORMANCE", "transportType", "ASYNC",
                "availabilityDomain", "FLOC:US-ASHBURN-AD-2", "subnetId", subnetId, "hostname", "standby",
                "computeModel", "ECPU"));
    }

    @Test
    void anAssociationLivesUntilItsStandbyIsTerminated() {
        String compartment = TestCompartments.create("itdataguard");
        TestNetworks.Network network = TestNetworks.create(compartment);
        String primaryId = primarySystem(compartment, network);
        String databaseId = get("/databases?compartmentId=" + compartment + "&systemId=" + primaryId).path("[0].id");
        String associations = "/databases/" + databaseId + "/dataGuardAssociations";
        get(associations).then().statusCode(200).body("$", hasSize(0));

        // A subnet of another VCN is refused by the real Networking service.
        post(associations, standby(TestNetworks.create(compartment).subnetId())).then().statusCode(400)
                .body("code", equalTo("InvalidParameter"));

        Response created = post(associations, standby(network.subnetId()));
        created.then().statusCode(200).header("etag", notNullValue()).body("lifecycleState", equalTo("AVAILABLE"))
                .body("role", equalTo("PRIMARY")).body("peerRole", equalTo("STANDBY"));
        assertFalse(created.asString().contains(PASSWORD));
        String id = created.path("id");
        String peerDatabaseId = created.path("peerDatabaseId");
        String peer = "/databases/" + peerDatabaseId + "/dataGuardAssociations/"
                + created.path("peerDataGuardAssociationId");
        String peerSystemId = created.path("peerDbSystemId");
        get("/workRequests/" + created.getHeader("opc-work-request-id")).then().statusCode(200)
                .body("status", equalTo("SUCCEEDED"))
                .body("resources.entityType", contains("primaryDBSystem", "dataGuardAssociation",
                        "standbyDBSystem"));
        get(associations).then().body("id", contains(id));
        get("/dbSystems/" + peerSystemId).then().statusCode(200).body("hostname", equalTo("standby"))
                .body("compartmentId", equalTo(compartment));

        given().contentType("application/json").header("if-match", created.getHeader("etag"))
                .body(Map.of("protectionMode", "MAXIMUM_AVAILABILITY", "transportType", "SYNC"))
                .when().put(API + associations + "/" + id).then().statusCode(200)
                .header("opc-work-request-id", notNullValue())
                .body("protectionMode", equalTo("MAXIMUM_AVAILABILITY"));
        given().contentType("application/json").header("if-match", created.getHeader("etag")).body(Map.of())
                .when().put(API + associations + "/" + id).then().statusCode(409).body("code", equalTo("Conflict"));

        Map<String, Object> password = Map.of("databaseAdminPassword", PASSWORD);
        for (String action : List.of("switchover", "failover", "reinstate")) {
            String path = associations + "/" + id + "/actions/" + action;
            given().contentType("application/json").header("if-match", "other").body(password)
                    .when().post(API + path).then().statusCode(409).body("code", equalTo("Conflict"));
            Response changed = post(path, password);
            // The old primary: a standby, then the primary again, then no longer something to reinstate.
            changed.then().statusCode("reinstate".equals(action) ? 409 : 200);
            if (!"reinstate".equals(action)) {
                assertEquals("switchover".equals(action) ? "STANDBY" : "PRIMARY", changed.path("role"));
            }
        }
        post(peer + "/actions/reinstate", password).then().statusCode(200).body("role", equalTo("STANDBY"));
        given().when().post(API + associations + "/" + id + "/actions/migrate").then().statusCode(501)
                .body("code", equalTo("MethodNotImplemented"));

        given().when().delete(API + "/dbSystems/" + primaryId).then().statusCode(409).body("code", equalTo("Conflict"));
        given().when().delete(API + "/dbSystems/" + peerSystemId).then().statusCode(204);
        get(associations + "/" + id).then().statusCode(200).body("lifecycleState", equalTo("TERMINATED"));
        get(peer).then().statusCode(200).body("lifecycleState", equalTo("TERMINATED"));
        given().when().delete(API + "/dbSystems/" + primaryId).then().statusCode(204);
    }
}
