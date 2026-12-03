package io.floci.oci.services.identity.policy;

import io.floci.oci.core.common.Wildcards;
import io.floci.oci.services.identity.policy.PolicyStatementParser.Condition;
import io.floci.oci.services.identity.policy.PolicyStatementParser.Effect;
import io.floci.oci.services.identity.policy.PolicyStatementParser.Group;
import io.floci.oci.services.identity.policy.PolicyStatementParser.Match;
import io.floci.oci.services.identity.policy.PolicyStatementParser.Principal;
import io.floci.oci.services.identity.policy.PolicyStatementParser.Statement;
import io.floci.oci.services.identity.policy.PolicyStatementParser.Subject;
import io.floci.oci.services.identity.policy.PolicyStatementParser.Value;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Decides whether one {@code Deny} statement refuses one permission of a request. Where the statement
 * applies (its {@code in} clause) is the caller's concern: it needs the compartment tree.
 *
 * <p>A deny on a verb covers the permissions that verb adds and those of every higher verb: {@code deny
 * ... to manage buckets} leaves reading a bucket allowed, {@code deny ... to inspect buckets} refuses
 * everything. A condition on a variable the request does not carry is false, so the statement does not
 * apply. Values compare without regard to case.
 */
public final class PolicyEvaluator {

    public static final String GROUP_IDS = "request.groups.id";
    public static final String GROUP_NAMES = "request.groups.name";

    private static final List<String> VERBS = List.of("inspect", "read", "use", "manage");
    private static final String ALL_RESOURCES = "all-resources";
    private static final String PERMISSION = "request.permission";

    /**
     * A permission an operation needs.
     *
     * @param family the resource-type family that includes {@code resourceType}, such as {@code object-family}
     * @param verb   the lowest verb that grants the permission on {@code resourceType}
     */
    public record Permission(String name, String resourceType, String family, String verb) {
    }

    private PolicyEvaluator() {
    }

    /**
     * Whether {@code statement} refuses {@code permission}.
     *
     * @param variables the request's condition variables by lower-case name, each with its values; the
     *                  caller's groups are read from {@link #GROUP_IDS} and {@link #GROUP_NAMES}
     */
    public static boolean denies(Statement statement, Permission permission, Map<String, List<String>> variables) {
        return statement.effect() == Effect.DENY
                && covers(statement, permission)
                && includes(statement.subject(), variables)
                && (statement.condition() == null || holds(statement.condition(), permission, variables));
    }

    private static boolean covers(Statement statement, Permission permission) {
        if (!statement.permissions().isEmpty()) {
            return statement.permissions().stream().anyMatch(permission.name()::equalsIgnoreCase);
        }
        String resourceType = statement.resourceType();
        return (ALL_RESOURCES.equals(resourceType) || permission.resourceType().equals(resourceType)
                || permission.family().equals(resourceType))
                && VERBS.indexOf(permission.verb()) >= VERBS.indexOf(statement.verb());
    }

    private static boolean includes(Subject subject, Map<String, List<String>> variables) {
        return switch (subject.kind()) {
            case ANY_USER, ANY_GROUP -> true;
            case GROUP -> subject.names().stream().anyMatch(group -> isMember(group, variables));
            // Dynamic groups and service principals do not exist yet, so no caller is one.
            case DYNAMIC_GROUP, SERVICE -> false;
        };
    }

    private static boolean isMember(Principal group, Map<String, List<String>> variables) {
        List<String> groups = variables.getOrDefault(group.byId() ? GROUP_IDS : GROUP_NAMES, List.of());
        return groups.stream().anyMatch(group.name()::equalsIgnoreCase);
    }

    private static boolean holds(Condition condition, Permission permission, Map<String, List<String>> variables) {
        return switch (condition) {
            case Group group when group.all() ->
                    group.conditions().stream().allMatch(inner -> holds(inner, permission, variables));
            case Group group -> group.conditions().stream().anyMatch(inner -> holds(inner, permission, variables));
            case Match match -> holds(match, permission, variables);
        };
    }

    private static boolean holds(Match match, Permission permission, Map<String, List<String>> variables) {
        String variable = match.variable().toLowerCase(Locale.ROOT);
        List<String> actual = PERMISSION.equals(variable) ? List.of(permission.name()) : variables.get(variable);
        if (actual == null || actual.isEmpty() || match.operator() == null) {
            return false;
        }
        boolean matched = actual.stream().anyMatch(value -> match.values().stream().anyMatch(v -> equal(value, v)));
        return switch (match.operator()) {
            case "=", "in" -> matched;
            case "!=", "not in" -> !matched;
            // before and after compare timestamps, which no request carries yet.
            default -> false;
        };
    }

    private static boolean equal(String actual, Value expected) {
        return expected.pattern()
                ? Wildcards.matches(actual.toLowerCase(Locale.ROOT), expected.text().toLowerCase(Locale.ROOT))
                : actual.equalsIgnoreCase(expected.text());
    }
}
