package io.floci.oci.services.recovery;

import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageFactory;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.CompartmentUsage;
import io.floci.oci.core.common.Etags;
import io.floci.oci.core.common.NetworkClaims;
import io.floci.oci.core.common.NetworkReferences;
import io.floci.oci.core.common.NetworkUsage;
import io.floci.oci.core.common.OciContext;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.common.Ocids;
import io.floci.oci.core.common.Resettable;
import io.floci.oci.core.common.ServiceDescriptor;
import io.floci.oci.core.common.ServiceRegistry;
import io.floci.oci.core.common.Timestamps;
import io.floci.oci.core.workrequest.WorkRequestService;
import io.floci.oci.services.recovery.model.StoredRecoveryServiceSubnet;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Database Autonomous Recovery Service, API version {@code 20210216}: Recovery Service subnets.
 * Every operation completes at once; create, update, delete and change compartment record a
 * {@code SUCCEEDED} work request that the service's own {@code /workRequests} serves.
 */
@ApplicationScoped
public class RecoveryService implements Resettable, CompartmentUsage, NetworkUsage {

    static final String WR_SERVICE = "recovery";
    static final String API_PREFIX = "/20210216";
    /** Terraform finds the subnet in a work request by an entity type containing "recoveryservicesubnet". */
    static final String ENTITY_TYPE = "recoveryServiceSubnet";
    static final Set<String> LIFECYCLE_STATES = Set.of("CREATING", "UPDATING", "ACTIVE", "DELETE_SCHEDULED",
            "DELETING", "DELETED", "FAILED");
    private static final Set<String> SORT_FIELDS = Set.of("timeCreated", "displayName");
    private static final int MAX_NSGS = 5;

    /** What CreateRecoveryServiceSubnet returns: the body and the work request to poll. */
    public record Created(StoredRecoveryServiceSubnet subnet, String workRequestId) {
    }

    private final StorageBackend<String, StoredRecoveryServiceSubnet> subnets;
    private final EmulatorConfig config;
    private final ServiceRegistry serviceRegistry;
    private final WorkRequestService workRequests;
    private final OciContext ociContext;
    private final NetworkReferences networkReferences;
    private final Clock clock;

    @Inject
    public RecoveryService(StorageFactory storageFactory, EmulatorConfig config, ServiceRegistry serviceRegistry,
                           WorkRequestService workRequests, OciContext ociContext,
                           Instance<NetworkReferences> networkReferences) {
        this(storageFactory.create("recovery", "recovery-service-subnets.json",
                        new TypeReference<Map<String, StoredRecoveryServiceSubnet>>() {}),
                config, serviceRegistry, workRequests, ociContext, NetworkReferences.of(networkReferences),
                Clock.systemUTC());
    }

    /** Storage-injecting constructor for tests. */
    RecoveryService(StorageBackend<String, StoredRecoveryServiceSubnet> subnets, EmulatorConfig config,
                    ServiceRegistry serviceRegistry, WorkRequestService workRequests, OciContext ociContext,
                    NetworkReferences networkReferences, Clock clock) {
        this.subnets = subnets;
        this.config = config;
        this.serviceRegistry = serviceRegistry;
        this.workRequests = workRequests;
        this.ociContext = ociContext;
        this.networkReferences = networkReferences;
        this.clock = clock;
    }

    void onStart(@Observes StartupEvent ev) {
        serviceRegistry.register(ServiceDescriptor.builder("recovery")
                .enabled(config.services().recovery().enabled())
                .storageKey("recovery")
                .resourceClasses(RecoveryController.class)
                .build());
    }

    @Override
    public synchronized void clear() {
        subnets.clear();
    }

    @Override
    public List<String> resourcesIn(String tenancyId, String compartmentId) {
        return CompartmentUsage.live(subnets, tenancyId, compartmentId,
                StoredRecoveryServiceSubnet::getCompartmentId, StoredRecoveryServiceSubnet::getLifecycleState,
                subnet -> "recovery service subnet " + subnet.getId()).toList();
    }

    @Override
    public List<String> resourcesUsing(String networkId) {
        return NetworkUsage.using(subnets.scan(k -> true), networkId, StoredRecoveryServiceSubnet::getLifecycleState,
                subnet -> NetworkUsage.ids(subnet.getVcnId(), subnet.getSubnetId(), subnet.getSubnets(),
                        subnet.getNsgIds()),
                subnet -> "recovery service subnet " + subnet.getId()).toList();
    }

    // ── Recovery Service subnets ───────────────────────────────────────────────

    /** The VCN, subnets and NSGs are claimed from their check until the Recovery Service subnet is stored. */
    public Created createRecoveryServiceSubnet(Map<String, Object> details) {
        try (NetworkClaims.Claim claim = NetworkClaims.claim(NetworkUsage.ids(details.get("vcnId"),
                details.get("subnetId"), details.get("subnets"), details.get("nsgIds")))) {
            return create(details);
        }
    }

    private synchronized Created create(Map<String, Object> details) {
        String compartmentId = RecoveryRequests.requireString(details, "compartmentId");
        String displayName = RecoveryRequests.requireString(details, "displayName");
        String vcnId = RecoveryRequests.requireString(details, "vcnId");
        String subnetId = RecoveryRequests.string(details, "subnetId");
        List<String> subnetIds = NetworkReferences.ids(details.get("subnets"), "subnets");
        if (subnetId == null && subnetIds.isEmpty()) {
            throw OciException.missingParameter("Missing required parameter: subnets");
        }
        if (subnetId != null && !subnetIds.isEmpty() && !subnetIds.contains(subnetId)) {
            throw OciException.invalidParameter("subnetId " + subnetId + " must be one of subnets");
        }
        List<String> nsgIds = requireNsgLimit(NetworkReferences.ids(details.get("nsgIds"), "nsgIds"));
        Map<String, String> freeformTags = RecoveryRequests.freeformTags(details);
        Map<String, Map<String, Object>> definedTags = RecoveryRequests.nestedTags(details, "definedTags");
        Map<String, Map<String, Object>> securityAttributes =
                RecoveryRequests.nestedTags(details, "securityAttributes");

        Set<String> named = new LinkedHashSet<>();
        if (subnetId != null) {
            named.add(subnetId);
        }
        named.addAll(subnetIds);
        networkReferences.requireVcn(vcnId);
        requireNoSubnetIn(vcnId);
        networkReferences.requireSubnetsInVcn(new ArrayList<>(named), vcnId,
                subnetIds.isEmpty() ? "subnetId" : "subnets");
        networkReferences.requireNsgsInVcn(nsgIds, vcnId, "nsgIds");

        String now = clock.instant().toString();
        StoredRecoveryServiceSubnet subnet = new StoredRecoveryServiceSubnet();
        subnet.setId(Ocids.generate("recoveryservicesubnet", ociContext.realm(), ociContext.regionCode()));
        subnet.setCompartmentId(compartmentId);
        subnet.setDisplayName(displayName);
        subnet.setVcnId(vcnId);
        // subnetId is the deprecated single-subnet field; each defaults from the other.
        subnet.setSubnetId(subnetId != null ? subnetId : subnetIds.getFirst());
        subnet.setSubnets(new ArrayList<>(subnetIds.isEmpty() ? List.of(subnetId) : subnetIds));
        subnet.setNsgIds(new ArrayList<>(nsgIds));
        subnet.setFreeformTags(freeformTags);
        subnet.setDefinedTags(definedTags);
        subnet.setSecurityAttributes(securityAttributes);
        subnet.setLifecycleState("ACTIVE");
        subnet.setLifecycleDetails("RecoveryServiceSubnet was created successfully");
        subnet.setTimeCreated(now);
        subnet.setTimeUpdated(now);
        subnet.setEtag(Etags.newEtag());
        subnets.put(subnet.getId(), subnet);
        String workRequestId = record("CREATE_RECOVERY_SERVICE_SUBNET", "CREATED", subnet);
        return new Created(new StoredRecoveryServiceSubnet(subnet), workRequestId);
    }

    /** A deleted Recovery Service subnet is still returned, as DELETED. */
    public synchronized StoredRecoveryServiceSubnet getRecoveryServiceSubnet(String recoveryServiceSubnetId) {
        return new StoredRecoveryServiceSubnet(find(recoveryServiceSubnetId));
    }

    public synchronized List<StoredRecoveryServiceSubnet> listRecoveryServiceSubnets(
            String compartmentId, String lifecycleState, String displayName, String id, String vcnId,
            String sortBy, String sortOrder) {
        RecoveryRequests.requireEnum(lifecycleState, LIFECYCLE_STATES, "lifecycleState");
        RecoveryRequests.requireEnum(sortBy, SORT_FIELDS, "sortBy");
        RecoveryRequests.requireEnum(sortOrder, RecoveryRequests.SORT_ORDERS, "sortOrder");
        boolean byName = "displayName".equals(sortBy);
        Comparator<StoredRecoveryServiceSubnet> order = byName
                ? Comparator.comparing(StoredRecoveryServiceSubnet::getDisplayName)
                : Timestamps.byTime(StoredRecoveryServiceSubnet::getTimeCreated);
        // TIMECREATED sorts newest first and DISPLAYNAME alphabetically unless sortOrder says otherwise.
        boolean descending = sortOrder != null ? "DESC".equals(sortOrder) : !byName;
        if (descending) {
            order = order.reversed();
        }
        return subnets.scan(k -> true).stream()
                .filter(subnet -> compartmentId == null || compartmentId.equals(subnet.getCompartmentId()))
                .filter(subnet -> lifecycleState == null || lifecycleState.equals(subnet.getLifecycleState()))
                .filter(subnet -> displayName == null || displayName.equals(subnet.getDisplayName()))
                .filter(subnet -> id == null || id.equals(subnet.getId()))
                .filter(subnet -> vcnId == null || vcnId.equals(subnet.getVcnId()))
                .sorted(order)
                .map(StoredRecoveryServiceSubnet::new)
                .toList();
    }

    /** New subnets and NSGs are claimed from their check until the change is stored. */
    public String updateRecoveryServiceSubnet(String recoveryServiceSubnetId, Map<String, Object> details,
                                              String ifMatch) {
        // Update cannot change vcnId or subnetId, so only the subnets and NSGs it names are claimed.
        try (NetworkClaims.Claim claim = NetworkClaims.claim(NetworkUsage.ids(details.get("subnets"),
                details.get("nsgIds")))) {
            return mutate(recoveryServiceSubnetId, ifMatch, "UPDATE_RECOVERY_SERVICE_SUBNET", "UPDATED", subnet -> {
                String displayName = RecoveryRequests.string(details, "displayName");
                if (displayName != null) {
                    subnet.setDisplayName(displayName);
                }
                if (details.get("subnets") != null) {
                    List<String> subnetIds = NetworkReferences.ids(details.get("subnets"), "subnets");
                    if (subnetIds.isEmpty()) {
                        throw OciException.invalidParameter("Subnets is missing, at least one must be provided.");
                    }
                    networkReferences.requireSubnetsInVcn(subnetIds, subnet.getVcnId(), "subnets");
                    subnet.setSubnets(new ArrayList<>(subnetIds));
                    subnet.setSubnetId(subnetIds.getFirst());
                }
                if (details.get("nsgIds") != null) {
                    List<String> nsgIds = requireNsgLimit(NetworkReferences.ids(details.get("nsgIds"), "nsgIds"));
                    networkReferences.requireNsgsInVcn(nsgIds, subnet.getVcnId(), "nsgIds");
                    subnet.setNsgIds(new ArrayList<>(nsgIds));
                }
                if (details.get("freeformTags") != null) {
                    subnet.setFreeformTags(RecoveryRequests.freeformTags(details));
                }
                if (details.get("definedTags") != null) {
                    subnet.setDefinedTags(RecoveryRequests.nestedTags(details, "definedTags"));
                }
                if (details.get("securityAttributes") != null) {
                    subnet.setSecurityAttributes(RecoveryRequests.nestedTags(details, "securityAttributes"));
                }
            });
        }
    }

    /** Deleting a subnet that is already DELETED is 405, as OCI answers it. */
    public synchronized String deleteRecoveryServiceSubnet(String recoveryServiceSubnetId, String ifMatch) {
        if ("DELETED".equals(find(recoveryServiceSubnetId).getLifecycleState())) {
            throw OciException.methodNotAllowed("Cannot delete a deleted resource");
        }
        return mutate(recoveryServiceSubnetId, ifMatch, "DELETE_RECOVERY_SERVICE_SUBNET", "DELETED", subnet -> {
            subnet.setLifecycleState("DELETED");
            subnet.setLifecycleDetails("RecoveryServiceSubnet was deleted successfully");
        });
    }

    public String changeCompartment(String recoveryServiceSubnetId, String compartmentId, String ifMatch) {
        return mutate(recoveryServiceSubnetId, ifMatch, "MOVE_RECOVERY_SERVICE_SUBNET", "UPDATED",
                subnet -> subnet.setCompartmentId(compartmentId));
    }

    // ── Helpers ────────────────────────────────────────────────────────────────

    /** A Recovery Service subnet takes at most 5 unique NSGs, as the {@code nsgIds} documentation says. */
    private static List<String> requireNsgLimit(List<String> nsgIds) {
        if (new LinkedHashSet<>(nsgIds).size() > MAX_NSGS) {
            throw OciException.invalidParameter("nsgIds: a recovery service subnet can have at most " + MAX_NSGS
                    + " network security groups");
        }
        return nsgIds;
    }

    /** OCI allows a single Recovery Service subnet per VCN, and refuses a second one with 409 Conflict. */
    private void requireNoSubnetIn(String vcnId) {
        subnets.scan(k -> true).stream()
                .filter(subnet -> vcnId.equals(subnet.getVcnId()))
                .filter(subnet -> !"DELETED".equals(subnet.getLifecycleState()))
                .findFirst()
                .ifPresent(subnet -> {
                    throw OciException.conflict("Backup Network for this VCN already exists. Please use Backup Network "
                            + subnet.getDisplayName() + " in Compartment " + subnet.getCompartmentId());
                });
    }

    /** Applies {@code change} to a copy and stores it only once every check inside it has passed. */
    private synchronized String mutate(String recoveryServiceSubnetId, String ifMatch, String operationType,
                                       String action, Consumer<StoredRecoveryServiceSubnet> change) {
        StoredRecoveryServiceSubnet current = active(recoveryServiceSubnetId);
        Etags.checkIfMatch(ifMatch, current.getEtag());
        StoredRecoveryServiceSubnet updated = new StoredRecoveryServiceSubnet(current);
        change.accept(updated);
        updated.setTimeUpdated(clock.instant().toString());
        updated.setEtag(Etags.newEtag());
        subnets.put(updated.getId(), updated);
        return record(operationType, action, updated);
    }

    private String record(String operationType, String action, StoredRecoveryServiceSubnet subnet) {
        return workRequests.succeeded(WR_SERVICE, operationType, subnet.getCompartmentId(),
                List.of(WorkRequestService.resource(ENTITY_TYPE, action, subnet.getId(),
                        API_PREFIX + "/recoveryServiceSubnets/" + subnet.getId())));
    }

    private StoredRecoveryServiceSubnet find(String recoveryServiceSubnetId) {
        return subnets.get(recoveryServiceSubnetId).orElseThrow(() -> OciException.notAuthorizedOrNotFound(
                "Authorization failed or requested resource not found: recovery service subnet "
                        + recoveryServiceSubnetId));
    }

    /** A Recovery Service subnet that has not been deleted: a deleted one cannot be changed again. */
    private StoredRecoveryServiceSubnet active(String recoveryServiceSubnetId) {
        StoredRecoveryServiceSubnet subnet = find(recoveryServiceSubnetId);
        if ("DELETED".equals(subnet.getLifecycleState())) {
            throw OciException.notAuthorizedOrNotFound(
                    "Authorization failed or requested resource not found: recovery service subnet "
                            + recoveryServiceSubnetId);
        }
        return subnet;
    }
}
