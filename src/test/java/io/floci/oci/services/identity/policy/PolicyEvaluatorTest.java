package io.floci.oci.services.identity.policy;

import io.floci.oci.services.identity.policy.PolicyEvaluator.Permission;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class PolicyEvaluatorTest {

    private static final Permission BUCKET_INSPECT = bucket("BUCKET_INSPECT", "inspect");
    private static final Permission BUCKET_READ = bucket("BUCKET_READ", "read");
    private static final Permission BUCKET_UPDATE = bucket("BUCKET_UPDATE", "use");
    private static final Permission BUCKET_DELETE = bucket("BUCKET_DELETE", "manage");
    private static final Permission OBJECT_DELETE =
            new Permission("OBJECT_DELETE", "objects", "object-family", "manage");

    private static final Map<String, List<String>> CALLER = Map.of(
            "request.operation", List.of("DeleteBucket"),
            "request.user.id", List.of("ocid1.user.oc1..alice"),
            "request.groups.name", List.of("Developers", "Auditors"),
            "request.groups.id", List.of("ocid1.group.oc1..dev", "ocid1.group.oc1..audit"),
            "target.compartment.id", List.of("ocid1.compartment.oc1..prod"));

    private static Permission bucket(String name, String verb) {
        return new Permission(name, "buckets", "object-family", verb);
    }

    private static boolean denies(String statement, Permission permission) {
        return PolicyEvaluator.denies(PolicyStatementParser.parse(statement).orElseThrow(), permission, CALLER);
    }

    @Test
    void denyOnAVerbCoversThatVerbAndTheHigherOnes() {
        assertTrue(denies("Deny any-user to manage buckets in tenancy", BUCKET_DELETE));
        assertFalse(denies("Deny any-user to manage buckets in tenancy", BUCKET_UPDATE));
        assertFalse(denies("Deny any-user to manage buckets in tenancy", BUCKET_READ));
        assertTrue(denies("Deny any-user to use buckets in tenancy", BUCKET_DELETE));
        assertTrue(denies("Deny any-user to use buckets in tenancy", BUCKET_UPDATE));
        assertFalse(denies("Deny any-user to use buckets in tenancy", BUCKET_READ));
        assertTrue(denies("Deny any-user to inspect buckets in tenancy", BUCKET_INSPECT));
        assertTrue(denies("Deny any-user to inspect buckets in tenancy", BUCKET_READ));
    }

    @Test
    void resourceTypeFamilyAndAllResourcesCoverThePermission() {
        assertTrue(denies("Deny any-user to manage object-family in tenancy", BUCKET_DELETE));
        assertTrue(denies("Deny any-user to manage all-resources in tenancy", BUCKET_DELETE));
        assertTrue(denies("Deny any-user to manage BUCKETS in tenancy", BUCKET_DELETE));
        assertFalse(denies("Deny any-user to manage objects in tenancy", BUCKET_DELETE));
        assertFalse(denies("Deny any-user to manage instance-family in tenancy", BUCKET_DELETE));
    }

    @Test
    void permissionListCoversOnlyThePermissionsItNames() {
        assertTrue(denies("Deny any-user to {BUCKET_DELETE, OBJECT_DELETE} in tenancy", BUCKET_DELETE));
        assertTrue(denies("Deny any-user to {bucket_delete} in tenancy", BUCKET_DELETE));
        assertFalse(denies("Deny any-user to {BUCKET_DELETE} in tenancy", BUCKET_READ));
    }

    @Test
    void allowStatementDeniesNothing() {
        assertFalse(denies("Allow any-user to manage buckets in tenancy", BUCKET_DELETE));
    }

    @Test
    void subjectNamesTheCallersGroupByNameOrById() {
        assertTrue(denies("Deny any-group to manage buckets in tenancy", BUCKET_DELETE));
        assertTrue(denies("Deny group developers to manage buckets in tenancy", BUCKET_DELETE));
        assertTrue(denies("Deny group Admins, Auditors to manage buckets in tenancy", BUCKET_DELETE));
        assertTrue(denies("Deny group id ocid1.group.oc1..dev to manage buckets in tenancy", BUCKET_DELETE));
        assertFalse(denies("Deny group Admins to manage buckets in tenancy", BUCKET_DELETE));
        assertFalse(denies("Deny group id ocid1.group.oc1..other to manage buckets in tenancy", BUCKET_DELETE));
        assertFalse(denies("Deny dynamic-group Developers to manage buckets in tenancy", BUCKET_DELETE));
        assertFalse(denies("Deny service objectstorage to manage buckets in tenancy", BUCKET_DELETE));
    }

    @Test
    void conditionComparesValuesAndPatternsWithoutCase() {
        String deny = "Deny any-user to manage buckets in tenancy where ";
        assertTrue(denies(deny + "request.operation = 'DeleteBucket'", BUCKET_DELETE));
        assertTrue(denies(deny + "request.operation = 'deletebucket'", BUCKET_DELETE));
        assertFalse(denies(deny + "request.operation = 'CreateBucket'", BUCKET_DELETE));
        assertTrue(denies(deny + "request.operation = /Delete*/", BUCKET_DELETE));
        assertTrue(denies(deny + "request.operation = /*bucket/", BUCKET_DELETE));
        assertFalse(denies(deny + "request.operation != /Delete*/", BUCKET_DELETE));
        assertTrue(denies(deny + "request.operation != /List*/", BUCKET_DELETE));
        assertTrue(denies(deny + "request.operation in ('CreateBucket', 'DeleteBucket')", BUCKET_DELETE));
        assertFalse(denies(deny + "request.operation not in ('CreateBucket', 'DeleteBucket')", BUCKET_DELETE));
        assertTrue(denies(deny + "request.permission = 'BUCKET_DELETE'", BUCKET_DELETE));
        assertFalse(denies(deny + "request.permission != /BUCKET_*/", BUCKET_DELETE));
    }

    @Test
    void conditionOnAVariableTheRequestLacksIsFalse() {
        String deny = "Deny any-user to manage buckets in tenancy where ";
        assertFalse(denies(deny + "request.nosuchvariable = 'x'", BUCKET_DELETE));
        assertFalse(denies(deny + "request.nosuchvariable != 'x'", BUCKET_DELETE));
        assertFalse(denies(deny + "all {request.operation = 'DeleteBucket', request.nosuchvariable != 'x'}",
                BUCKET_DELETE));
        assertTrue(denies(deny + "any {request.operation = 'DeleteBucket', request.nosuchvariable != 'x'}",
                BUCKET_DELETE));
        assertFalse(denies(deny + "request.operation", BUCKET_DELETE));
        assertFalse(denies(deny + "request.utc-timestamp before '2030-01-01T00:00Z'", BUCKET_DELETE));
    }

    @Test
    void notEqualOnTheCallersGroupsExcludesAMember() {
        String deny = "Deny any-user to manage buckets in tenancy where ";
        assertFalse(denies(deny + "request.groups.name != 'Auditors'", BUCKET_DELETE));
        assertTrue(denies(deny + "request.groups.name != 'BreakGlass'", BUCKET_DELETE));
        assertFalse(denies(deny + "request.groups.id not in ('ocid1.group.oc1..x', 'ocid1.group.oc1..dev')",
                BUCKET_DELETE));
    }

    @Test
    void operationDenyWithIdentityAndCompartmentExclusions() {
        String deny = "Deny any-user to manage buckets in tenancy where all { request.operation = 'DeleteBucket', "
                + "request.operation != /List*/, request.operation != /Get*/, request.groups.name != '%s', "
                + "target.compartment.id != '%s' }";
        assertTrue(denies(deny.formatted("BreakGlass", "ocid1.compartment.oc1..sandbox"), BUCKET_DELETE));
        assertFalse(denies(deny.formatted("Developers", "ocid1.compartment.oc1..sandbox"), BUCKET_DELETE));
        assertFalse(denies(deny.formatted("BreakGlass", "ocid1.compartment.oc1..prod"), BUCKET_DELETE));
        assertFalse(denies(deny.formatted("BreakGlass", "ocid1.compartment.oc1..sandbox"), OBJECT_DELETE));
    }

    @Test
    void nestedBlocksCombine() {
        String deny = "Deny any-user to manage buckets in tenancy where all { request.operation = 'DeleteBucket', "
                + "any { request.user.id = 'ocid1.user.oc1..bob', request.groups.name = '%s' } }";
        assertTrue(denies(deny.formatted("Developers"), BUCKET_DELETE));
        assertFalse(denies(deny.formatted("Admins"), BUCKET_DELETE));
    }
}
