package io.floci.oci.services.networking;

import io.floci.oci.testing.TestCompartments;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasEntry;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;

@QuarkusTest
class DrgRestIntegrationTest {

    private String compartment;

    @BeforeEach
    void createTestCompartment() {
        compartment = TestCompartments.create("itdrg");
    }

    private static ValidatableResponse post(String path, Map<String, ?> body) {
        return given().contentType("application/json").body(body).when().post("/20160918/" + path).then();
    }

    private static ValidatableResponse put(String path, Map<String, ?> body) {
        return given().contentType("application/json").body(body).when().put("/20160918/" + path).then();
    }

    private static ValidatableResponse get(String path) {
        return given().when().get("/20160918/" + path).then();
    }

    private static ValidatableResponse delete(String path) {
        return given().when().delete("/20160918/" + path).then();
    }

    private ValidatableResponse listAttachments(String... parameters) {
        RequestSpecification request = given().queryParam("compartmentId", compartment);
        for (int i = 0; i < parameters.length; i += 2) {
            request.queryParam(parameters[i], parameters[i + 1]);
        }
        return request.when().get("/20160918/drgAttachments").then().statusCode(200);
    }

    private String drg(String name) {
        return post("drgs", Map.of("compartmentId", compartment, "displayName", name))
                .statusCode(200).extract().path("id");
    }

    private String vcn(String cidr) {
        return post("vcns", Map.of("compartmentId", compartment, "cidrBlock", cidr))
                .statusCode(200).extract().path("id");
    }

    @Test
    void drgCrudRoundtrip() {
        String id = post("drgs", Map.of("compartmentId", compartment, "displayName", "hub",
                "freeformTags", Map.of("env", "it")))
                .statusCode(200)
                .header("etag", notNullValue())
                .body("lifecycleState", equalTo("AVAILABLE"))
                .body("compartmentId", equalTo(compartment))
                .body("timeCreated", notNullValue())
                .body("freeformTags", hasEntry("env", "it"))
                .body("defaultDrgRouteTables.vcn", startsWith("ocid1.drgroutetable."))
                .body("defaultDrgRouteTables.ipsecTunnel", startsWith("ocid1.drgroutetable."))
                .body("defaultExportDrgRouteDistributionId", startsWith("ocid1.drgroutedistribution."))
                .body("$", not(hasKey("systemTags")))
                .body("$", not(hasKey("drgRouteTableIds")))
                .extract().path("id");

        get("drgs/" + id).statusCode(200).header("etag", notNullValue()).body("displayName", equalTo("hub"));
        get("drgs?compartmentId=" + compartment).statusCode(200).body("id", contains(id));
        get("drgs/" + id + "/redundancyStatus").statusCode(200)
                .body("id", equalTo(id)).body("status", equalTo("NOT_AVAILABLE"));
        put("drgs/" + id, Map.of("displayName", "renamed")).statusCode(200).body("displayName", equalTo("renamed"));

        delete("drgs/" + id).statusCode(204);
        get("drgs/" + id).statusCode(404).body("code", equalTo("NotAuthorizedOrNotFound"));
        get("drgs/" + id + "/redundancyStatus").statusCode(404);
    }

    @Test
    void drgWithoutACompartmentIsNotFound() {
        post("drgs", Map.of()).statusCode(404).body("code", equalTo("NotAuthorizedOrNotFound"));
        get("drgs").statusCode(404).body("code", equalTo("NotAuthorizedOrNotFound"));
        get("vcns").statusCode(400).body("code", equalTo("MissingParameter"));
        post("drgs/" + drg("stays") + "/actions/changeCompartment", Map.of())
                .statusCode(404).body("code", equalTo("NotAuthorizedOrNotFound"));
    }

    @Test
    void movingADrgAnswersWithAWorkRequest() {
        String id = drg("moves");
        String target = TestCompartments.create("itdrgtarget");

        post("drgs/" + id + "/actions/changeCompartment", Map.of("compartmentId", target))
                .statusCode(202).header("opc-work-request-id", notNullValue()).header("etag", notNullValue());
        get("drgs/" + id).body("compartmentId", equalTo(target));
        post("drgs/" + id + "/actions/changeCompartment", Map.of("compartmentId", target))
                .statusCode(409).body("code", equalTo("IncorrectState"));
    }

    @Test
    void attachmentCrudRoundtrip() {
        String drgId = drg("hub");
        String vcnId = vcn("10.60.0.0/16");
        String drgTable = get("drgs/" + drgId).extract().path("defaultDrgRouteTables.vcn");

        String id = post("drgAttachments", Map.of("drgId", drgId, "freeformTags", Map.of("env", "it"),
                "networkDetails", Map.of("type", "VCN", "id", vcnId)))
                .statusCode(200)
                .header("etag", notNullValue())
                .body("lifecycleState", equalTo("ATTACHED"))
                .body("compartmentId", equalTo(compartment))
                .body("drgId", equalTo(drgId))
                .body("drgRouteTableId", equalTo(drgTable))
                .body("vcnId", equalTo(vcnId))
                .body("timeCreated", notNullValue())
                .body("freeformTags", hasEntry("env", "it"))
                .body("networkDetails.type", equalTo("VCN"))
                .body("networkDetails.id", equalTo(vcnId))
                .body("networkDetails.vcnRouteType", equalTo("SUBNET_CIDRS"))
                .body("isCrossTenancy", equalTo(false))
                .body("doesPreserveOriginalRoutesWithNat", equalTo(false))
                .body("$", hasKey("routeTableId")).body("routeTableId", nullValue())
                .body("$", hasKey("drgNatPolicyId")).body("drgNatPolicyId", nullValue())
                .body("$", hasKey("exportDrgRouteDistributionId")).body("exportDrgRouteDistributionId", nullValue())
                .extract().path("id");

        String table = post("routeTables", Map.of("compartmentId", compartment, "vcnId", vcnId,
                "routeRules", List.of())).statusCode(200).extract().path("id");
        put("drgAttachments/" + id, Map.of("displayName", "renamed", "routeTableId", table))
                .statusCode(200)
                .body("displayName", equalTo("renamed"))
                .body("routeTableId", equalTo(table))
                .body("networkDetails.routeTableId", equalTo(table));
        given().header("if-match", "stale").contentType("application/json").body(Map.of())
                .when().put("/20160918/drgAttachments/" + id)
                .then().statusCode(400).body("message", equalTo("Invalid ETag provided"));
        given().header("if-match", "stale").when().delete("/20160918/drgAttachments/" + id).then().statusCode(400);

        delete("drgs/" + drgId).statusCode(409).body("code", equalTo("IncorrectState"));
        delete("vcns/" + vcnId).statusCode(409).body("code", equalTo("IncorrectState"));
        delete("routeTables/" + table).statusCode(409).body("code", equalTo("Conflict"));

        delete("drgAttachments/" + id).statusCode(204);
        get("drgAttachments/" + id).statusCode(404).body("code", equalTo("NotAuthorizedOrNotFound"));
        delete("drgAttachments/" + id).statusCode(404);
        delete("routeTables/" + table).statusCode(204);
        delete("vcns/" + vcnId).statusCode(204);
        delete("drgs/" + drgId).statusCode(204);
    }

    @Test
    void listAttachmentsFiltersAndPages() {
        String drgA = drg("a");
        String drgB = drg("b");
        String vcnA = vcn("10.61.0.0/16");
        String vcnB = vcn("10.62.0.0/16");
        String first = post("drgAttachments", Map.of("drgId", drgA, "vcnId", vcnA, "displayName", "one"))
                .statusCode(200).extract().path("id");
        String second = post("drgAttachments", Map.of("drgId", drgB, "vcnId", vcnB, "displayName", "two"))
                .statusCode(200).extract().path("id");
        String tableB = get("drgs/" + drgB).extract().path("defaultDrgRouteTables.vcn");

        listAttachments().body("id", containsInAnyOrder(first, second));
        listAttachments("attachmentType", "ALL").body("id", containsInAnyOrder(first, second));
        listAttachments("attachmentType", "VCN", "sortBy", "DISPLAYNAME").body("id", contains(first, second));
        listAttachments("drgId", drgA).body("id", contains(first));
        listAttachments("vcnId", vcnB).body("id", contains(second));
        listAttachments("networkId", vcnB).body("id", contains(second));
        listAttachments("drgRouteTableId", tableB).body("id", contains(second));
        listAttachments("displayName", "one").body("id", contains(first));
        listAttachments("lifecycleState", "DETACHED").body("$", empty());
        listAttachments("attachmentType", "IPSEC_TUNNEL").body("$", empty());
        listAttachments("attachmentType", "NOPE").body("$", empty());
        listAttachments("drgId", "ocid1.drg.oc1.iad.unknown").body("$", empty());
        listAttachments("drgNatPolicyId", "ocid1.drgnatpolicy.oc1.iad.x").body("$", empty());

        String page = listAttachments("limit", "1", "sortBy", "DISPLAYNAME").body("id", contains(first))
                .header("opc-next-page", notNullValue()).extract().header("opc-next-page");
        listAttachments("limit", "1", "sortBy", "DISPLAYNAME", "page", page).body("id", contains(second))
                .header("opc-next-page", nullValue());

        get("drgAttachments").statusCode(400)
                .body("code", equalTo("InvalidParameter"))
                .body("message", equalTo("query param compartmentId must not be null"));
    }
}
