package io.floci.oci.services.identity.policy;

import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.OciContext;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.common.Regions;
import io.floci.oci.core.common.RequestContext;
import io.floci.oci.services.identity.IdentityService;
import io.floci.oci.services.identity.model.StoredCompartment;
import io.floci.oci.services.identity.model.StoredGroup;
import io.floci.oci.services.identity.model.StoredPolicy;
import io.floci.oci.services.identity.model.StoredUserGroupMembership;
import io.floci.oci.services.identity.policy.PolicyEvaluator.Permission;
import io.floci.oci.services.identity.policy.PolicyStatementParser.Effect;
import io.floci.oci.services.identity.policy.PolicyStatementParser.Location;
import io.floci.oci.services.identity.policy.PolicyStatementParser.Statement;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.ContextNotActiveException;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Evaluates the tenancy's {@code Deny} policy statements against a request, when
 * {@code floci-oci.auth.policy-enforcement} is on. A service names the operation, the permissions it
 * needs and the compartment of the resource it touches; this class supplies the caller, the policies
 * and the compartment tree.
 *
 * <p>Only {@code Deny} statements are evaluated: nothing is refused for lack of an {@code Allow}.
 * Members of the {@code Administrators} group are exempt, as on real OCI. A statement applies to its
 * compartment and to every compartment below it.
 */
@ApplicationScoped
public class PolicyEnforcer {

    private static final Logger LOG = Logger.getLogger(PolicyEnforcer.class);

    private static final String ADMINISTRATORS = "Administrators";

    private final EmulatorConfig config;
    private final IdentityService identity;
    private final OciContext ociContext;
    private final Instance<RequestContext> requestContext;

    @Inject
    public PolicyEnforcer(EmulatorConfig config, IdentityService identity, OciContext ociContext,
                          Instance<RequestContext> requestContext) {
        this.config = config;
        this.identity = identity;
        this.ociContext = ociContext;
        this.requestContext = requestContext;
    }

    /** Whether deny statements are evaluated: nothing could hold a policy while Identity is disabled. */
    public boolean enabled() {
        return config.auth().policyEnforcement() && config.services().identity().enabled();
    }

    /**
     * Whether a deny statement refuses the current request.
     *
     * @param operation     the OCI operation name, as {@code request.operation} sees it
     * @param alternatives  the permission sets that each allow the operation: it is refused when a
     *                      deny statement takes a permission away from every one of them
     * @param compartmentId the compartment of the resource the request touches, or null for the tenancy
     * @param target        the service's own condition variables, such as {@code target.bucket.name}
     */
    public boolean denies(String operation, List<List<Permission>> alternatives, String compartmentId,
                          Map<String, String> target) {
        if (!enabled()) {
            return false;
        }
        String userId = userId();
        List<StoredGroup> groups = userId == null ? List.of() : groupsOf(userId);
        if (groups.stream().anyMatch(group -> ADMINISTRATORS.equalsIgnoreCase(group.getName()))) {
            return false;
        }
        List<String> compartments = compartmentPath(compartmentId != null ? compartmentId : ociContext.tenancyId());
        Map<String, List<String>> variables = variables(operation, userId, groups, compartments.get(0), target);
        List<Statement> applicable = denyStatementsCovering(compartments);
        boolean denied = alternatives.stream().allMatch(permissions -> permissions.stream().anyMatch(
                permission -> applicable.stream().anyMatch(
                        statement -> PolicyEvaluator.denies(statement, permission, variables))));
        if (denied) {
            LOG.debugv("A deny policy refuses {0} in {1} for {2}", operation, compartments.get(0), userId);
        }
        return denied;
    }

    private String userId() {
        try {
            return requestContext.get().getUserId();
        } catch (ContextNotActiveException ignored) {
            // Outside a request there is no caller to refuse.
            return null;
        }
    }

    private List<StoredGroup> groupsOf(String userId) {
        List<StoredGroup> groups = new ArrayList<>();
        for (StoredUserGroupMembership membership : identity.listMemberships(userId, null)) {
            lookup(() -> identity.getGroup(membership.getGroupId())).ifPresent(groups::add);
        }
        return groups;
    }

    private Map<String, List<String>> variables(String operation, String userId, List<StoredGroup> groups,
                                                String compartmentId, Map<String, String> target) {
        Map<String, List<String>> variables = new HashMap<>();
        target.forEach((name, value) -> variables.put(name.toLowerCase(Locale.ROOT), List.of(value)));
        variables.put("request.operation", List.of(operation));
        String region = ociContext.region();
        variables.put("request.region", Regions.byName(region)
                .map(known -> List.of(known.key(), region)).orElse(List.of(region)));
        variables.put("target.compartment.id", List.of(compartmentId));
        lookup(() -> identity.getCompartment(compartmentId))
                .ifPresent(compartment -> variables.put("target.compartment.name", List.of(compartment.getName())));
        if (userId != null) {
            variables.put("request.user.id", List.of(userId));
            variables.put("request.principal.id", List.of(userId));
            // ocid1.<type>.<realm>...: a user, or an instance for an instance principal.
            String[] ocid = userId.split("\\.");
            if (ocid.length > 1) {
                variables.put("request.principal.type", List.of(ocid[1]));
            }
            lookup(() -> identity.getUser(userId))
                    .ifPresent(user -> variables.put("request.user.name", List.of(user.getName())));
        }
        variables.put(PolicyEvaluator.GROUP_IDS, groups.stream().map(StoredGroup::getId).toList());
        variables.put(PolicyEvaluator.GROUP_NAMES, groups.stream().map(StoredGroup::getName).toList());
        return variables;
    }

    /** The compartment and its ancestors, nearest first, ending at the tenancy. */
    private List<String> compartmentPath(String compartmentId) {
        List<String> path = new ArrayList<>();
        String current = compartmentId;
        while (current != null && !path.contains(current)) {
            path.add(current);
            current = lookup(current, identity::getCompartment).map(StoredCompartment::getCompartmentId)
                    .orElse(null);
        }
        return path;
    }

    private List<Statement> denyStatementsCovering(List<String> compartments) {
        List<Statement> statements = new ArrayList<>();
        for (StoredPolicy policy : identity.activePolicies()) {
            for (String text : policy.getStatements()) {
                // A statement stored before statements were validated may not parse: it denies nothing.
                Optional<Statement> statement = lookup(() -> PolicyStatementParser.parse(text))
                        .flatMap(parsed -> parsed);
                if (statement.isPresent() && statement.get().effect() == Effect.DENY
                        && scopeOf(statement.get().location(), policy.getCompartmentId())
                                .filter(compartments::contains).isPresent()) {
                    statements.add(statement.get());
                }
            }
        }
        return statements;
    }

    /** The compartment a statement of a policy attached to {@code policyCompartmentId} applies to. */
    private Optional<String> scopeOf(Location location, String policyCompartmentId) {
        if (location.compartment() == null) {
            return Optional.of(ociContext.tenancyId());
        }
        if (location.byId()) {
            return Optional.of(location.compartment());
        }
        // A name is the policy's own compartment or a path of compartments below it.
        String[] names = location.compartment().split(":");
        Optional<StoredCompartment> current = lookup(policyCompartmentId, identity::getCompartment);
        int next = current.filter(own -> own.getName().equalsIgnoreCase(names[0])).isPresent() ? 1 : 0;
        for (; next < names.length && current.isPresent(); next++) {
            String name = names[next];
            current = identity.listCompartments(current.get().getId(), false).stream()
                    .filter(child -> "ACTIVE".equals(child.getLifecycleState())
                            && child.getName().equalsIgnoreCase(name))
                    .findFirst();
        }
        return current.map(StoredCompartment::getId);
    }

    private static <T> Optional<T> lookup(String id, Function<String, T> finder) {
        return lookup(() -> finder.apply(id));
    }

    /** The value, or empty when Identity or the parser answers with an error, such as 404 for an unknown OCID. */
    private static <T> Optional<T> lookup(Supplier<T> finder) {
        try {
            return Optional.of(finder.get());
        } catch (OciException notFound) {
            LOG.debugv("Skipped while evaluating policies: {0}", notFound.getMessage());
            return Optional.empty();
        }
    }
}
