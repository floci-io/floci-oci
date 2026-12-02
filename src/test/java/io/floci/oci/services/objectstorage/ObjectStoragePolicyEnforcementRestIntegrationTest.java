package io.floci.oci.services.objectstorage;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;

@QuarkusTest
@TestProfile(ObjectStoragePolicyEnforcementRestIntegrationTest.EnforcementProfile.class)
class ObjectStoragePolicyEnforcementRestIntegrationTest {

    private static final String TENANCY =
            "ocid1.tenancy.oc1..flocitesttenancy00000000000000000000000000000000000000000";
    private static final String NS = "floci-test";
    private static final Map<String, Object> PAR = Map.of("name", "share", "accessType", "ObjectRead",
            "timeExpires", "2999-01-01T00:00:00Z", "objectName", "item");

    private static String admin;
    private static String alice;
    private static String breakGlassMember;
    private static String sandbox;
    private static String sandboxName;

    private final List<String> policies = new ArrayList<>();

    public static class EnforcementProfile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci-oci.auth.policy-enforcement", "true");
        }
    }

    private static RequestSpecification as(String userId) {
        return given().contentType("application/json")
                .header("Authorization", "Signature version=\"1\",keyId=\"" + TENANCY + "/" + userId + "/aa:bb\","
                        + "algorithm=\"rsa-sha256\",headers=\"date (request-target) host\","
                        + "signature=\"ZmFrZXNpZ25hdHVyZQ==\"");
    }

    private static String create(String path, Map<String, Object> body) {
        return given().contentType("application/json").body(body)
            .when().post("/20160918/" + path)
            .then().statusCode(200)
                .extract().path("id");
    }

    private static String userIn(String name, String groupName) {
        String user = create("users", Map.of("name", name + "-" + System.nanoTime(), "description", "d"));
        String group = create("groups", Map.of("name", groupName, "description", "d"));
        create("userGroupMemberships", Map.of("userId", user, "groupId", group));
        return user;
    }

    @BeforeEach
    void createCallersOnce() {
        if (admin == null) {
            admin = userIn("admin", "Administrators");
            alice = userIn("alice", "Developers");
            breakGlassMember = userIn("carol", "BreakGlass");
            sandboxName = "sandbox-" + System.nanoTime();
            sandbox = create("compartments",
                    Map.of("compartmentId", TENANCY, "name", sandboxName, "description", "d"));
        }
    }

    @AfterEach
    void deletePolicies() {
        policies.forEach(id -> given().when().delete("/20160918/policies/" + id).then().statusCode(204));
    }

    private void policy(String... statements) {
        policies.add(create("policies", Map.of("compartmentId", TENANCY, "name", "p-" + System.nanoTime(),
                "description", "d", "statements", List.of(statements))));
    }

    private String bucketIn(String compartmentId) {
        String name = "enforced-" + System.nanoTime();
        as(admin).body(Map.of("name", name, "compartmentId", compartmentId))
            .when().post("/n/" + NS + "/b")
            .then().statusCode(200);
        return name;
    }

    private static String bucketPath(String bucket) {
        return "/n/" + NS + "/b/" + bucket;
    }

    @Test
    void denyRefusesTheOperationItNamesAndLeavesTheOthersAllowed() {
        String bucket = bucketIn(TENANCY);
        policy("Deny any-user to manage buckets in tenancy where all { request.operation = 'DeleteBucket', "
                + "request.operation != /List*/, request.operation != /Get*/ }");

        as(alice).when().delete(bucketPath(bucket))
            .then().statusCode(404)
                .header("opc-request-id", notNullValue())
                .body("code", equalTo("BucketNotFound"))
                .body("message", equalTo("Either the bucket named '" + bucket
                        + "' does not exist in the namespace '" + NS + "' or you are not authorized to access it"));
        as(alice).when().get(bucketPath(bucket)).then().statusCode(200);
        as(alice).body(Map.of("metadata", Map.of("k", "v"))).when().post(bucketPath(bucket)).then().statusCode(200);
        given().when().delete(bucketPath(bucket)).then().statusCode(404);
    }

    @Test
    void administratorsAndExcludedGroupsAreNotRefused() {
        String forAdmin = bucketIn(TENANCY);
        String forBreakGlass = bucketIn(TENANCY);
        policy("Deny any-user to manage buckets in tenancy where all { request.operation = 'DeleteBucket', "
                + "request.groups.name != 'BreakGlass' }");

        as(alice).when().delete(bucketPath(forAdmin)).then().statusCode(404);
        as(breakGlassMember).when().delete(bucketPath(forBreakGlass)).then().statusCode(204);
        as(admin).when().delete(bucketPath(forAdmin)).then().statusCode(204);
    }

    @Test
    void excludedCompartmentIsNotRefused() {
        String inTenancy = bucketIn(TENANCY);
        String inSandbox = bucketIn(sandbox);
        policy("Deny any-user to manage buckets in tenancy where all { request.operation = 'DeleteBucket', "
                + "target.compartment.id != '" + sandbox + "' }");

        as(alice).when().delete(bucketPath(inSandbox)).then().statusCode(204);
        as(alice).when().delete(bucketPath(inTenancy)).then().statusCode(404);
    }

    @Test
    void statementInACompartmentCoversItAndTheCompartmentsBelow() {
        String child = create("compartments",
                Map.of("compartmentId", sandbox, "name", "child-" + System.nanoTime(), "description", "d"));
        String inTenancy = bucketIn(TENANCY);
        String inSandbox = bucketIn(sandbox);
        String inChild = bucketIn(child);
        policy("Deny any-user to manage buckets in compartment " + sandboxName);

        as(alice).when().delete(bucketPath(inSandbox)).then().statusCode(404);
        as(alice).when().delete(bucketPath(inChild)).then().statusCode(404);
        as(alice).when().delete(bucketPath(inTenancy)).then().statusCode(204);
    }

    @Test
    void deletingThePolicyLiftsTheDeny() {
        String bucket = bucketIn(TENANCY);
        policy("Deny group Developers to manage buckets in tenancy");
        as(alice).when().delete(bucketPath(bucket)).then().statusCode(404);

        deletePolicies();
        policies.clear();

        as(alice).when().delete(bucketPath(bucket)).then().statusCode(204);
    }

    @Test
    void createAndListAreJudgedInTheCompartmentTheyName() {
        policy("Deny any-user to inspect buckets in compartment " + sandboxName);

        String refused = "refused-" + System.nanoTime();
        as(alice).body(Map.of("name", refused, "compartmentId", sandbox))
            .when().post("/n/" + NS + "/b")
            .then().statusCode(409)
                .body("code", equalTo("BucketAlreadyExists"))
                .body("message", equalTo("Either the bucket '" + refused
                        + "' already exists or you are not authorized to create it"));
        as(alice).when().get("/n/" + NS + "/b?compartmentId=" + sandbox)
            .then().statusCode(404)
                .body("code", equalTo("NotAuthorizedOrNotFound"));
        as(alice).when().get("/n/" + NS + "/b?compartmentId=" + TENANCY).then().statusCode(200);
        as(alice).body(Map.of("name", "allowed-" + System.nanoTime(), "compartmentId", TENANCY))
            .when().post("/n/" + NS + "/b")
            .then().statusCode(200);
    }

    @Test
    void operationPatternOnTheFamilyRefusesCreateBucketAndLeavesGetNamespaceAllowed() {
        policy("Deny any-user to manage object-family in tenancy where all { request.operation = /*CreateBucket*/, "
                + "request.operation != /List*/, request.operation != /Get*/ }");

        as(alice).body(Map.of("name", "refused-" + System.nanoTime(), "compartmentId", TENANCY))
            .when().post("/n/" + NS + "/b")
            .then().statusCode(409)
                .body("code", equalTo("BucketAlreadyExists"));
        as(alice).when().get("/n").then().statusCode(200);
    }

    @Test
    void inspectDenyRefusesObjectReadsAndManageDenyLeavesThemAllowed() {
        String bucket = bucketIn(sandbox);
        String object = bucketPath(bucket) + "/o/item";
        as(admin).contentType("text/plain").body("v1").when().put(object).then().statusCode(200);

        policy("Deny group Developers to inspect object-family in compartment " + sandboxName);
        as(alice).when().get(object).then().statusCode(404);
        as(alice).when().head(object).then().statusCode(404);
        as(alice).when().get(bucketPath(bucket) + "/o")
            .then().statusCode(404)
                .body("code", equalTo("BucketNotFound"));
        as(breakGlassMember).when().get(object).then().statusCode(200);

        deletePolicies();
        policies.clear();
        policy("Deny group Developers to manage object-family in compartment " + sandboxName);
        as(alice).when().get(object).then().statusCode(200);
        as(alice).when().head(object).then().statusCode(200);
        as(alice).when().get(bucketPath(bucket) + "/o").then().statusCode(200);
        as(alice).body(PAR).when().post(bucketPath(bucket) + "/p")
            .then().statusCode(404)
                .body("code", equalTo("BucketNotFound"));
    }

    @Test
    void permissionListWithOperationExclusionsRefusesOnlyCreatingAPreauthenticatedRequest() {
        String bucket = bucketIn(sandbox);
        String existing = as(alice).body(PAR).when().post(bucketPath(bucket) + "/p")
            .then().statusCode(200)
                .extract().path("id");
        policy("Deny any-user to { PAR_MANAGE } in compartment " + sandboxName + " where all { "
                + "request.operation != /Get*/, request.operation != /List*/, request.operation != /Delete*/ }");

        as(alice).body(PAR).when().post(bucketPath(bucket) + "/p")
            .then().statusCode(404)
                .body("code", equalTo("BucketNotFound"));
        as(alice).contentType("text/plain").body("v1").when().put(bucketPath(bucket) + "/o/item")
            .then().statusCode(200);
        as(alice).when().delete(bucketPath(bucket) + "/p/" + existing).then().statusCode(204);
    }

    @Test
    void putObjectNeedsCreateForANewObjectAndOverwriteForAnExistingOne() {
        String bucket = bucketIn(TENANCY);
        as(admin).contentType("text/plain").body("v1").when().put(bucketPath(bucket) + "/o/existing")
            .then().statusCode(200);
        policy("Deny any-user to {OBJECT_CREATE} in tenancy");

        as(alice).contentType("text/plain").body("v2").when().put(bucketPath(bucket) + "/o/existing")
            .then().statusCode(200);
        as(alice).contentType("text/plain").body("v1").when().put(bucketPath(bucket) + "/o/new")
            .then().statusCode(404)
                .body("code", equalTo("BucketNotFound"));
    }

    @Test
    void headObjectIsRefusedOnlyWhenBothOfItsPermissionsAre() {
        String bucket = bucketIn(TENANCY);
        as(admin).contentType("text/plain").body("v1").when().put(bucketPath(bucket) + "/o/item")
            .then().statusCode(200);

        policy("Deny any-user to {OBJECT_INSPECT} in tenancy");
        as(alice).when().head(bucketPath(bucket) + "/o/item").then().statusCode(200);

        policy("Deny any-user to {OBJECT_READ} in tenancy");
        as(alice).when().head(bucketPath(bucket) + "/o/item").then().statusCode(404);
    }
}
