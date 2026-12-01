package io.floci.oci.services.identity;

import io.floci.oci.core.tenancy.TenancyRegistry;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;

@QuarkusTest
@TestMethodOrder(MethodOrderer.MethodName.class)
class IdentityRestIntegrationTest {

    private static final String TENANCY =
            "ocid1.tenancy.oc1..flocitesttenancy00000000000000000000000000000000000000000";
    private static final String OTHER_TENANCY = "ocid1.tenancy.oc1..itothertenancy";

    @Inject
    TenancyRegistry tenancies;

    private static String signedAs(String tenancyId) {
        return "Signature version=\"1\",keyId=\"" + tenancyId + "/ocid1.user.oc1..ituser/aa:bb\","
                + "algorithm=\"rsa-sha256\",headers=\"date (request-target) host\","
                + "signature=\"ZmFrZXNpZ25hdHVyZQ==\"";
    }

    @Test
    void compartmentCrudRoundtrip() {
        String id = given()
                .contentType("application/json")
                .body(Map.of("compartmentId", TENANCY,
                        "name", "it-compartment-" + System.nanoTime(),
                        "description", "integration test"))
            .when()
                .post("/20160918/compartments")
            .then()
                .statusCode(200)
                .header("etag", notNullValue())
                .header("opc-request-id", notNullValue())
                .body("id", startsWith("ocid1.compartment.oc1.."))
                .body("lifecycleState", equalTo("ACTIVE"))
                .extract().path("id");

        given()
            .when().get("/20160918/compartments/" + id)
            .then()
                .statusCode(200)
                .header("etag", notNullValue())
                .body("id", equalTo(id));

        // Lists are bare JSON arrays.
        given()
            .queryParam("compartmentId", TENANCY)
            .when().get("/20160918/compartments")
            .then()
                .statusCode(200)
                .body("size()", greaterThanOrEqualTo(1))
                .body("[0].id", startsWith("ocid1.compartment"));

        // Async delete: 202 + opc-work-request-id, pollable to SUCCEEDED.
        String workRequestId = given()
            .when().delete("/20160918/compartments/" + id)
            .then()
                .statusCode(202)
                .header("opc-work-request-id", startsWith("ocid1.coreservicesworkrequest"))
                .extract().header("opc-work-request-id");

        given()
            .when().get("/20160918/workRequests/" + workRequestId)
            .then()
                .statusCode(200)
                .body("status", equalTo("SUCCEEDED"))
                .body("operationType", equalTo("DELETE_COMPARTMENT"))
                .body("resources[0].identifier", equalTo(id));

        given()
            .when().get("/20160918/compartments/" + id)
            .then()
                .statusCode(200)
                .body("lifecycleState", equalTo("DELETED"));
    }

    @Test
    void userGroupMembershipRoundtrip() {
        String suffix = String.valueOf(System.nanoTime());
        String userId = given()
                .contentType("application/json")
                .body(Map.of("name", "it-user-" + suffix, "description", "u",
                        "email", "u@example.com"))
            .when().post("/20160918/users")
            .then().statusCode(200)
                .body("isMfaActivated", equalTo(false))
                .body("compartmentId", equalTo(TENANCY))
                .extract().path("id");

        String groupId = given()
                .contentType("application/json")
                .body(Map.of("name", "it-group-" + suffix, "description", "g"))
            .when().post("/20160918/groups")
            .then().statusCode(200).extract().path("id");

        String membershipId = given()
                .contentType("application/json")
                .body(Map.of("userId", userId, "groupId", groupId))
            .when().post("/20160918/userGroupMemberships")
            .then().statusCode(200)
                .body("userId", equalTo(userId))
                .body("groupId", equalTo(groupId))
                .extract().path("id");

        given()
            .queryParam("compartmentId", TENANCY)
            .queryParam("userId", userId)
            .when().get("/20160918/userGroupMemberships")
            .then().statusCode(200).body("size()", equalTo(1));

        given().when().delete("/20160918/userGroupMemberships/" + membershipId)
            .then().statusCode(204);
        given().when().delete("/20160918/users/" + userId).then().statusCode(204);
        given().when().delete("/20160918/groups/" + groupId).then().statusCode(204);
    }

    @Test
    void policyValidationAndRoundtrip() {
        given()
            .contentType("application/json")
            .body(Map.of("compartmentId", TENANCY, "name", "it-policy-bad", "description", "d"))
            .when().post("/20160918/policies")
            .then()
                .statusCode(400)
                .body("code", equalTo("InvalidParameter"));

        String id = given()
                .contentType("application/json")
                .body(Map.of("compartmentId", TENANCY,
                        "name", "it-policy-" + System.nanoTime(),
                        "description", "d",
                        "statements", List.of(
                                "Allow group admins to manage all-resources in tenancy")))
            .when().post("/20160918/policies")
            .then().statusCode(200)
                .body("statements", hasSize(1))
                .extract().path("id");

        given()
            .contentType("application/json")
            .body(Map.of("statements", List.of("this is not a policy statement")))
            .when().put("/20160918/policies/" + id)
            .then()
                .statusCode(400)
                .header("opc-request-id", notNullValue())
                .body("code", equalTo("InvalidParameter"))
                .body("message", equalTo("Failed to parse policy due to an issue with token: this at character: 0"));
        given().when().get("/20160918/policies/" + id)
            .then().statusCode(200)
                .body("statements[0]", equalTo("Allow group admins to manage all-resources in tenancy"));

        given().when().delete("/20160918/policies/" + id).then().statusCode(204);
    }

    @Test
    void policyWithInvalidStatementIs400() {
        given()
            .contentType("application/json")
            .body(Map.of("compartmentId", TENANCY, "name", "it-policy-syntax", "description", "d",
                    "statements", List.of("Allow group admins to manage all-resources in tenancy",
                            "Allow group admins to destroy all-resources in tenancy")))
            .when().post("/20160918/policies")
            .then()
                .statusCode(400)
                .header("opc-request-id", notNullValue())
                .body("code", equalTo("InvalidParameter"))
                .body("message",
                        equalTo("no permissions found for metaverb: destroy and resource-kind: all-resources"));
    }

    @Test
    void denyStatementWithConditionsIsStoredVerbatim() {
        String statement = "Deny any-user to manage buckets in tenancy where all { "
                + "request.operation = 'DeleteBucket', request.operation != /List*/ }";
        String id = given()
                .contentType("application/json")
                .body(Map.of("compartmentId", TENANCY, "name", "it-policy-deny-" + System.nanoTime(),
                        "description", "d", "statements", List.of(statement)))
            .when().post("/20160918/policies")
            .then().statusCode(200)
                .body("statements[0]", equalTo(statement))
                .extract().path("id");

        given().when().delete("/20160918/policies/" + id).then().statusCode(204);
    }

    @Test
    void staleIfMatchIs412WithOciErrorBody() {
        String id = given()
                .contentType("application/json")
                .body(Map.of("name", "it-user-etag-" + System.nanoTime(), "description", "u"))
            .when().post("/20160918/users")
            .then().statusCode(200).extract().path("id");

        given()
            .contentType("application/json")
            .header("if-match", "stale-etag")
            .body(Map.of("description", "updated"))
            .when().put("/20160918/users/" + id)
            .then()
                .statusCode(412)
                .body("code", equalTo("NoEtagMatch"))
                .body("message", notNullValue());

        given().when().delete("/20160918/users/" + id).then().statusCode(204);
    }

    @Test
    void missingResourceIsNotAuthorizedOrNotFound() {
        given()
            .when().get("/20160918/users/ocid1.user.oc1..doesnotexist")
            .then()
                .statusCode(404)
                .body("code", equalTo("NotAuthorizedOrNotFound"));
    }

    @Test
    void referenceDataEndpoints() {
        given().queryParam("compartmentId", TENANCY)
            .when().get("/20160918/availabilityDomains")
            .then().statusCode(200).body("size()", equalTo(3))
                .body("[0].name", notNullValue());

        given().when().get("/20160918/regions")
            .then().statusCode(200)
                .body("find { it.key == 'IAD' }.name", equalTo("us-ashburn-1"))
                .body("find { it.key == 'GRU' }.name", equalTo("sa-saopaulo-1"))
                .body("find { it.name == 'uk-gov-london-1' }", nullValue());

        given().when().get("/20160918/tenancies/" + TENANCY)
            .then().statusCode(200).body("id", equalTo(TENANCY));

        given().when().get("/20160918/tenancies/" + TENANCY + "/regionSubscriptions")
            .then().statusCode(200)
                .body("[0].status", equalTo("READY"))
                .body("[0].isHomeRegion", equalTo(true));
    }

    @Test
    void listPaginationUsesOpcNextPageHeader() {
        String marker = "it-page-" + System.nanoTime();
        for (int i = 0; i < 3; i++) {
            given()
                .contentType("application/json")
                .body(Map.of("name", marker + "-" + i, "description", "g"))
                .when().post("/20160918/groups")
                .then().statusCode(200);
        }

        String nextPage = given()
                .queryParam("compartmentId", TENANCY)
                .queryParam("limit", 2)
            .when().get("/20160918/groups")
            .then().statusCode(200)
                .body("size()", equalTo(2))
                .header("opc-next-page", notNullValue())
                .extract().header("opc-next-page");

        given()
            .queryParam("compartmentId", TENANCY)
            .queryParam("limit", 2)
            .queryParam("page", nextPage)
            .when().get("/20160918/groups")
            .then().statusCode(200)
                .body("size()", greaterThanOrEqualTo(1));
    }

    @Test
    void signedTenancyScopesIdentity() {
        String auth = signedAs(OTHER_TENANCY);

        given().header("Authorization", auth)
            .when().get("/20160918/tenancies/" + OTHER_TENANCY)
            .then()
                .statusCode(200)
                .header("opc-request-id", notNullValue())
                .body("id", equalTo(OTHER_TENANCY));

        given().header("Authorization", auth)
            .when().get("/20160918/compartments/" + OTHER_TENANCY)
            .then().statusCode(200).body("id", equalTo(OTHER_TENANCY));

        given().header("Authorization", auth)
            .when().get("/20160918/tenancies/" + OTHER_TENANCY + "/regionSubscriptions")
            .then().statusCode(200).body("[0].isHomeRegion", equalTo(true));

        String userId = given().header("Authorization", auth)
                .contentType("application/json")
                .body(Map.of("name", "it-tenant-user-" + System.nanoTime(), "description", "u"))
            .when().post("/20160918/users")
            .then()
                .statusCode(200)
                .body("compartmentId", equalTo(OTHER_TENANCY))
                .extract().path("id");

        given().when().get("/20160918/users/" + userId)
            .then()
                .statusCode(404)
                .body("code", equalTo("NotAuthorizedOrNotFound"));

        given().header("Authorization", auth)
            .when().get("/20160918/tenancies/" + TENANCY)
            .then()
                .statusCode(404)
                .body("code", equalTo("NotAuthorizedOrNotFound"));
    }

    @Test
    void faultDomainsAreABareArrayPerAvailabilityDomain() {
        String ad = given().queryParam("compartmentId", TENANCY)
            .when().get("/20160918/availabilityDomains")
            .then().statusCode(200).extract().path("[0].name");

        given().queryParam("compartmentId", TENANCY).queryParam("availabilityDomain", ad)
            .when().get("/20160918/faultDomains")
            .then()
                .statusCode(200)
                .header("opc-request-id", notNullValue())
                .body("size()", equalTo(3))
                .body("[0].name", equalTo("FAULT-DOMAIN-1"))
                .body("[0].availabilityDomain", equalTo(ad));

        given().queryParam("compartmentId", TENANCY)
            .when().get("/20160918/faultDomains")
            .then().statusCode(400).body("code", equalTo("MissingParameter"));
    }

    @Test
    void createRegionSubscriptionReturnsTheSubscription() {
        given().contentType("application/json").body(Map.of("regionKey", "FRA"))
            .when().post("/20160918/tenancies/" + TENANCY + "/regionSubscriptions")
            .then()
                .statusCode(200)
                .header("opc-request-id", notNullValue())
                .body("regionKey", equalTo("FRA"))
                .body("regionName", equalTo("eu-frankfurt-1"))
                .body("status", equalTo("READY"))
                .body("isHomeRegion", equalTo(false));

        given().when().get("/20160918/tenancies/" + TENANCY + "/regionSubscriptions")
            .then().statusCode(200)
                .body("regionKey", hasItems("IAD", "FRA"));

        given().contentType("application/json").body(Map.of("regionKey", "FRA"))
            .when().post("/20160918/tenancies/" + TENANCY + "/regionSubscriptions")
            .then().statusCode(409).body("code", equalTo("Conflict"));
    }

    @Test
    void moveAndRecoverCompartment() {
        String suffix = String.valueOf(System.nanoTime());
        String src = createCompartment(TENANCY, "it-move-src-" + suffix);
        String dst = createCompartment(TENANCY, "it-move-dst-" + suffix);

        given().contentType("application/json").body(Map.of("targetCompartmentId", dst))
            .when().post("/20160918/compartments/" + src + "/actions/moveCompartment")
            .then()
                .statusCode(202)
                .header("opc-work-request-id", startsWith("ocid1.coreservicesworkrequest"));

        given().queryParam("compartmentId", dst).queryParam("name", "it-move-src-" + suffix)
            .when().get("/20160918/compartments")
            .then().statusCode(200)
                .body("size()", equalTo(1))
                .body("[0].id", equalTo(src));

        given().when().delete("/20160918/compartments/" + src).then().statusCode(202);

        given().when().post("/20160918/compartments/" + src + "/actions/recoverCompartment")
            .then()
                .statusCode(200)
                .header("etag", notNullValue())
                .body("lifecycleState", equalTo("ACTIVE"));

        given().when().post("/20160918/compartments/" + src + "/actions/recoverCompartment")
            .then().statusCode(409).body("code", equalTo("Conflict"));
    }

    @Test
    void listCompartmentsRejectsSubtreeBelowTheTenancy() {
        String parent = createCompartment(TENANCY, "it-subtree-" + System.nanoTime());

        given().queryParam("compartmentId", parent).queryParam("compartmentIdInSubtree", true)
            .when().get("/20160918/compartments")
            .then().statusCode(400).body("code", equalTo("InvalidParameter"));
    }

    private static String createCompartment(String parentId, String name) {
        return given()
                .contentType("application/json")
                .body(Map.of("compartmentId", parentId, "name", name, "description", "it"))
            .when()
                .post("/20160918/compartments")
            .then()
                .statusCode(200)
                .extract().path("id");
    }

    @Test
    void tenancyReportsItsOwnHomeRegion() {
        String child = tenancies.registerChild(TENANCY, "phoenix-home", "us-phoenix-1").getId();

        given().header("Authorization", signedAs(child))
            .when().get("/20160918/tenancies/" + child)
            .then().statusCode(200)
                .header("opc-request-id", notNullValue())
                .body("id", equalTo(child))
                .body("name", equalTo("phoenix-home"))
                .body("homeRegionKey", equalTo("PHX"));

        given().header("Authorization", signedAs(child))
            .when().get("/20160918/tenancies/" + child + "/regionSubscriptions")
            .then().statusCode(200)
                .body("[0].regionName", equalTo("us-phoenix-1"))
                .body("[0].isHomeRegion", equalTo(true));

        given().when().get("/20160918/tenancies/" + TENANCY)
            .then().statusCode(200).body("homeRegionKey", equalTo("IAD"));
    }

    @Test
    void compartmentNestedSevenLevelsDeepIsInvalid() {
        String parent = TENANCY;
        for (int level = 1; level <= 6; level++) {
            parent = given().contentType("application/json")
                    .body(Map.of("compartmentId", parent, "name", "depth-" + level + "-" + System.nanoTime(),
                            "description", "nested"))
                .when().post("/20160918/compartments")
                .then().statusCode(200).extract().path("id");
        }
        given().contentType("application/json")
                .body(Map.of("compartmentId", parent, "name", "depth-7", "description", "too deep"))
            .when().post("/20160918/compartments")
            .then().statusCode(400)
                .header("opc-request-id", notNullValue())
                .body("code", equalTo("InvalidParameter"))
                .body("message", equalTo("Compartments can be nested at most 6 levels below the tenancy;"
                        + " this would place one at level 7."));
    }
}
