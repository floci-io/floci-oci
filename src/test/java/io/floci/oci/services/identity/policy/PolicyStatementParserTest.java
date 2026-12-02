package io.floci.oci.services.identity.policy;

import io.floci.oci.core.common.OciException;
import io.floci.oci.services.identity.policy.PolicyStatementParser.Effect;
import io.floci.oci.services.identity.policy.PolicyStatementParser.Group;
import io.floci.oci.services.identity.policy.PolicyStatementParser.Location;
import io.floci.oci.services.identity.policy.PolicyStatementParser.Match;
import io.floci.oci.services.identity.policy.PolicyStatementParser.Principal;
import io.floci.oci.services.identity.policy.PolicyStatementParser.Statement;
import io.floci.oci.services.identity.policy.PolicyStatementParser.Subject;
import io.floci.oci.services.identity.policy.PolicyStatementParser.SubjectKind;
import io.floci.oci.services.identity.policy.PolicyStatementParser.Value;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PolicyStatementParserTest {

    private static Statement parse(String statement) {
        return PolicyStatementParser.parse(statement).orElseThrow();
    }

    @Test
    void allowGroupVerbResourceInTenancy() {
        assertEquals(new Statement(Effect.ALLOW,
                        new Subject(SubjectKind.GROUP, List.of(new Principal(null, "Administrators", false))),
                        "manage", List.of(), "all-resources", new Location(null, false), null),
                parse("ALLOW GROUP Administrators to manage all-resources IN TENANCY"));
    }

    @Test
    void subjectsByIdByDomainAndInLists() {
        assertEquals(List.of(new Principal(null, "ocid1.group.oc1..a", true), new Principal(null, "B", false)),
                parse("Allow group id ocid1.group.oc1..a, B to read buckets in tenancy").subject().names());
        assertEquals(List.of(new Principal("Default", "Security Admins", false)),
                parse("Allow group 'Default'/'Security Admins' to read buckets in tenancy").subject().names());
        assertEquals(SubjectKind.DYNAMIC_GROUP,
                parse("Allow dynamic-group runners to use keys in tenancy").subject().kind());
        assertEquals(SubjectKind.SERVICE,
                parse("Allow service blockstorage, objectstorage-us-ashburn-1 to use keys in tenancy")
                        .subject().kind());
        assertEquals(SubjectKind.ANY_GROUP, parse("Deny any-group to inspect buckets in tenancy").subject().kind());
    }

    @Test
    void identityDomainInFrontOfAGroupNeedsNoQuotes() {
        List<Principal> expected = List.of(new Principal("Default", "floci-probe-nonexistent", false));
        assertEquals(expected,
                parse("Allow group Default/floci-probe-nonexistent to read buckets in tenancy").subject().names());
        assertEquals(expected,
                parse("Allow group 'Default'/floci-probe-nonexistent to read buckets in tenancy").subject().names());
        assertEquals(expected,
                parse("Allow group Default / floci-probe-nonexistent to read buckets in tenancy").subject().names());
        assertEquals(expected, parse("Allow dynamic-group Default/floci-probe-nonexistent to read buckets in tenancy")
                .subject().names());
        assertEquals(List.of(new Principal("Default", "floci probe nonexistent", false)),
                parse("Allow group Default/'floci probe nonexistent' to read buckets in tenancy").subject().names());
        assertEquals(List.of(new Principal("Default", "floci-probe-nonexistent", false),
                        new Principal("Default", "floci-probe-nonexistent2", false)),
                parse("Allow group Default/floci-probe-nonexistent, Default/floci-probe-nonexistent2 "
                        + "to read buckets in tenancy").subject().names());
    }

    @Test
    void slashOpensAPatternOnlyWhereAConditionValueStarts() {
        assertEquals(new Match("request.operation", "=", List.of(new Value("Get*", true))),
                parse("Allow group A/B to read buckets in tenancy where request.operation=/Get*/").condition());
        assertEquals(new Match("request.operation", "in", List.of(new Value("Get*", true), new Value("List*", true))),
                parse("Allow group A to read buckets in tenancy where request.operation in (/Get*/, /List*/)")
                        .condition());
    }

    @Test
    void locationsByNameByPathAndById() {
        assertEquals(new Location("dev", false),
                parse("Allow any-user to read buckets in compartment dev").location());
        assertEquals(new Location("a:b:c", false),
                parse("Allow any-user to read buckets in compartment a:b:c").location());
        assertEquals(new Location("ocid1.compartment.oc1..x", true),
                parse("Allow any-user to read buckets in compartment id ocid1.compartment.oc1..x").location());
    }

    @Test
    void permissionSetReplacesVerbAndResourceType() {
        assertEquals(new Statement(Effect.DENY, new Subject(SubjectKind.ANY_USER, List.of()),
                        null, List.of("BUCKET_CREATE", "BUCKET_DELETE"), null, new Location(null, false), null),
                parse("Deny any-user to { BUCKET_CREATE, BUCKET_DELETE } in tenancy"));
    }

    @Test
    void conditionWithPatternsAndComparisons() {
        Statement statement = parse("Deny any-user to manage buckets in tenancy where all { "
                + "request.operation = 'DeleteBucket', request.operation != /List*/, "
                + "target.bucket.name=/*-prod/ }");

        assertEquals(new Group(true, List.of(
                new Match("request.operation", "=", List.of(new Value("DeleteBucket", false))),
                new Match("request.operation", "!=", List.of(new Value("List*", true))),
                new Match("target.bucket.name", "=", List.of(new Value("*-prod", true))))),
                statement.condition());
    }

    @Test
    void conditionWithListsAndNestedGroups() {
        Statement statement = parse("Deny any-user to inspect object-family in compartment id ocid1.c "
                + "where all { request.groups.id not in ('g1', 'g2'), target.compartment.id in ('c1'), "
                + "any { request.principal.type != 'user', request.user.id = 'u1' } }");

        assertEquals(new Group(true, List.of(
                new Match("request.groups.id", "not in", List.of(new Value("g1", false), new Value("g2", false))),
                new Match("target.compartment.id", "in", List.of(new Value("c1", false))),
                new Group(false, List.of(
                        new Match("request.principal.type", "!=", List.of(new Value("user", false))),
                        new Match("request.user.id", "=", List.of(new Value("u1", false))))))),
                statement.condition());
    }

    @Test
    void singleConditionWithoutBraces() {
        assertEquals(new Match("request.region", "=", List.of(new Value("phx", false))),
                parse("Allow group A to manage instances in tenancy where request.region = 'phx'").condition());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Define tenancy Acceptor as ocid1.tenancy.oc1..x",
            "Endorse group A to manage object-family in tenancy Acceptor",
            "Admit group A of tenancy Requestor to manage object-family in tenancy",
            "Deny admit group A of tenancy Requestor to manage object-family in tenancy"})
    void crossTenancyStatementsAreAcceptedUnparsed(String statement) {
        assertTrue(PolicyStatementParser.parse(statement).isEmpty());
    }

    @Test
    void toIsOptional() {
        assertEquals("manage", parse("Allow group Administrators manage buckets in tenancy").verb());
    }

    @Test
    void conditionMayNameAVariableAlone() {
        assertEquals(new Match("request.region", null, List.of()),
                parse("Allow group A to manage buckets in tenancy where request.region").condition());
    }

    @Test
    void unknownPermissionAndVariableAreAccepted() {
        assertEquals(List.of("NOT_A_PERMISSION"),
                parse("Allow group A to {NOT_A_PERMISSION} in tenancy").permissions());
        assertEquals(new Match("request.nosuchvariable", "=", List.of(new Value("x", false))),
                parse("Allow group A to manage buckets in tenancy where request.nosuchvariable = 'x'").condition());
    }

    private static String messageOf(String statement) {
        OciException e = assertThrows(OciException.class, () -> PolicyStatementParser.parse(statement));
        assertEquals(400, e.getHttpStatus());
        assertEquals("InvalidParameter", e.getCode());
        return e.getMessage();
    }

    @Test
    void unexpectedTokenIsNamedWithItsPosition() {
        assertEquals("Failed to parse policy due to an issue with token: this at character: 0",
                messageOf("this is not a policy statement"));
        assertEquals("Failed to parse policy due to an issue with token: user at character: 6",
                messageOf("Allow user someone to manage buckets in tenancy"));
        assertEquals("Failed to parse policy due to an issue with token: <EOF> at character: 44",
                messageOf("Allow group Administrators to manage buckets"));
    }

    @Test
    void unexpectedTokenMessagesMatchRealOci() {
        String base = "Allow group floci-probe-nonexistent to inspect buckets in tenancy";
        assertEquals("Failed to parse policy due to an issue with token: 'phx' at character: 90",
                messageOf(base + " where request.region in 'phx'"));
        assertEquals("Failed to parse policy due to an issue with token: } at character: 77",
                messageOf(base + " where all {}"));
        assertEquals("Failed to parse policy due to an issue with token: = at character: 88",
                messageOf(base + " where request.region == 'phx'"));
        assertEquals("Failed to parse policy due to an issue with token: <EOF> at character: 71",
                messageOf(base + " where"));
        assertEquals("Failed to parse policy due to an issue with token: buckets at character: 56",
                messageOf("Allow group floci-probe-nonexistent to {BUCKET_INSPECT} buckets in tenancy"));
        assertEquals("Failed to parse policy due to an issue with token: , at character: 54",
                messageOf("Allow group floci-probe-nonexistent to inspect buckets, objects in tenancy"));
    }

    @Test
    void unterminatedQuoteOrPatternIsALexerError() {
        assertEquals("1:79LexerNoViableAltException('''): token recognition error at: ''phx'", messageOf(
                "Allow group Administrators to manage buckets in tenancy where request.region = 'phx"));
        assertEquals("1:92LexerNoViableAltException('/'): token recognition error at: '/Get*'", messageOf(
                "Allow group floci-probe-nonexistent to inspect buckets in tenancy where request.operation = /Get*"));
    }

    @Test
    void blankStatementAndConditionListWithoutBlockAreInvalidParameter() {
        assertEquals("Invalid Parameter", messageOf("   "));
        assertEquals("Invalid parameter", messageOf(
                "Allow group g to inspect buckets in tenancy where request.region = 'phx', request.operation = 'x'"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Allow group g to inspect buckets in tenancy where request.region in ('phx','iad')",
            "Allow group g to inspect buckets in tenancy where request.region not in ('phx')",
            "Allow group g to inspect buckets in tenancy where request.utc-timestamp before '2030-01-01T00:00Z'",
            "Allow group g to inspect buckets in tenancy where request.utc-timestamp after '2020-01-01T00:00Z'",
            "Allow group g to inspect buckets in tenancy where request.operation != /*Bucket*/",
            "Allow group g to inspect buckets in tenancy where request.region = phx",
            "Allow group g to inspect buckets in tenancy where request.groups.id = target.group.id",
            "Allow group g to inspect buckets in tenancy where any {request.region = 'phx'}",
            "Allow group 'a group' to inspect buckets in tenancy",
            "Allow group g, h to inspect buckets in tenancy",
            "Allow dynamic-group g to inspect buckets in tenancy",
            "Allow any-group to inspect buckets in tenancy where request.user.id = 'ocid1.user.oc1..x'",
            "Deny any-group to inspect buckets in tenancy where request.user.id = 'ocid1.user.oc1..x'",
            "allow group g to inspect BUCKETS in tenancy",
            "Deny group g to manage buckets in tenancy where all { request.operation = 'DeleteBucket', "
                    + "request.operation != /List*/ , target.compartment.id != 'ocid1.compartment.oc1..x'}"})
    void formsRealOciAcceptsAreAccepted(String statement) {
        assertTrue(PolicyStatementParser.parse(statement).isPresent());
    }

    @Test
    void unknownVerbHasNoPermissions() {
        assertEquals("no permissions found for metaverb: destroy and resource-kind: buckets",
                messageOf("Allow group Administrators to destroy buckets in tenancy"));
    }

    @Test
    void trailingTextAndUnclosedBlockAreInvalidParameter() {
        String base = "Allow group Administrators to manage buckets in tenancy";
        assertEquals("Invalid parameter", messageOf(base + " extra"));
        assertEquals("Invalid parameter", messageOf(base + " where all { request.region = 'phx'"));
    }

    private static String nested(int depth) {
        return "Allow group A to manage buckets in tenancy where " + "all {".repeat(depth) + "request.region = 'phx'"
                + "}".repeat(depth);
    }

    @Test
    void conditionBlocksNestAtMost100Deep() {
        assertTrue(PolicyStatementParser.parse(nested(100)).isPresent());
        assertEquals("Invalid parameter", messageOf(nested(101)));
        assertEquals("Invalid parameter", messageOf(nested(100_000)));
        assertTrue(PolicyStatementParser.parse("Allow group A to manage buckets in tenancy where all { "
                + "all {".repeat(99) + "request.region = 'phx'" + "}".repeat(99)
                + ", " + "any {".repeat(99) + "request.region = 'iad'" + "}".repeat(99) + " }").isPresent());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Allow group A to manage buckets in region phx",
            "Allow group A to manage buckets in compartment",
            "Allow group A to manage buckets in tenancy where",
            "Allow group A to manage buckets in tenancy where request.region 'phx'",
            "Allow group A to manage buckets in tenancy where request.region in 'phx'",
            "Allow group A to { BUCKET_READ in tenancy"})
    void invalidStatementIs400InvalidParameter(String statement) {
        messageOf(statement);
    }

    @Test
    void validateFailsOnTheFirstInvalidStatement() {
        OciException e = assertThrows(OciException.class, () -> PolicyStatementParser.validate(
                List.of("Allow group A to read buckets in tenancy", "Allow group A to peek buckets in tenancy")));

        assertTrue(e.getMessage().contains("peek"));
    }
}
