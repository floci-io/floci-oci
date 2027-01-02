package io.floci.oci.services.networkloadbalancer;

import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageFactory;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.BackendTargets;
import io.floci.oci.core.common.CompartmentUsage;
import io.floci.oci.core.common.Etags;
import io.floci.oci.core.common.NetworkClaims;
import io.floci.oci.core.common.NetworkReferences;
import io.floci.oci.core.common.NetworkUsage;
import io.floci.oci.core.common.OciContext;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.common.Ocids;
import io.floci.oci.core.common.ServiceDescriptor;
import io.floci.oci.core.common.ServiceRegistry;
import io.floci.oci.core.common.Timestamps;
import io.floci.oci.core.storage.TenancyAwareStorageBackend;
import io.floci.oci.core.workrequest.StoredWorkRequest;
import io.floci.oci.core.workrequest.WorkRequestService;
import io.floci.oci.services.loadbalancer.LoadBalancerHealthRules;
import io.floci.oci.services.networkloadbalancer.model.StoredNetworkLoadBalancer;
import io.floci.oci.services.networkloadbalancer.model.StoredNlbBackend;
import io.floci.oci.services.networkloadbalancer.model.StoredNlbBackendSet;
import io.floci.oci.services.networkloadbalancer.model.StoredNlbListener;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.time.Clock;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Network Load Balancer, API version {@code 20200501} (oci-go-sdk/networkloadbalancer). Every mutation is done
 * when it returns and records a work request that has SUCCEEDED, whose resource is the network load balancer.
 *
 * <p>Unless {@code floci-oci.services.networkloadbalancer.mock} is set, every stored change goes to the {@link
 * NetworkLoadBalancerDataPlane}, which forwards TCP and UDP and runs the health checks. In mock mode nothing
 * listens and health reads UNKNOWN.
 */
@ApplicationScoped
public class NetworkLoadBalancerService implements Resettable, CompartmentUsage, NetworkUsage {

    private static final Logger LOG = Logger.getLogger(NetworkLoadBalancerService.class);

    static final String API_PREFIX = "/20200501";
    static final String WR_SERVICE = "networkloadbalancer";
    /** Terraform finds the resource of a work request by this name. */
    private static final String ENTITY_TYPE = "networkloadbalancer";
    private static final Set<String> IP_VERSIONS = Set.of("IPV4", "IPV4_AND_IPV6", "IPV6");
    private static final Set<String> LIFECYCLE_STATES =
            Set.of("CREATING", "UPDATING", "ACTIVE", "DELETING", "DELETED", "FAILED");
    private static final List<String> FIXED_ADDRESSES = List.of("reservedIps", "reservedIpv6Id", "assignedPrivateIpv4",
            "assignedIpv6", "subnetIpv6Cidr");
    private static final List<String> HEALTH_LISTS = List.of(LoadBalancerHealthRules.WARNING,
            LoadBalancerHealthRules.CRITICAL, LoadBalancerHealthRules.UNKNOWN);

    private final StorageBackend<String, StoredNetworkLoadBalancer> networkLoadBalancers;
    private final EmulatorConfig config;
    private final ServiceRegistry serviceRegistry;
    private final WorkRequestService workRequests;
    private final OciContext ociContext;
    private final NetworkReferences networkReferences;
    private final BackendTargets backendTargets;
    private final NetworkLoadBalancerDataPlane dataPlane;
    private final NetworkLoadBalancerHealthChecker healthChecker;
    private final Clock clock;

    @Inject
    public NetworkLoadBalancerService(StorageFactory storageFactory, EmulatorConfig config,
                                      ServiceRegistry serviceRegistry, WorkRequestService workRequests,
                                      OciContext ociContext, Instance<NetworkReferences> networkReferences,
                                      Instance<BackendTargets> backendTargets,
                                      NetworkLoadBalancerDataPlane dataPlane,
                                      NetworkLoadBalancerHealthChecker healthChecker) {
        this(storageFactory.create(WR_SERVICE, "networkloadbalancer-networkloadbalancers.json",
                        new TypeReference<Map<String, StoredNetworkLoadBalancer>>() {}),
                config, serviceRegistry, workRequests, ociContext, NetworkReferences.of(networkReferences),
                BackendTargets.of(backendTargets), dataPlane, healthChecker, Clock.systemUTC());
    }

    /** Storage-injecting constructor for tests; the data plane and checker may be null in mock mode. */
    NetworkLoadBalancerService(StorageBackend<String, StoredNetworkLoadBalancer> networkLoadBalancers,
                               EmulatorConfig config, ServiceRegistry serviceRegistry,
                               WorkRequestService workRequests, OciContext ociContext,
                               NetworkReferences networkReferences, BackendTargets backendTargets,
                               NetworkLoadBalancerDataPlane dataPlane,
                               NetworkLoadBalancerHealthChecker healthChecker, Clock clock) {
        this.networkLoadBalancers = networkLoadBalancers;
        this.config = config;
        this.serviceRegistry = serviceRegistry;
        this.workRequests = workRequests;
        this.ociContext = ociContext;
        this.networkReferences = networkReferences;
        this.backendTargets = backendTargets;
        this.dataPlane = dataPlane;
        this.healthChecker = healthChecker;
        this.clock = clock;
    }

    void onStart(@Observes StartupEvent ev) {
        serviceRegistry.register(ServiceDescriptor.builder(WR_SERVICE)
                .enabled(config.services().networkloadbalancer().enabled())
                .storageKey(WR_SERVICE)
                .resourceClasses(NetworkLoadBalancerController.class)
                .build());
        if (live() && config.services().networkloadbalancer().enabled()) {
            restorePersistedListeners();
        }
    }

    /** Whether listeners carry traffic and health checks run: everything but mock mode. */
    private boolean live() {
        return !config.services().networkloadbalancer().mock();
    }

    /** Serves every stored network load balancer again, on its old host ports when they are still free. */
    synchronized void restorePersistedListeners() {
        List<StoredNetworkLoadBalancer> stored = TenancyAwareStorageBackend.scanAll(networkLoadBalancers).stream()
                .filter(nlb -> !deleted(nlb)).toList();
        dataPlane.reserveHostPorts(stored);
        for (StoredNetworkLoadBalancer nlb : stored) {
            try {
                StoredNetworkLoadBalancer restored = new StoredNetworkLoadBalancer(nlb);
                dataPlane.publish(restored);
                TenancyAwareStorageBackend.putIn(networkLoadBalancers,
                        TenancyAwareStorageBackend.regionalPartition(nlb.getTenancyId(), nlb.getRegion()),
                        nlb.getId(), restored);
            } catch (RuntimeException e) {
                LOG.warnv("Could not restore the listeners of network load balancer {0}: {1}", nlb.getId(),
                        e.getMessage());
            }
        }
        dataPlane.releaseReserved();
    }

    @Override
    public synchronized void clear() {
        if (live()) {
            dataPlane.clear();
        }
        networkLoadBalancers.clear();
    }

    @Override
    public List<String> resourcesIn(String tenancyId, String compartmentId) {
        return CompartmentUsage.live(networkLoadBalancers, tenancyId, compartmentId,
                StoredNetworkLoadBalancer::getCompartmentId, StoredNetworkLoadBalancer::getLifecycleState,
                nlb -> "network load balancer " + nlb.getId()).toList();
    }

    @Override
    public List<String> resourcesUsing(String networkId) {
        return NetworkUsage.using(networkLoadBalancers.scan(k -> true), networkId,
                StoredNetworkLoadBalancer::getLifecycleState,
                nlb -> NetworkUsage.ids(nlb.getSubnetId(), nlb.getNetworkSecurityGroupIds()),
                nlb -> "network load balancer " + nlb.getId()).toList();
    }

    /** What a create answers: the network load balancer and the work request that made it. */
    record Changed(StoredNetworkLoadBalancer networkLoadBalancer, String workRequestId) {
    }

    /** The subnet and the NSGs are claimed from their check until the network load balancer is stored. */
    Changed create(Map<String, Object> details) {
        try (NetworkClaims.Claim claim = NetworkClaims.claim(
                NetworkUsage.ids(details.get("subnetId"), details.get("networkSecurityGroupIds")))) {
            return createClaimed(details);
        }
    }

    private synchronized Changed createClaimed(Map<String, Object> details) {
        StoredNetworkLoadBalancer nlb = new StoredNetworkLoadBalancer();
        nlb.setCompartmentId(NetworkLoadBalancerRequests.requireString(details, "compartmentId"));
        nlb.setDisplayName(NetworkLoadBalancerRequests.requireString(details, "displayName"));
        nlb.setSubnetId(NetworkLoadBalancerRequests.requireString(details, "subnetId"));
        nlb.setNetworkSecurityGroupIds(
                NetworkReferences.ids(details.get("networkSecurityGroupIds"), "networkSecurityGroupIds"));
        nlb.setPrivate(NetworkLoadBalancerRequests.flag(details, "isPrivate", true));
        nlb.setNlbIpVersion("IPV4");
        applySettings(nlb, details);
        Map<String, Object> backendSets = NetworkLoadBalancerRequests.map(details, "backendSets");
        if (backendSets != null) {
            backendSets.forEach((name, set) -> nlb.getBackendSets().put(name, NetworkLoadBalancerRequests.backendSet(
                    name, NetworkLoadBalancerRequests.asMap(set, "backendSets." + name), null)));
        }
        Map<String, Object> listeners = NetworkLoadBalancerRequests.map(details, "listeners");
        if (listeners != null) {
            listeners.forEach((name, listener) -> nlb.getListeners().put(name, NetworkLoadBalancerRequests.listener(
                    name, NetworkLoadBalancerRequests.asMap(listener, "listeners." + name), null)));
        }
        networkReferences.requireSubnets(List.of(nlb.getSubnetId()));
        networkReferences.requireNsgs(nlb.getNetworkSecurityGroupIds());
        nlb.getBackendSets().values().forEach(set -> requireTargets(set.backends().values()));
        NetworkLoadBalancerRequests.requireConsistent(nlb);

        nlb.setId(Ocids.generate("networkloadbalancer", ociContext.realm(), ociContext.regionCode()));
        nlb.setTenancyId(ociContext.tenancyId());
        nlb.setRegion(ociContext.region());
        nlb.setLifecycleState("ACTIVE");
        nlb.setTimeCreated(clock.instant().toString());
        nlb.setEtag(Etags.newEtag());
        if (live()) {
            dataPlane.publish(nlb);
        }
        store(nlb, () -> dataPlane.remove(nlb.getId()));
        return new Changed(new StoredNetworkLoadBalancer(nlb),
                record("CREATE_NETWORK_LOAD_BALANCER", "CREATED", nlb));
    }

    /** What both a create and an update can set. */
    private static void applySettings(StoredNetworkLoadBalancer nlb, Map<String, Object> details) {
        for (String field : FIXED_ADDRESSES) {
            Object value = details.get(field);
            boolean set = value instanceof Collection<?> items ? !items.isEmpty()
                    : NetworkLoadBalancerRequests.string(details, field) != null;
            if (set) {
                throw OciException.notImplemented(field + " is not emulated by floci-oci: a network load balancer is "
                        + "reached at the address of floci-oci");
            }
        }
        nlb.setNlbIpVersion(NetworkLoadBalancerRequests.choice(details, "nlbIpVersion", IP_VERSIONS,
                nlb.getNlbIpVersion()));
        nlb.setPreserveSourceDestination(NetworkLoadBalancerRequests.flag(details, "isPreserveSourceDestination",
                nlb.isPreserveSourceDestination()));
        nlb.setSymmetricHashEnabled(NetworkLoadBalancerRequests.flag(details, "isSymmetricHashEnabled",
                nlb.isSymmetricHashEnabled()));
        if (details.get("freeformTags") != null) {
            nlb.setFreeformTags(NetworkLoadBalancerRequests.freeformTags(details));
        }
        if (details.get("definedTags") != null) {
            nlb.setDefinedTags(NetworkLoadBalancerRequests.nestedTags(details, "definedTags"));
        }
        if (details.get("securityAttributes") != null) {
            nlb.setSecurityAttributes(NetworkLoadBalancerRequests.nestedTags(details, "securityAttributes"));
        }
    }

    /** A network load balancer, a deleted one included, which stays readable as DELETED. */
    synchronized StoredNetworkLoadBalancer get(String id) {
        return new StoredNetworkLoadBalancer(networkLoadBalancers.get(id).orElseThrow(() -> notFound(id)));
    }

    /** One that is not deleted: what belongs to a deleted one reads as not found. */
    synchronized StoredNetworkLoadBalancer active(String id) {
        StoredNetworkLoadBalancer nlb = get(id);
        if (deleted(nlb)) {
            throw notFound(id);
        }
        return nlb;
    }

    synchronized List<StoredNetworkLoadBalancer> list(String compartmentId, String lifecycleState,
                                                      String displayName, String sortBy, String sortOrder) {
        NetworkLoadBalancerRequests.requireChoice(lifecycleState, LIFECYCLE_STATES, "lifecycleState");
        return networkLoadBalancers.scan(k -> true).stream()
                .filter(nlb -> compartmentId.equals(nlb.getCompartmentId()))
                .filter(nlb -> lifecycleState == null || lifecycleState.equals(nlb.getLifecycleState()))
                .filter(nlb -> displayName == null || displayName.equals(nlb.getDisplayName()))
                .sorted(order(sortBy, sortOrder))
                .toList();
    }

    /** By {@code timeCreated}, newest first, unless the request says otherwise; {@code displayName} ascends. */
    private static Comparator<StoredNetworkLoadBalancer> order(String sortBy, String sortOrder) {
        boolean byName = "displayName".equals(sortBy);
        Comparator<StoredNetworkLoadBalancer> order = byName
                ? Comparator.comparing(StoredNetworkLoadBalancer::getDisplayName)
                : Timestamps.byTime(StoredNetworkLoadBalancer::getTimeCreated);
        return (sortOrder == null ? byName : "ASC".equals(sortOrder)) ? order : order.reversed();
    }

    String update(String id, Map<String, Object> details, String ifMatch) {
        return mutate(id, ifMatch, "UPDATE_NETWORK_LOAD_BALANCER", "UPDATED", nlb -> {
            String displayName = NetworkLoadBalancerRequests.string(details, "displayName");
            if (displayName != null) {
                nlb.setDisplayName(displayName);
            }
            applySettings(nlb, details);
        });
    }

    String delete(String id, String ifMatch) {
        return mutate(id, ifMatch, "DELETE_NETWORK_LOAD_BALANCER", "DELETED",
                nlb -> nlb.setLifecycleState("DELETED"));
    }

    String changeCompartment(String id, String compartmentId, String ifMatch) {
        return mutate(id, ifMatch, "CHANGE_COMPARTMENT", "UPDATED", nlb -> nlb.setCompartmentId(compartmentId));
    }

    String updateNetworkSecurityGroups(String id, Map<String, Object> details, String ifMatch) {
        List<String> nsgIds = NetworkReferences.ids(details.get("networkSecurityGroupIds"), "networkSecurityGroupIds");
        try (NetworkClaims.Claim claim = NetworkClaims.claim(nsgIds)) {
            return mutate(id, ifMatch, "UPDATE_NSGS", "UPDATED", nlb -> {
                networkReferences.requireNsgs(nsgIds);
                nlb.setNetworkSecurityGroupIds(nsgIds);
            });
        }
    }

    StoredNlbBackendSet backendSet(String id, String name) {
        return backendSet(active(id), name);
    }

    static StoredNlbBackendSet backendSet(StoredNetworkLoadBalancer nlb, String name) {
        return found(nlb.getBackendSets().get(name), "Backend set", name);
    }

    static StoredNlbBackend backend(StoredNlbBackendSet set, String name) {
        return found(set.backends().get(name), "Backend", name);
    }

    static StoredNlbListener listener(StoredNetworkLoadBalancer nlb, String name) {
        return found(nlb.getListeners().get(name), "Listener", name);
    }

    String createBackendSet(String id, Map<String, Object> details, String ifMatch) {
        String name = NetworkLoadBalancerRequests.requireString(details, "name");
        NetworkLoadBalancerRequests.requireString(details, "policy");
        StoredNlbBackendSet set = NetworkLoadBalancerRequests.backendSet(name, details, null);
        return mutate(id, ifMatch, "CREATE_BACKENDSET", "CREATED", nlb -> {
            requireTargets(set.backends().values());
            requireNew(nlb.getBackendSets().putIfAbsent(name, set), "Backend set", name);
        });
    }

    String updateBackendSet(String id, String name, Map<String, Object> details, String ifMatch) {
        return mutate(id, ifMatch, "UPDATE_BACKENDSET", "UPDATED", nlb -> {
            StoredNlbBackendSet current = backendSet(nlb, name);
            StoredNlbBackendSet changed = NetworkLoadBalancerRequests.backendSet(name, details, current);
            requireTargets(changed.backends().values().stream()
                    .filter(backend -> !current.backends().containsKey(backend.name())
                            || !Objects.equals(backend.targetId(), current.backends().get(backend.name()).targetId()))
                    .toList());
            nlb.getBackendSets().put(name, changed);
        });
    }

    /** "You cannot delete a backend set used by an active listener" (Deleting a Backend Set); the code is inferred. */
    String deleteBackendSet(String id, String name, String ifMatch) {
        return mutate(id, ifMatch, "DELETE_BACKENDSET", "DELETED", nlb -> {
            backendSet(nlb, name);
            nlb.getListeners().values().stream().filter(listener -> name.equals(listener.defaultBackendSetName()))
                    .findFirst().ifPresent(listener -> {
                        throw OciException.conflict("Backend set " + name + " is used by listener " + listener.name());
                    });
            nlb.getBackendSets().remove(name);
        });
    }

    String updateHealthChecker(String id, String backendSetName, Map<String, Object> details, String ifMatch) {
        return mutate(id, ifMatch, "UPDATE_HEALTH_CHECKER", "UPDATED", nlb -> {
            StoredNlbBackendSet set = backendSet(nlb, backendSetName);
            nlb.getBackendSets().put(backendSetName, set.withHealthChecker(
                    NetworkLoadBalancerRequests.healthChecker(details, set.healthChecker())));
        });
    }

    String createBackend(String id, String backendSetName, Map<String, Object> details, String ifMatch) {
        StoredNlbBackend backend = NetworkLoadBalancerRequests.backend(details, null);
        return mutateBackends(id, backendSetName, ifMatch, "CREATE_BACKEND", "CREATED", backends -> {
            requireTargets(List.of(backend));
            requireNew(backends.putIfAbsent(backend.name(), backend), "Backend", backend.name());
        });
    }

    String updateBackend(String id, String backendSetName, String name, Map<String, Object> details, String ifMatch) {
        return mutateBackends(id, backendSetName, ifMatch, "UPDATE_BACKEND", "UPDATED", backends -> backends.put(name,
                NetworkLoadBalancerRequests.backend(details, found(backends.get(name), "Backend", name))));
    }

    String deleteBackend(String id, String backendSetName, String name, String ifMatch) {
        return mutateBackends(id, backendSetName, ifMatch, "DELETE_BACKEND", "DELETED",
                backends -> found(backends.remove(name), "Backend", name));
    }

    private String mutateBackends(String id, String backendSetName, String ifMatch, String type, String action,
                                  Consumer<Map<String, StoredNlbBackend>> change) {
        return mutate(id, ifMatch, type, action, nlb -> {
            StoredNlbBackendSet set = backendSet(nlb, backendSetName);
            Map<String, StoredNlbBackend> backends = new LinkedHashMap<>(set.backends());
            change.accept(backends);
            nlb.getBackendSets().put(backendSetName, set.withBackends(backends));
        });
    }

    private void requireTargets(Collection<StoredNlbBackend> backends) {
        for (StoredNlbBackend backend : backends) {
            if (backend.targetId() != null) {
                backendTargets.requireTarget(ociContext.tenancyId(), ociContext.region(), backend.targetId());
            }
        }
    }

    Changed createListener(String id, Map<String, Object> details, String ifMatch) {
        String name = NetworkLoadBalancerRequests.requireString(details, "name");
        StoredNlbListener listener = NetworkLoadBalancerRequests.listener(name, details, null);
        return change(id, ifMatch, "CREATE_LISTENER", "CREATED",
                nlb -> requireNew(nlb.getListeners().putIfAbsent(name, listener), "Listener", name));
    }

    String updateListener(String id, String name, Map<String, Object> details, String ifMatch) {
        return mutate(id, ifMatch, "UPDATE_LISTENER", "UPDATED", nlb -> nlb.getListeners().put(name,
                NetworkLoadBalancerRequests.listener(name, details, listener(nlb, name))));
    }

    Changed deleteListener(String id, String name, String ifMatch) {
        return change(id, ifMatch, "DELETE_LISTENER", "DELETED",
                nlb -> found(nlb.getListeners().remove(name), "Listener", name));
    }

    Map<String, Object> health(String id) {
        return rollUp(active(id));
    }

    List<Map<String, Object>> healths(String compartmentId, String sortBy, String sortOrder) {
        return list(compartmentId, "ACTIVE", null, sortBy, sortOrder).stream().map(nlb -> {
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("networkLoadBalancerId", nlb.getId());
            summary.put("status", rollUp(nlb).get("status"));
            return summary;
        }).toList();
    }

    private Map<String, Object> rollUp(StoredNetworkLoadBalancer nlb) {
        Map<String, String> statuses = new LinkedHashMap<>();
        nlb.getBackendSets().forEach((name, set) -> statuses.put(name, backendSetStatus(backendStatuses(nlb, set))));
        return healthWire(LoadBalancerHealthRules.loadBalancerStatus(statuses.values(), true), statuses,
                "StateBackendSetNames", "totalBackendSetCount");
    }

    Map<String, Object> backendSetHealth(String id, String backendSetName) {
        StoredNetworkLoadBalancer nlb = active(id);
        Map<String, String> statuses = backendStatuses(nlb, backendSet(nlb, backendSetName));
        return healthWire(backendSetStatus(statuses), statuses, "StateBackendNames", "totalBackendCount");
    }

    private static String backendSetStatus(Map<String, String> backendStatuses) {
        return LoadBalancerHealthRules.backendSetStatus(backendStatuses.values(), true);
    }

    private Map<String, String> backendStatuses(StoredNetworkLoadBalancer nlb, StoredNlbBackendSet set) {
        Map<String, String> statuses = new LinkedHashMap<>();
        set.backends().keySet().forEach(name -> statuses.put(name, live()
                ? healthChecker.health(nlb.getId(), set.name(), name).status() : LoadBalancerHealthRules.UNKNOWN));
        return statuses;
    }

    private static Map<String, Object> healthWire(String status, Map<String, String> parts, String listSuffix,
                                                  String countField) {
        Map<String, Object> wire = new LinkedHashMap<>();
        wire.put("status", status);
        for (String state : HEALTH_LISTS) {
            wire.put(state.toLowerCase(Locale.ROOT) + listSuffix, parts.entrySet().stream()
                    .filter(part -> state.equals(part.getValue())).map(Map.Entry::getKey).toList());
        }
        wire.put(countField, parts.size());
        return wire;
    }

    Map<String, Object> backendHealth(String id, String backendSetName, String backendName) {
        backend(backendSet(id, backendSetName), backendName);
        Map<String, Object> wire = new LinkedHashMap<>();
        NetworkLoadBalancerHealthChecker.Health health = live()
                ? healthChecker.health(id, backendSetName, backendName) : null;
        wire.put("status", health == null ? LoadBalancerHealthRules.UNKNOWN : health.status());
        wire.put("healthCheckResults", health == null || health.timestamp() == null ? List.of()
                : List.of(Map.of("timestamp", health.timestamp().toString(),
                        "healthCheckStatus", health.lastResult())));
        return wire;
    }

    /** ACTIVE for a backend that new traffic goes to, STANDBY for any other, UNKNOWN before its first check. */
    Map<String, Object> operationalStatus(String id, String backendSetName, String backendName) {
        backend(backendSet(id, backendSetName), backendName);
        boolean checked = live() && !LoadBalancerHealthRules.UNKNOWN.equals(
                healthChecker.health(id, backendSetName, backendName).status());
        return Map.of("status", !checked ? LoadBalancerHealthRules.UNKNOWN
                : dataPlane.takesTraffic(id, backendSetName, backendName) ? "ACTIVE" : "STANDBY");
    }

    StoredWorkRequest workRequest(String workRequestId) {
        return workRequests.get(WR_SERVICE, workRequestId);
    }

    List<StoredWorkRequest> listWorkRequests(String compartmentId) {
        return workRequests.list(WR_SERVICE, compartmentId).stream()
                .sorted(Timestamps.byTime(StoredWorkRequest::getTimeAccepted).reversed())
                .toList();
    }

    private String mutate(String id, String ifMatch, String type, String action,
                          Consumer<StoredNetworkLoadBalancer> change) {
        return change(id, ifMatch, type, action, change).workRequestId();
    }

    /** Applies {@code change} to a copy and stores it once every check has passed and the data plane took it. */
    private synchronized Changed change(String id, String ifMatch, String type, String action,
                                        Consumer<StoredNetworkLoadBalancer> change) {
        StoredNetworkLoadBalancer before = active(id);
        Etags.checkIfMatch(ifMatch, before.getEtag());
        StoredNetworkLoadBalancer nlb = new StoredNetworkLoadBalancer(before);
        change.accept(nlb);
        NetworkLoadBalancerRequests.requireConsistent(nlb);
        nlb.setTimeUpdated(clock.instant().toString());
        nlb.setEtag(Etags.newEtag());
        if (live() && !deleted(nlb)) {
            dataPlane.publish(nlb);
        }
        store(nlb, () -> dataPlane.publish(before));
        if (live() && deleted(nlb)) {
            dataPlane.remove(id);
        }
        return new Changed(nlb, record(type, action, nlb));
    }

    /** Stores {@code nlb}; when that fails, {@code undo} takes the data plane back to what is stored. */
    private void store(StoredNetworkLoadBalancer nlb, Runnable undo) {
        try {
            networkLoadBalancers.put(nlb.getId(), nlb);
        } catch (RuntimeException e) {
            if (live()) {
                undo.run();
            }
            throw e;
        }
    }

    private String record(String type, String action, StoredNetworkLoadBalancer nlb) {
        return workRequests.succeeded(WR_SERVICE, type, nlb.getCompartmentId(),
                List.of(WorkRequestService.resource(ENTITY_TYPE, action, nlb.getId(),
                        API_PREFIX + "/networkLoadBalancers/" + nlb.getId())));
    }

    private static boolean deleted(StoredNetworkLoadBalancer nlb) {
        return "DELETED".equals(nlb.getLifecycleState());
    }

    private static OciException notFound(String id) {
        return OciException.notAuthorizedOrNotFound(
                "Authorization failed or requested resource not found: network load balancer " + id);
    }

    private static <T> T found(T value, String kind, String name) {
        if (value == null) {
            throw OciException.notAuthorizedOrNotFound(kind + " " + name + " not found");
        }
        return value;
    }

    private static void requireNew(Object existing, String kind, String name) {
        if (existing != null) {
            throw OciException.conflict(kind + " " + name + " already exists");
        }
    }
}
