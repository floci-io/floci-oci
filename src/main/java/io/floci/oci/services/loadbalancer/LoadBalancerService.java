package io.floci.oci.services.loadbalancer;

import io.floci.core.lifecycle.Resettable;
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
import io.floci.oci.core.common.ServiceDescriptor;
import io.floci.oci.core.common.ServiceRegistry;
import io.floci.oci.core.storage.TenancyAwareStorageBackend;
import io.floci.oci.core.workrequest.StoredWorkRequest;
import io.floci.oci.core.workrequest.WorkRequestService;
import io.floci.oci.services.loadbalancer.model.StoredBackend;
import io.floci.oci.services.loadbalancer.model.StoredBackendSet;
import io.floci.oci.services.loadbalancer.model.StoredCertificate;
import io.floci.oci.services.loadbalancer.model.StoredListener;
import io.floci.oci.services.loadbalancer.model.StoredLoadBalancer;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.math.BigDecimal;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Load Balancer management plane, API version {@code 20170115} (oci-go-sdk/loadbalancer
 * LoadBalancerClient, served on the {@code iaas} host). Every mutation completes synchronously and
 * records a work request that has already SUCCEEDED; Terraform takes a new load balancer's id from
 * that work request's {@code loadBalancerId}.
 *
 * <p>Unless {@code floci-oci.services.loadbalancer.mock} is set, every stored change is handed to
 * the {@link LoadBalancerDataPlane}, which binds a host port per listener and forwards to the
 * backends, and to the {@link LoadBalancerHealthChecker}, whose results the health operations
 * report. In mock mode nothing listens and health reads UNKNOWN.
 *
 * <p>Hostnames and custom SSL cipher suites are not emulated, and neither is TLS to backend sets:
 * requests that need them answer 501 MethodNotImplemented.
 */
@ApplicationScoped
public class LoadBalancerService implements Resettable, CompartmentUsage, NetworkUsage {

    private static final Logger LOG = Logger.getLogger(LoadBalancerService.class);
    static final String WR_SERVICE = "loadbalancer";
    static final String API_PREFIX = "/20170115";
    private static final String ENTITY_TYPE = "loadbalancer";
    /** The address every load balancer reports until a data plane binds one (inferred). */
    static final String LOCAL_ADDRESS = "127.0.0.1";
    static final String DEFAULT_REQUEST_ID_HEADER = "X-Request-Id";
    static final String UNKNOWN = "UNKNOWN";

    static final Set<String> LIFECYCLE_STATES = Set.of("CREATING", "FAILED", "ACTIVE", "DELETING", "DELETED");
    private static final Set<String> IP_MODES = Set.of("IPV4", "IPV6");
    private static final Set<String> SORT_FIELDS = Set.of("TIMECREATED", "DISPLAYNAME");
    private static final Set<String> SORT_ORDERS = Set.of("ASC", "DESC");
    /** Embedded maps of CreateLoadBalancerDetails whose resources floci-oci does not emulate. */
    private static final List<String> UNSUPPORTED_EMBEDDED = List.of("hostnames", "sslCipherSuites");

    /** HealthChecker defaults for the fields HealthCheckerDetails leaves optional. */
    static final int DEFAULT_HEALTH_PORT = 0;
    static final int DEFAULT_RETURN_CODE = 200;
    static final int DEFAULT_RETRIES = 3;
    static final int DEFAULT_TIMEOUT_MILLIS = 3000;
    static final int DEFAULT_INTERVAL_MILLIS = 10000;
    static final String DEFAULT_RESPONSE_BODY_REGEX = ".*";
    static final String DEFAULT_URL_PATH = "/";

    /** An RFC 6265 cookie name (an RFC 7230 token), which the wildcard "*" is one of. */
    private static final Pattern COOKIE_NAME = Pattern.compile("[!#$%&'*+.^_`|~0-9A-Za-z-]+");
    /** An RFC 6265 attribute value: no control character and no semicolon. */
    private static final Pattern COOKIE_ATTRIBUTE = Pattern.compile("[\\x20-\\x7E&&[^;]]+");

    private final StorageBackend<String, StoredLoadBalancer> loadBalancers;
    private final EmulatorConfig config;
    private final ServiceRegistry serviceRegistry;
    private final WorkRequestService workRequests;
    private final OciContext ociContext;
    private final NetworkReferences networkReferences;
    private final LoadBalancerDataPlane dataPlane;
    private final LoadBalancerHealthChecker healthChecker;
    private final Clock clock;

    @Inject
    public LoadBalancerService(StorageFactory storageFactory, EmulatorConfig config, ServiceRegistry serviceRegistry,
                               WorkRequestService workRequests, OciContext ociContext,
                               Instance<NetworkReferences> networkReferences, LoadBalancerDataPlane dataPlane,
                               LoadBalancerHealthChecker healthChecker) {
        this(storageFactory.create("loadbalancer", "loadbalancer-loadbalancers.json",
                        new TypeReference<Map<String, StoredLoadBalancer>>() {}),
                config, serviceRegistry, workRequests, ociContext, NetworkReferences.of(networkReferences),
                dataPlane, healthChecker, Clock.systemUTC());
    }

    /** Storage-injecting constructor for tests; the data plane and checker may be null in mock mode. */
    LoadBalancerService(StorageBackend<String, StoredLoadBalancer> loadBalancers, EmulatorConfig config,
                        ServiceRegistry serviceRegistry, WorkRequestService workRequests, OciContext ociContext,
                        NetworkReferences networkReferences, LoadBalancerDataPlane dataPlane,
                        LoadBalancerHealthChecker healthChecker, Clock clock) {
        this.loadBalancers = loadBalancers;
        this.config = config;
        this.serviceRegistry = serviceRegistry;
        this.workRequests = workRequests;
        this.ociContext = ociContext;
        this.networkReferences = networkReferences;
        this.dataPlane = dataPlane;
        this.healthChecker = healthChecker;
        this.clock = clock;
    }

    void onStart(@Observes StartupEvent ev) {
        serviceRegistry.register(ServiceDescriptor.builder("loadbalancer")
                .enabled(config.services().loadbalancer().enabled())
                .storageKey("loadbalancer")
                .resourceClasses(LoadBalancerController.class)
                .build());
        if (live() && config.services().loadbalancer().enabled()) {
            dataPlane.onHostPortMoved(this::storeMovedHostPort);
            restorePersistedListeners();
        }
    }

    /**
     * Stores the host port a listener moved to after its first one could not be bound, so a
     * restart with persistent storage reclaims that port and not the one it never held. Skipped
     * when the listener is gone or has moved again since.
     */
    synchronized void storeMovedHostPort(LoadBalancerDataPlane.MovedHostPort moved) {
        String partition = TenancyAwareStorageBackend.regionalPartition(moved.tenancyId(), moved.region());
        Optional<StoredLoadBalancer> stored =
                TenancyAwareStorageBackend.getIn(loadBalancers, partition, moved.loadBalancerId());
        if (stored.isEmpty() || "DELETED".equals(stored.get().getLifecycleState())) {
            return;
        }
        StoredListener listener = stored.get().getListeners().get(moved.listenerName());
        boolean current = dataPlane.hostPort(moved.loadBalancerId(), moved.listenerName())
                .filter(port -> port == moved.hostPort()).isPresent();
        if (listener == null || !current || Objects.equals(listener.getHostPort(), moved.hostPort())) {
            return;
        }
        StoredLoadBalancer updated = new StoredLoadBalancer(stored.get());
        updated.getListeners().get(moved.listenerName()).setHostPort(moved.hostPort());
        TenancyAwareStorageBackend.putIn(loadBalancers, partition, updated.getId(), updated);
    }

    /** Whether listeners carry traffic and health checks run: everything but mock mode. */
    private boolean live() {
        return !config.services().loadbalancer().mock();
    }

    /** Binds the listeners of every stored load balancer again, on their old host ports when still free. */
    synchronized void restorePersistedListeners() {
        for (StoredLoadBalancer lb : TenancyAwareStorageBackend.scanAll(loadBalancers)) {
            if (!"ACTIVE".equals(lb.getLifecycleState())) {
                continue;
            }
            try {
                applyDataPlane(lb);
                TenancyAwareStorageBackend.putIn(loadBalancers,
                        TenancyAwareStorageBackend.regionalPartition(lb.getTenancyId(), lb.getRegion()), lb.getId(), lb);
            } catch (RuntimeException e) {
                LOG.warnv("Could not restore the listeners of load balancer {0}: {1}", lb.getId(), e.getMessage());
            }
        }
    }

    private void applyDataPlane(StoredLoadBalancer lb) {
        if ("DELETED".equals(lb.getLifecycleState())) {
            dataPlane.remove(lb.getId());
            healthChecker.remove(lb.getId());
        } else {
            dataPlane.publish(lb);
            healthChecker.sync(lb);
        }
    }

    @Override
    public synchronized void clear() {
        if (live()) {
            dataPlane.clear();
            healthChecker.clear();
        }
        loadBalancers.clear();
    }

    @Override
    public List<String> resourcesIn(String tenancyId, String compartmentId) {
        return CompartmentUsage.live(loadBalancers, tenancyId, compartmentId, StoredLoadBalancer::getCompartmentId,
                StoredLoadBalancer::getLifecycleState, lb -> "load balancer " + lb.getId()).toList();
    }

    @Override
    public List<String> resourcesUsing(String networkId) {
        return NetworkUsage.using(loadBalancers.scan(k -> true), networkId, StoredLoadBalancer::getLifecycleState,
                lb -> NetworkUsage.ids(lb.getSubnetIds(), lb.getNetworkSecurityGroupIds()),
                lb -> "load balancer " + lb.getId()).toList();
    }

    // ── Load balancers ─────────────────────────────────────────────────────────

    /** The subnets and NSGs are claimed from their check until the load balancer is stored. */
    public String createLoadBalancer(Map<String, Object> details) {
        try (NetworkClaims.Claim claim = NetworkClaims.claim(
                NetworkUsage.ids(details.get("subnetIds"), details.get("networkSecurityGroupIds")))) {
            return create(details);
        }
    }

    private synchronized String create(Map<String, Object> details) {
        String compartmentId = requireString(details, "compartmentId");
        String displayName = requireString(details, "displayName");
        String shapeName = requireString(details, "shapeName");
        LoadBalancerCatalog.requireShape(shapeName);
        Map<String, Object> shapeDetails = shapeDetails(shapeName, map(details, "shapeDetails"));
        List<String> subnetIds = NetworkReferences.ids(details.get("subnetIds"), "subnetIds");
        if (subnetIds.isEmpty()) {
            throw OciException.missingParameter("Missing required parameter: subnetIds");
        }
        List<String> nsgIds = NetworkReferences.ids(details.get("networkSecurityGroupIds"), "networkSecurityGroupIds");
        String ipMode = string(details, "ipMode");
        if (ipMode != null && !IP_MODES.contains(ipMode)) {
            throw OciException.invalidParameter("Invalid ipMode: " + ipMode + "; expected IPV4 or IPV6");
        }
        requireNoReservedIps(details);
        for (String field : UNSUPPORTED_EMBEDDED) {
            Map<String, Object> embedded = map(details, field);
            if (embedded != null && !embedded.isEmpty()) {
                throw OciException.notImplemented("Load balancer " + field + " are not emulated by floci-oci");
            }
        }

        StoredLoadBalancer lb = new StoredLoadBalancer();
        Map<String, Object> backendSets = map(details, "backendSets");
        if (backendSets != null) {
            for (Map.Entry<String, Object> entry : backendSets.entrySet()) {
                lb.getBackendSets().put(entry.getKey(), backendSet(entry.getKey(), asMap(entry.getValue(),
                        "backendSets." + entry.getKey())));
            }
        }
        Map<String, Object> certificates = map(details, "certificates");
        if (certificates != null) {
            for (Map.Entry<String, Object> entry : certificates.entrySet()) {
                addCertificate(lb, LoadBalancerSsl.certificate(asMap(entry.getValue(),
                        "certificates." + entry.getKey())));
            }
        }
        Map<String, Object> ruleSets = map(details, "ruleSets");
        if (ruleSets != null) {
            for (Map.Entry<String, Object> entry : ruleSets.entrySet()) {
                lb.getRuleSets().put(entry.getKey(), LoadBalancerRuleSets.items(asMap(entry.getValue(),
                        "ruleSets." + entry.getKey()), "ruleSets." + entry.getKey() + "."));
            }
        }
        Map<String, Object> pathRouteSets = map(details, "pathRouteSets");
        if (pathRouteSets != null) {
            for (Map.Entry<String, Object> entry : pathRouteSets.entrySet()) {
                lb.getPathRouteSets().put(entry.getKey(), LoadBalancerPathRouteSets.pathRoutes(
                        asMap(entry.getValue(), "pathRouteSets." + entry.getKey()),
                        lb.getBackendSets().keySet(), "pathRouteSets." + entry.getKey() + "."));
            }
        }
        Map<String, Object> listeners = map(details, "listeners");
        if (listeners != null) {
            for (Map.Entry<String, Object> entry : listeners.entrySet()) {
                addListener(lb, listener(lb, entry.getKey(), asMap(entry.getValue(), "listeners." + entry.getKey())));
            }
        }
        LoadBalancerRuleSets.requireFits(lb);
        networkReferences.requireSubnets(subnetIds);
        networkReferences.requireNsgs(nsgIds);

        lb.setId(Ocids.generate("loadbalancer", ociContext.realm(), ociContext.regionCode()));
        lb.setCompartmentId(compartmentId);
        lb.setDisplayName(displayName);
        lb.setShapeName(shapeName);
        lb.setShapeDetails(shapeDetails);
        lb.setPrivate(Boolean.TRUE.equals(bool(details, "isPrivate")));
        lb.setDeleteProtectionEnabled(Boolean.TRUE.equals(bool(details, "isDeleteProtectionEnabled")));
        lb.setRequestIdEnabled(Boolean.TRUE.equals(bool(details, "isRequestIdEnabled")));
        lb.setRequestIdHeader(requestIdHeader(string(details, "requestIdHeader")));
        lb.setIpMode(ipMode != null ? ipMode : "IPV4");
        lb.setIpAddresses(new ArrayList<>(List.of(LOCAL_ADDRESS)));
        lb.setSubnetIds(new ArrayList<>(subnetIds));
        lb.setNetworkSecurityGroupIds(new ArrayList<>(nsgIds));
        lb.setFreeformTags(freeformTags(details));
        lb.setDefinedTags(nestedTags(details, "definedTags"));
        lb.setSecurityAttributes(nestedTags(details, "securityAttributes"));
        lb.setLifecycleState("ACTIVE");
        lb.setTimeCreated(clock.instant().toString());
        lb.setEtag(Etags.newEtag());
        lb.setTenancyId(ociContext.tenancyId());
        lb.setRegion(ociContext.region());
        if (live()) {
            applyDataPlane(lb);
        }
        loadBalancers.put(lb.getId(), lb);
        return record("CreateLoadBalancer", "CREATED", lb);
    }

    /** Throws 404 unless the load balancer exists and has not been deleted. */
    /** A read and the load balancer's etag, taken together so neither can change in between. */
    public record Versioned<T>(T body, String etag) {
    }

    /** Runs {@code read} and takes the load balancer's etag under the same lock. */
    public synchronized <T> Versioned<T> withEtag(String loadBalancerId, Supplier<T> read) {
        T body = read.get();
        return new Versioned<>(body, getLoadBalancer(loadBalancerId).getEtag());
    }

    public synchronized void requireLoadBalancer(String loadBalancerId) {
        active(loadBalancerId);
    }

    public synchronized StoredLoadBalancer getLoadBalancer(String loadBalancerId) {
        return new StoredLoadBalancer(find(loadBalancerId));
    }

    public synchronized List<StoredLoadBalancer> listLoadBalancers(String compartmentId, String displayName,
                                                                   String lifecycleState, String sortBy,
                                                                   String sortOrder) {
        if (lifecycleState != null && !LIFECYCLE_STATES.contains(lifecycleState)) {
            throw OciException.invalidParameter("Invalid lifecycleState: " + lifecycleState);
        }
        if (sortBy != null && !SORT_FIELDS.contains(sortBy)) {
            throw OciException.invalidParameter("Invalid sortBy: " + sortBy + "; expected TIMECREATED or DISPLAYNAME");
        }
        if (sortOrder != null && !SORT_ORDERS.contains(sortOrder)) {
            throw OciException.invalidParameter("Invalid sortOrder: " + sortOrder + "; expected ASC or DESC");
        }
        boolean byName = "DISPLAYNAME".equals(sortBy);
        Comparator<StoredLoadBalancer> order = byName
                ? Comparator.comparing(StoredLoadBalancer::getDisplayName)
                : Comparator.comparing(StoredLoadBalancer::getTimeCreated);
        boolean descending = sortOrder != null ? "DESC".equals(sortOrder) : !byName;
        if (descending) {
            order = order.reversed();
        }
        return loadBalancers.scan(k -> true).stream()
                .filter(lb -> compartmentId.equals(lb.getCompartmentId()))
                .filter(lb -> displayName == null || displayName.equals(lb.getDisplayName()))
                .filter(lb -> lifecycleState == null || lifecycleState.equals(lb.getLifecycleState()))
                .sorted(order)
                .map(StoredLoadBalancer::new)
                .toList();
    }

    public String updateLoadBalancer(String loadBalancerId, Map<String, Object> details, String ifMatch) {
        return mutate(loadBalancerId, ifMatch, "UpdateLoadBalancer", lb -> {
            requireNoReservedIps(details);
            String displayName = string(details, "displayName");
            if (displayName != null) {
                lb.setDisplayName(displayName);
            }
            Boolean deleteProtection = bool(details, "isDeleteProtectionEnabled");
            if (deleteProtection != null) {
                lb.setDeleteProtectionEnabled(deleteProtection);
            }
            Boolean requestIdEnabled = bool(details, "isRequestIdEnabled");
            if (requestIdEnabled != null) {
                lb.setRequestIdEnabled(requestIdEnabled);
            }
            if (details.containsKey("requestIdHeader")) {
                lb.setRequestIdHeader(requestIdHeader(string(details, "requestIdHeader")));
            }
            if (details.get("freeformTags") != null) {
                lb.setFreeformTags(freeformTags(details));
            }
            if (details.get("definedTags") != null) {
                lb.setDefinedTags(nestedTags(details, "definedTags"));
            }
            if (details.get("securityAttributes") != null) {
                lb.setSecurityAttributes(nestedTags(details, "securityAttributes"));
            }
        });
    }

    public String deleteLoadBalancer(String loadBalancerId, String ifMatch) {
        return mutate(loadBalancerId, ifMatch, "DeleteLoadBalancer", "DELETED", lb -> {
            if (lb.isDeleteProtectionEnabled()) {
                throw OciException.conflict("Load balancer " + loadBalancerId
                        + " has delete protection enabled; disable it before deleting the load balancer");
            }
            lb.setLifecycleState("DELETED");
        });
    }

    public String changeCompartment(String loadBalancerId, Map<String, Object> details, String ifMatch) {
        String compartmentId = requireString(details, "compartmentId");
        return mutate(loadBalancerId, ifMatch, "ChangeLoadBalancerCompartment", lb -> lb.setCompartmentId(compartmentId));
    }

    public String updateShape(String loadBalancerId, Map<String, Object> details, String ifMatch) {
        String shapeName = requireString(details, "shapeName");
        LoadBalancerCatalog.requireShape(shapeName);
        Map<String, Object> shapeDetails = shapeDetails(shapeName, map(details, "shapeDetails"));
        return mutate(loadBalancerId, ifMatch, "UpdateLoadBalancerShape", lb -> {
            lb.setShapeName(shapeName);
            lb.setShapeDetails(shapeDetails);
        });
    }

    public String updateNetworkSecurityGroups(String loadBalancerId, Map<String, Object> details, String ifMatch) {
        List<String> nsgIds = NetworkReferences.ids(details.get("networkSecurityGroupIds"), "networkSecurityGroupIds");
        try (NetworkClaims.Claim claim = NetworkClaims.claim(nsgIds)) {
            return mutate(loadBalancerId, ifMatch, "UpdateNetworkSecurityGroups", lb -> {
                networkReferences.requireNsgs(nsgIds);
                lb.setNetworkSecurityGroupIds(new ArrayList<>(nsgIds));
            });
        }
    }

    // ── Backend sets ───────────────────────────────────────────────────────────

    public synchronized List<StoredBackendSet> listBackendSets(String loadBalancerId) {
        return active(loadBalancerId).getBackendSets().values().stream().map(StoredBackendSet::new).toList();
    }

    public synchronized StoredBackendSet getBackendSet(String loadBalancerId, String backendSetName) {
        return new StoredBackendSet(backendSet(active(loadBalancerId), backendSetName));
    }

    public String createBackendSet(String loadBalancerId, Map<String, Object> details, String ifMatch) {
        String name = requireString(details, "name");
        return mutate(loadBalancerId, ifMatch, "CreateBackendSet", lb -> {
            if (lb.getBackendSets().containsKey(name)) {
                throw OciException.conflict("Backend set " + name + " already exists in load balancer "
                        + loadBalancerId);
            }
            lb.getBackendSets().put(name, backendSet(name, details));
        });
    }

    public String updateBackendSet(String loadBalancerId, String backendSetName, Map<String, Object> details,
                                   String ifMatch) {
        return mutate(loadBalancerId, ifMatch, "UpdateBackendSet", lb -> {
            backendSet(lb, backendSetName);
            StoredBackendSet updated = backendSet(backendSetName, details);
            lb.getBackendSets().put(backendSetName, updated);
            requireCookiesFit(lb);
        });
    }

    public String deleteBackendSet(String loadBalancerId, String backendSetName, String ifMatch) {
        return mutate(loadBalancerId, ifMatch, "DeleteBackendSet", lb -> {
            backendSet(lb, backendSetName);
            refuseInUse("Backend set " + backendSetName, "listeners", lb.getListeners(),
                    listener -> backendSetName.equals(listener.getDefaultBackendSetName()));
            refuseInUse("Backend set " + backendSetName, "routing policies", lb.getRoutingPolicies(),
                    policy -> LoadBalancerRoutingPolicies.backendSetNames(policy).contains(backendSetName));
            refuseInUse("Backend set " + backendSetName, "path route sets", lb.getPathRouteSets(),
                    routes -> LoadBalancerPathRouteSets.backendSetNames(routes).contains(backendSetName));
            lb.getBackendSets().remove(backendSetName);
        });
    }

    public synchronized Map<String, Object> getHealthChecker(String loadBalancerId, String backendSetName) {
        return new LinkedHashMap<>(backendSet(active(loadBalancerId), backendSetName).getHealthChecker());
    }

    public String updateHealthChecker(String loadBalancerId, String backendSetName, Map<String, Object> details,
                                      String ifMatch) {
        Map<String, Object> healthChecker = healthChecker(details, "");
        return mutate(loadBalancerId, ifMatch, "UpdateHealthChecker",
                lb -> backendSet(lb, backendSetName).setHealthChecker(healthChecker));
    }

    // ── Backends ───────────────────────────────────────────────────────────────

    public synchronized List<StoredBackend> listBackends(String loadBalancerId, String backendSetName) {
        return backendSet(active(loadBalancerId), backendSetName).getBackends().values().stream()
                .map(StoredBackend::new).toList();
    }

    public synchronized StoredBackend getBackend(String loadBalancerId, String backendSetName, String backendName) {
        return new StoredBackend(backend(backendSet(active(loadBalancerId), backendSetName), backendName));
    }

    public String createBackend(String loadBalancerId, String backendSetName, Map<String, Object> details,
                                String ifMatch) {
        StoredBackend backend = backend(details, "");
        return mutate(loadBalancerId, ifMatch, "CreateBackend", lb -> {
            StoredBackendSet set = backendSet(lb, backendSetName);
            if (set.getBackends().containsKey(backend.name())) {
                throw OciException.conflict("Backend " + backend.name() + " already exists in backend set "
                        + backendSetName);
            }
            requireBackupFits(set.getPolicy(), backend);
            set.getBackends().put(backend.name(), backend);
        });
    }

    public String updateBackend(String loadBalancerId, String backendSetName, String backendName,
                                Map<String, Object> details, String ifMatch) {
        return mutate(loadBalancerId, ifMatch, "UpdateBackend", lb -> {
            StoredBackendSet set = backendSet(lb, backendSetName);
            StoredBackend backend = backend(set, backendName);
            applyBackendOptions(backend, details, "");
            requireBackupFits(set.getPolicy(), backend);
        });
    }

    public String deleteBackend(String loadBalancerId, String backendSetName, String backendName, String ifMatch) {
        return mutate(loadBalancerId, ifMatch, "DeleteBackend", lb -> {
            StoredBackendSet set = backendSet(lb, backendSetName);
            backend(set, backendName);
            set.getBackends().remove(backendName);
        });
    }

    // ── Listeners ──────────────────────────────────────────────────────────────

    public String createListener(String loadBalancerId, Map<String, Object> details, String ifMatch) {
        String name = requireString(details, "name");
        return mutate(loadBalancerId, ifMatch, "CreateListener", lb -> {
            if (lb.getListeners().containsKey(name)) {
                throw OciException.conflict("Listener " + name + " already exists in load balancer " + loadBalancerId);
            }
            addListener(lb, listener(lb, name, details));
            LoadBalancerRuleSets.requireFits(lb);
        });
    }

    public String updateListener(String loadBalancerId, String listenerName, Map<String, Object> details,
                                 String ifMatch) {
        return mutate(loadBalancerId, ifMatch, "UpdateListener", lb -> {
            listener(lb, listenerName);
            StoredListener updated = listener(lb, listenerName, details);
            lb.getListeners().remove(listenerName);
            addListener(lb, updated);
            LoadBalancerRuleSets.requireFits(lb);
        });
    }

    public String deleteListener(String loadBalancerId, String listenerName, String ifMatch) {
        return mutate(loadBalancerId, ifMatch, "DeleteListener", lb -> {
            listener(lb, listenerName);
            lb.getListeners().remove(listenerName);
        });
    }

    /** ListListenerRules: the rules of the listener's rule sets, each with the name of its set. */
    public synchronized List<Map<String, Object>> listListenerRules(String loadBalancerId, String listenerName) {
        StoredLoadBalancer lb = active(loadBalancerId);
        List<Map<String, Object>> rules = new ArrayList<>();
        for (String name : listener(lb, listenerName).getRuleSetNames()) {
            for (Map<String, Object> rule : lb.getRuleSets().get(name)) {
                Map<String, Object> summary = new LinkedHashMap<>();
                summary.put("rule", rule);
                summary.put("ruleSetName", name);
                rules.add(summary);
            }
        }
        return rules;
    }

    // ── Rule sets ──────────────────────────────────────────────────────────────

    public synchronized List<Map<String, Object>> listRuleSets(String loadBalancerId) {
        return active(loadBalancerId).getRuleSets().entrySet().stream()
                .map(entry -> StoredLoadBalancer.ruleSetWire(entry.getKey(), entry.getValue())).toList();
    }

    public synchronized Map<String, Object> getRuleSet(String loadBalancerId, String ruleSetName) {
        return StoredLoadBalancer.ruleSetWire(ruleSetName, ruleSet(active(loadBalancerId), ruleSetName));
    }

    public String createRuleSet(String loadBalancerId, Map<String, Object> details, String ifMatch) {
        String name = requireString(details, "name");
        List<Map<String, Object>> items = LoadBalancerRuleSets.items(details, "");
        return mutate(loadBalancerId, ifMatch, "CreateRuleSet", lb -> {
            if (lb.getRuleSets().putIfAbsent(name, items) != null) {
                throw OciException.conflict("Rule set " + name + " already exists in load balancer " + loadBalancerId);
            }
            LoadBalancerRuleSets.requireFits(lb);
        });
    }

    /** Replaces the rules, for every listener that uses the rule set. */
    public String updateRuleSet(String loadBalancerId, String ruleSetName, Map<String, Object> details,
                                String ifMatch) {
        List<Map<String, Object>> items = LoadBalancerRuleSets.items(details, "");
        return mutate(loadBalancerId, ifMatch, "UpdateRuleSet", lb -> {
            ruleSet(lb, ruleSetName);
            lb.getRuleSets().put(ruleSetName, items);
            LoadBalancerRuleSets.requireFits(lb);
        });
    }

    /** The error for a rule set in use is inferred. */
    public String deleteRuleSet(String loadBalancerId, String ruleSetName, String ifMatch) {
        return mutate(loadBalancerId, ifMatch, "DeleteRuleSet", lb -> {
            ruleSet(lb, ruleSetName);
            refuseInUse("Rule set " + ruleSetName, "listeners", lb.getListeners(),
                    listener -> listener.getRuleSetNames().contains(ruleSetName));
            lb.getRuleSets().remove(ruleSetName);
        });
    }

    private static List<Map<String, Object>> ruleSet(StoredLoadBalancer lb, String name) {
        List<Map<String, Object>> items = lb.getRuleSets().get(name);
        if (items == null) {
            throw OciException.notAuthorizedOrNotFound("Rule set " + name + " not found in load balancer "
                    + lb.getId());
        }
        return items;
    }

    public synchronized List<Map<String, Object>> listRoutingPolicies(String loadBalancerId) {
        return new ArrayList<>(active(loadBalancerId).getRoutingPolicies().values());
    }

    public synchronized Map<String, Object> getRoutingPolicy(String loadBalancerId, String routingPolicyName) {
        return new LinkedHashMap<>(routingPolicy(active(loadBalancerId), routingPolicyName));
    }

    public String createRoutingPolicy(String loadBalancerId, Map<String, Object> details, String ifMatch) {
        String name = requireString(details, "name");
        return mutate(loadBalancerId, ifMatch, "CreateRoutingPolicy", lb -> {
            if (lb.getRoutingPolicies().containsKey(name)) {
                throw OciException.conflict("Routing policy " + name + " already exists in load balancer "
                        + loadBalancerId);
            }
            lb.getRoutingPolicies().put(name, LoadBalancerRoutingPolicies.policy(name, details, true,
                    lb.getBackendSets().keySet(), ""));
        });
    }

    public String updateRoutingPolicy(String loadBalancerId, String routingPolicyName, Map<String, Object> details,
                                      String ifMatch) {
        return mutate(loadBalancerId, ifMatch, "UpdateRoutingPolicy", lb -> {
            routingPolicy(lb, routingPolicyName);
            lb.getRoutingPolicies().put(routingPolicyName, LoadBalancerRoutingPolicies.policy(routingPolicyName,
                    details, false, lb.getBackendSets().keySet(), ""));
            requireCookiesFit(lb);
        });
    }

    public String deleteRoutingPolicy(String loadBalancerId, String routingPolicyName, String ifMatch) {
        return mutate(loadBalancerId, ifMatch, "DeleteRoutingPolicy", lb -> {
            routingPolicy(lb, routingPolicyName);
            refuseInUse("Routing policy " + routingPolicyName, "listeners", lb.getListeners(),
                    listener -> routingPolicyName.equals(listener.getRoutingPolicyName()));
            lb.getRoutingPolicies().remove(routingPolicyName);
        });
    }

    private static Map<String, Object> routingPolicy(StoredLoadBalancer lb, String name) {
        Map<String, Object> policy = lb.getRoutingPolicies().get(name);
        if (policy == null) {
            throw OciException.notAuthorizedOrNotFound("Routing policy " + name + " not found in load balancer "
                    + lb.getId());
        }
        return policy;
    }

    public synchronized List<Map<String, Object>> listPathRouteSets(String loadBalancerId) {
        return active(loadBalancerId).getPathRouteSets().entrySet().stream()
                .map(entry -> StoredLoadBalancer.pathRouteSetWire(entry.getKey(), entry.getValue())).toList();
    }

    public synchronized Map<String, Object> getPathRouteSet(String loadBalancerId, String pathRouteSetName) {
        return StoredLoadBalancer.pathRouteSetWire(pathRouteSetName,
                pathRouteSet(active(loadBalancerId), pathRouteSetName));
    }

    public String createPathRouteSet(String loadBalancerId, Map<String, Object> details, String ifMatch) {
        String name = requireString(details, "name");
        return mutate(loadBalancerId, ifMatch, "CreatePathRouteSet", lb -> {
            if (lb.getPathRouteSets().containsKey(name)) {
                throw OciException.conflict("Path route set " + name + " already exists in load balancer "
                        + loadBalancerId);
            }
            lb.getPathRouteSets().put(name, LoadBalancerPathRouteSets.pathRoutes(details,
                    lb.getBackendSets().keySet(), ""));
        });
    }

    public String updatePathRouteSet(String loadBalancerId, String pathRouteSetName, Map<String, Object> details,
                                     String ifMatch) {
        return mutate(loadBalancerId, ifMatch, "UpdatePathRouteSet", lb -> {
            pathRouteSet(lb, pathRouteSetName);
            lb.getPathRouteSets().put(pathRouteSetName, LoadBalancerPathRouteSets.pathRoutes(details,
                    lb.getBackendSets().keySet(), ""));
            requireCookiesFit(lb);
        });
    }

    public String deletePathRouteSet(String loadBalancerId, String pathRouteSetName, String ifMatch) {
        return mutate(loadBalancerId, ifMatch, "DeletePathRouteSet", lb -> {
            pathRouteSet(lb, pathRouteSetName);
            refuseInUse("Path route set " + pathRouteSetName, "listeners", lb.getListeners(),
                    listener -> pathRouteSetName.equals(listener.getPathRouteSetName()));
            lb.getPathRouteSets().remove(pathRouteSetName);
        });
    }

    private static List<Map<String, Object>> pathRouteSet(StoredLoadBalancer lb, String name) {
        List<Map<String, Object>> routes = lb.getPathRouteSets().get(name);
        if (routes == null) {
            throw OciException.notAuthorizedOrNotFound("Path route set " + name + " not found in load balancer "
                    + lb.getId());
        }
        return routes;
    }

    /** Refuses to delete {@code resource} while one of {@code users} names it. */
    private static <T> void refuseInUse(String resource, String usersKind, Map<String, T> users, Predicate<T> uses) {
        List<String> names = users.entrySet().stream()
                .filter(entry -> uses.test(entry.getValue()))
                .map(Map.Entry::getKey)
                .toList();
        if (!names.isEmpty()) {
            throw OciException.conflict(resource + " is used by " + usersKind + " " + names
                    + "; delete or update them first");
        }
    }

    // ── Certificates ───────────────────────────────────────────────────────────

    public synchronized List<StoredCertificate> listCertificates(String loadBalancerId) {
        return active(loadBalancerId).getCertificates().values().stream().map(StoredCertificate::new).toList();
    }

    public String createCertificate(String loadBalancerId, Map<String, Object> details, String ifMatch) {
        StoredCertificate certificate = LoadBalancerSsl.certificate(details);
        return mutate(loadBalancerId, ifMatch, "CreateCertificate", lb -> addCertificate(lb, certificate));
    }

    /**
     * "You cannot delete an SSL certificate that is associated with a listener or backend set" (Deleting a Load
     * Balancer Certificate). The error code is inferred.
     */
    public String deleteCertificate(String loadBalancerId, String certificateName, String ifMatch) {
        return mutate(loadBalancerId, ifMatch, "DeleteCertificate", lb -> {
            if (lb.getCertificates().remove(certificateName) == null) {
                throw OciException.notAuthorizedOrNotFound("Certificate " + certificateName
                        + " not found in load balancer " + loadBalancerId);
            }
            refuseInUse("Certificate " + certificateName, "listeners", lb.getListeners(),
                    listener -> listener.getSslConfiguration() != null && certificateName.equals(
                            listener.getSslConfiguration().get(LoadBalancerSsl.CERTIFICATE_NAME)));
        });
    }

    // ── Health ─────────────────────────────────────────────────────────────────

    public synchronized Map<String, Object> loadBalancerHealth(String loadBalancerId) {
        StoredLoadBalancer lb = active(loadBalancerId);
        Map<String, String> statuses = new LinkedHashMap<>();
        for (StoredBackendSet set : lb.getBackendSets().values()) {
            statuses.put(set.getName(), backendSetStatus(lb, set));
        }
        Map<String, Object> health = new LinkedHashMap<>();
        health.put("status", LoadBalancerHealthRules.loadBalancerStatus(statuses.values(),
                "ACTIVE".equals(lb.getLifecycleState())));
        health.put("warningStateBackendSetNames", namesIn(statuses, LoadBalancerHealthRules.WARNING));
        health.put("criticalStateBackendSetNames", namesIn(statuses, LoadBalancerHealthRules.CRITICAL));
        health.put("unknownStateBackendSetNames", namesIn(statuses, UNKNOWN));
        health.put("totalBackendSetCount", lb.getBackendSets().size());
        return health;
    }

    public synchronized Map<String, Object> backendSetHealth(String loadBalancerId, String backendSetName) {
        StoredLoadBalancer lb = active(loadBalancerId);
        StoredBackendSet set = backendSet(lb, backendSetName);
        Map<String, String> statuses = backendStatuses(lb, set);
        Map<String, Object> health = new LinkedHashMap<>();
        health.put("status", LoadBalancerHealthRules.backendSetStatus(statuses.values(), hasListener(lb, set)));
        health.put("warningStateBackendNames", namesIn(statuses, LoadBalancerHealthRules.WARNING));
        health.put("criticalStateBackendNames", namesIn(statuses, LoadBalancerHealthRules.CRITICAL));
        health.put("unknownStateBackendNames", namesIn(statuses, UNKNOWN));
        health.put("totalBackendCount", set.getBackends().size());
        return health;
    }

    public synchronized Map<String, Object> backendHealth(String loadBalancerId, String backendSetName,
                                                          String backendName) {
        StoredLoadBalancer lb = active(loadBalancerId);
        backend(backendSet(lb, backendSetName), backendName);
        Optional<LoadBalancerHealthChecker.BackendHealth> checked = checkedHealth(lb, backendSetName, backendName);
        Map<String, Object> health = new LinkedHashMap<>();
        health.put("status", checked.map(LoadBalancerHealthChecker.BackendHealth::status).orElse(UNKNOWN));
        List<Map<String, Object>> results = new ArrayList<>();
        checked.filter(check -> check.timestamp() != null).ifPresent(check -> {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("subnetId", lb.getSubnetIds().isEmpty() ? null : lb.getSubnetIds().getFirst());
            result.put("sourceIpAddress", LOCAL_ADDRESS);
            result.put("timestamp", check.timestamp().toString());
            result.put("healthCheckStatus", check.lastResult());
            results.add(result);
        });
        health.put("healthCheckResults", results);
        return health;
    }

    /** A backend's checked health; empty in mock mode and before its set is monitored. */
    private Optional<LoadBalancerHealthChecker.BackendHealth> checkedHealth(StoredLoadBalancer lb,
                                                                           String backendSetName,
                                                                           String backendName) {
        return live() ? healthChecker.health(lb.getId(), backendSetName, backendName) : Optional.empty();
    }

    private Map<String, String> backendStatuses(StoredLoadBalancer lb, StoredBackendSet set) {
        Map<String, String> statuses = new LinkedHashMap<>();
        for (String name : set.getBackends().keySet()) {
            statuses.put(name, checkedHealth(lb, set.getName(), name)
                    .map(LoadBalancerHealthChecker.BackendHealth::status).orElse(UNKNOWN));
        }
        return statuses;
    }

    private String backendSetStatus(StoredLoadBalancer lb, StoredBackendSet set) {
        return LoadBalancerHealthRules.backendSetStatus(backendStatuses(lb, set).values(), hasListener(lb, set));
    }

    /** A backend set no listener uses reads UNKNOWN (oci-go-sdk backend_set_health.go). */
    private static boolean hasListener(StoredLoadBalancer lb, StoredBackendSet set) {
        return lb.getListeners().values().stream()
                .anyMatch(listener -> backendSetsOf(lb, listener).contains(set.getName()));
    }

    /** Every backend set {@code listener} can forward to: default, routing policy and path route set. */
    static Set<String> backendSetsOf(StoredLoadBalancer lb, StoredListener listener) {
        Set<String> names = new LinkedHashSet<>();
        if (listener.getDefaultBackendSetName() != null) {
            names.add(listener.getDefaultBackendSetName());
        }
        if (listener.getRoutingPolicyName() != null) {
            names.addAll(LoadBalancerRoutingPolicies.backendSetNames(
                    lb.getRoutingPolicies().get(listener.getRoutingPolicyName())));
        }
        if (listener.getPathRouteSetName() != null) {
            names.addAll(LoadBalancerPathRouteSets.backendSetNames(
                    lb.getPathRouteSets().get(listener.getPathRouteSetName())));
        }
        return names;
    }

    private static List<String> namesIn(Map<String, String> statuses, String status) {
        return statuses.entrySet().stream()
                .filter(entry -> status.equals(entry.getValue()))
                .map(Map.Entry::getKey)
                .toList();
    }

    public synchronized List<Map<String, Object>> listLoadBalancerHealths(String compartmentId) {
        return loadBalancers.scan(k -> true).stream()
                .filter(lb -> compartmentId.equals(lb.getCompartmentId()))
                .filter(lb -> "ACTIVE".equals(lb.getLifecycleState()))
                .sorted(Comparator.comparing(StoredLoadBalancer::getTimeCreated))
                .map(lb -> {
                    Map<String, Object> summary = new LinkedHashMap<>();
                    summary.put("loadBalancerId", lb.getId());
                    summary.put("status", LoadBalancerHealthRules.loadBalancerStatus(
                            lb.getBackendSets().values().stream().map(set -> backendSetStatus(lb, set)).toList(),
                            true));
                    return summary;
                })
                .toList();
    }

    // ── Work requests ──────────────────────────────────────────────────────────

    public Map<String, Object> getWorkRequest(String workRequestId) {
        return workRequestWire(workRequests.get(WR_SERVICE, workRequestId));
    }

    public List<Map<String, Object>> listWorkRequests(String loadBalancerId) {
        find(loadBalancerId);
        return workRequests.list(WR_SERVICE, null).stream()
                .filter(wr -> loadBalancerId.equals(loadBalancerIdOf(wr)))
                .sorted(Comparator.comparing(StoredWorkRequest::getTimeAccepted).reversed())
                .map(LoadBalancerService::workRequestWire)
                .toList();
    }

    /** The LB WorkRequest shape of oci-go-sdk/loadbalancer, built from the shared work-request record. */
    static Map<String, Object> workRequestWire(StoredWorkRequest wr) {
        Map<String, Object> wire = new LinkedHashMap<>();
        wire.put("id", wr.getId());
        wire.put("loadBalancerId", loadBalancerIdOf(wr));
        wire.put("type", wr.getOperationType());
        wire.put("compartmentId", wr.getCompartmentId());
        wire.put("lifecycleState", wr.getStatus());
        wire.put("message", wr.getOperationType() + " " + wr.getStatus().toLowerCase());
        wire.put("timeAccepted", wr.getTimeAccepted());
        if (wr.getTimeFinished() != null) {
            wire.put("timeFinished", wr.getTimeFinished());
        }
        List<Map<String, Object>> errors = new ArrayList<>();
        if (wr.getErrors() != null) {
            for (StoredWorkRequest.ErrorEntry error : wr.getErrors()) {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("errorCode", error.getCode());
                entry.put("message", error.getMessage());
                errors.add(entry);
            }
        }
        wire.put("errorDetails", errors);
        return wire;
    }

    private static String loadBalancerIdOf(StoredWorkRequest wr) {
        return wr.getResources() == null || wr.getResources().isEmpty() ? null
                : wr.getResources().getFirst().getIdentifier();
    }

    // ── Internals ──────────────────────────────────────────────────────────────

    private String mutate(String loadBalancerId, String ifMatch, String type, Consumer<StoredLoadBalancer> change) {
        return mutate(loadBalancerId, ifMatch, type, "UPDATED", change);
    }

    /** Applies {@code change} to a copy and stores it only once every check inside it has passed. */
    private synchronized String mutate(String loadBalancerId, String ifMatch, String type, String action,
                                       Consumer<StoredLoadBalancer> change) {
        StoredLoadBalancer current = active(loadBalancerId);
        Etags.checkIfMatch(ifMatch, current.getEtag());
        StoredLoadBalancer updated = new StoredLoadBalancer(current);
        change.accept(updated);
        if (live()) {
            applyDataPlane(updated);
        }
        updated.setEtag(Etags.newEtag());
        loadBalancers.put(updated.getId(), updated);
        return record(type, action, updated);
    }

    private String record(String type, String action, StoredLoadBalancer lb) {
        return workRequests.succeeded(WR_SERVICE, type, lb.getCompartmentId(),
                List.of(WorkRequestService.resource(ENTITY_TYPE, action, lb.getId(),
                        API_PREFIX + "/loadBalancers/" + lb.getId())));
    }

    private StoredLoadBalancer find(String loadBalancerId) {
        return loadBalancers.get(loadBalancerId).orElseThrow(() -> OciException.notAuthorizedOrNotFound(
                "Authorization failed or requested resource not found: load balancer " + loadBalancerId));
    }

    /** A load balancer that has not been deleted: sub-resources of a deleted one read as not found. */
    private StoredLoadBalancer active(String loadBalancerId) {
        StoredLoadBalancer lb = find(loadBalancerId);
        if ("DELETED".equals(lb.getLifecycleState())) {
            throw OciException.notAuthorizedOrNotFound(
                    "Authorization failed or requested resource not found: load balancer " + loadBalancerId);
        }
        return lb;
    }

    private static StoredBackendSet backendSet(StoredLoadBalancer lb, String name) {
        StoredBackendSet set = lb.getBackendSets().get(name);
        if (set == null) {
            throw OciException.notAuthorizedOrNotFound("Backend set " + name + " not found in load balancer "
                    + lb.getId());
        }
        return set;
    }

    private static StoredBackend backend(StoredBackendSet set, String name) {
        StoredBackend backend = set.getBackends().get(name);
        if (backend == null) {
            throw OciException.notAuthorizedOrNotFound("Backend " + name + " not found in backend set "
                    + set.getName());
        }
        return backend;
    }

    private static StoredListener listener(StoredLoadBalancer lb, String name) {
        StoredListener listener = lb.getListeners().get(name);
        if (listener == null) {
            throw OciException.notAuthorizedOrNotFound("Listener " + name + " not found in load balancer "
                    + lb.getId());
        }
        return listener;
    }

    /** Two listeners of one load balancer cannot share a port (inferred). */
    private static void addListener(StoredLoadBalancer lb, StoredListener listener) {
        for (StoredListener other : lb.getListeners().values()) {
            if (other.getPort() == listener.getPort()) {
                throw OciException.conflict("Listener " + other.getName() + " already uses port "
                        + listener.getPort());
            }
        }
        lb.getListeners().put(listener.getName(), listener);
        LoadBalancerSsl.requireSuitesFitTls13(lb.getListeners().values().stream()
                .map(StoredListener::getSslConfiguration).filter(Objects::nonNull).toList());
    }

    private static void addCertificate(StoredLoadBalancer lb, StoredCertificate certificate) {
        if (lb.getCertificates().putIfAbsent(certificate.getCertificateName(), certificate) != null) {
            throw OciException.conflict("Certificate " + certificate.getCertificateName()
                    + " already exists in this load balancer");
        }
    }

    private static Map<String, Object> shapeDetails(String shapeName, Map<String, Object> details) {
        if (!LoadBalancerCatalog.isFlexible(shapeName)) {
            return null;
        }
        if (details == null) {
            throw OciException.invalidParameter("shapeDetails is required for the flexible shape");
        }
        Integer minimum = integer(details, "minimumBandwidthInMbps");
        Integer maximum = integer(details, "maximumBandwidthInMbps");
        if (minimum == null || maximum == null) {
            throw OciException.invalidParameter(
                    "shapeDetails needs minimumBandwidthInMbps and maximumBandwidthInMbps");
        }
        if (minimum < LoadBalancerCatalog.MIN_BANDWIDTH_MBPS || maximum < minimum
                || maximum > LoadBalancerCatalog.MAX_BANDWIDTH_MBPS) {
            throw OciException.invalidParameter("shapeDetails: minimumBandwidthInMbps must be between "
                    + LoadBalancerCatalog.MIN_BANDWIDTH_MBPS + " and maximumBandwidthInMbps, and "
                    + "maximumBandwidthInMbps between minimumBandwidthInMbps and "
                    + LoadBalancerCatalog.MAX_BANDWIDTH_MBPS);
        }
        Map<String, Object> shape = new LinkedHashMap<>();
        shape.put("minimumBandwidthInMbps", minimum);
        shape.put("maximumBandwidthInMbps", maximum);
        return shape;
    }

    private static void requireNoReservedIps(Map<String, Object> details) {
        Object reservedIps = details.get("reservedIps");
        if (reservedIps instanceof Collection<?> items && !items.isEmpty()) {
            throw OciException.notImplemented("Reserved IPs are not emulated by floci-oci");
        }
    }

    /** CreateLoadBalancerDetails.requestIdHeader: unset or "" is X-Request-Id; any other name starts with X-. */
    private static String requestIdHeader(String header) {
        if (header == null) {
            return DEFAULT_REQUEST_ID_HEADER;
        }
        if (!header.startsWith("X-")) {
            throw OciException.invalidParameter("requestIdHeader must start with X-");
        }
        return header;
    }

    /** A backend set from CreateBackendSetDetails, BackendSetDetails or UpdateBackendSetDetails. */
    private static StoredBackendSet backendSet(String name, Map<String, Object> details) {
        String policy = requireString(details, "policy");
        LoadBalancerCatalog.requirePolicy(policy);
        Map<String, Object> healthCheckerDetails = map(details, "healthChecker");
        if (healthCheckerDetails == null) {
            throw OciException.missingParameter("Missing required parameter: healthChecker");
        }
        if (details.get("sslConfiguration") != null) {
            throw OciException.notImplemented("TLS to backends (sslConfiguration) is not emulated by floci-oci");
        }
        Map<String, Object> session = map(details, "sessionPersistenceConfiguration");
        Map<String, Object> lbCookie = map(details, "lbCookieSessionPersistenceConfiguration");
        if (session != null && lbCookie != null) {
            throw OciException.invalidParameter("sessionPersistenceConfiguration and "
                    + "lbCookieSessionPersistenceConfiguration cannot both be set");
        }
        if (session != null) {
            requireCookieName(requireString(session, "cookieName"));
            bool(session, "disableFallback");
        }
        if (lbCookie != null) {
            requireLbCookie(lbCookie);
        }
        StoredBackendSet set = new StoredBackendSet();
        set.setName(name);
        set.setPolicy(policy);
        set.setHealthChecker(healthChecker(healthCheckerDetails, "healthChecker."));
        set.setBackendMaxConnections(integer(details, "backendMaxConnections"));
        set.setSessionPersistenceConfiguration(session == null ? null : new LinkedHashMap<>(session));
        set.setLbCookieSessionPersistenceConfiguration(lbCookie == null ? null : new LinkedHashMap<>(lbCookie));
        Object backends = details.get("backends");
        if (backends != null) {
            if (!(backends instanceof Collection<?> items)) {
                throw OciException.invalidParameter("backends must be a list");
            }
            for (Object item : items) {
                StoredBackend backend = backend(asMap(item, "backends"), "backends.");
                if (set.getBackends().containsKey(backend.name())) {
                    throw OciException.conflict("Backend " + backend.name() + " is listed twice in backend set "
                            + name);
                }
                requireBackupFits(policy, backend);
                set.getBackends().put(backend.name(), backend);
            }
        }
        return set;
    }

    /**
     * "You cannot add a backend server marked as `backup` to a backend set that uses the IP Hash policy"
     * (oci-go-sdk loadbalancer/create_backend_details.go, Backup). The error code is inferred.
     */
    private static void requireBackupFits(String policy, StoredBackend backend) {
        if ("IP_HASH".equals(policy) && backend.isBackup()) {
            throw OciException.invalidParameter("Backend " + backend.name() + " cannot be a backup: its backend set "
                    + "uses the IP_HASH policy");
        }
    }

    /** The rules of LbCookieSessionPersistenceConfigurationDetails, and values a Set-Cookie header can carry. */
    private static void requireLbCookie(Map<String, Object> details) {
        String cookieName = string(details, "cookieName");
        if (cookieName != null) {
            requireCookieName(cookieName);
        }
        for (String field : List.of("domain", "path")) {
            String value = string(details, field);
            if (value != null && !COOKIE_ATTRIBUTE.matcher(value).matches()) {
                throw OciException.invalidParameter("Invalid " + field + ": not a valid cookie attribute value");
            }
        }
        Integer maxAge = integer(details, "maxAgeInSeconds");
        if (maxAge != null && maxAge < 1) {
            throw OciException.invalidParameter("maxAgeInSeconds must be at least 1");
        }
        for (String field : List.of("disableFallback", "isSecure", "isHttpOnly")) {
            bool(details, field);
        }
    }

    private static void requireCookieName(String cookieName) {
        if (!COOKIE_NAME.matcher(cookieName).matches()) {
            throw OciException.invalidParameter("Invalid cookieName: not a valid cookie name");
        }
    }

    private static void requireCookiesFit(StoredLoadBalancer lb) {
        lb.getListeners().values().forEach(listener -> requireCookiesFit(lb, listener));
    }

    private static void requireCookiesFit(StoredLoadBalancer lb, StoredListener listener) {
        for (String setName : backendSetsOf(lb, listener)) {
            requireCookieFits(listener, lb.getBackendSets().get(setName));
        }
    }

    /**
     * "If you set this field to true, you cannot associate the corresponding backend set with an
     * HTTP listener" (oci-go-sdk lb_cookie_session_persistence_configuration_details.go, IsSecure). An HTTP
     * listener with an SSL configuration is what Oracle's documentation calls an HTTPS one.
     */
    private static void requireCookieFits(StoredListener listener, StoredBackendSet set) {
        Map<String, Object> lbCookie = set.getLbCookieSessionPersistenceConfiguration();
        if ("HTTP".equals(listener.getProtocol()) && listener.getSslConfiguration() == null
                && lbCookie != null && Boolean.TRUE.equals(lbCookie.get("isSecure"))) {
            throw OciException.invalidParameter("Listener " + listener.getName() + ": an HTTP listener without an "
                    + "sslConfiguration cannot use backend set " + set.getName()
                    + ", whose lbCookieSessionPersistenceConfiguration has isSecure true");
        }
    }

    /** A HealthChecker from HealthCheckerDetails: only {@code protocol} is required, the rest default. */
    static Map<String, Object> healthChecker(Map<String, Object> details, String prefix) {
        String protocol = string(details, "protocol");
        if (protocol == null) {
            throw OciException.missingParameter("Missing required parameter: " + prefix + "protocol");
        }
        LoadBalancerCatalog.requireHealthCheckProtocol(protocol);
        Map<String, Object> checker = new LinkedHashMap<>();
        checker.put("protocol", protocol);
        String urlPath = string(details, "urlPath");
        if (urlPath != null || "HTTP".equals(protocol)) {
            checker.put("urlPath", urlPath != null ? urlPath : DEFAULT_URL_PATH);
        }
        checker.put("port", orDefault(integer(details, "port"), DEFAULT_HEALTH_PORT));
        checker.put("returnCode", orDefault(integer(details, "returnCode"), DEFAULT_RETURN_CODE));
        checker.put("retries", orDefault(integer(details, "retries"), DEFAULT_RETRIES));
        checker.put("timeoutInMillis", orDefault(integer(details, "timeoutInMillis"), DEFAULT_TIMEOUT_MILLIS));
        checker.put("intervalInMillis", orDefault(integer(details, "intervalInMillis"), DEFAULT_INTERVAL_MILLIS));
        String regex = string(details, "responseBodyRegex");
        checker.put("responseBodyRegex", regex != null ? regex : DEFAULT_RESPONSE_BODY_REGEX);
        Boolean forcePlainText = bool(details, "isForcePlainText");
        checker.put("isForcePlainText", Boolean.TRUE.equals(forcePlainText));
        return checker;
    }

    /** A Backend from BackendDetails or CreateBackendDetails, named {@code ipAddress:port}. */
    private static StoredBackend backend(Map<String, Object> details, String prefix) {
        String ipAddress = string(details, "ipAddress");
        if (ipAddress == null) {
            throw OciException.missingParameter("Missing required parameter: " + prefix + "ipAddress");
        }
        Integer port = integer(details, "port");
        if (port == null) {
            throw OciException.missingParameter("Missing required parameter: " + prefix + "port");
        }
        requirePort(port, prefix + "port");
        StoredBackend backend = new StoredBackend();
        backend.setIpAddress(ipAddress);
        backend.setPort(port);
        applyBackendOptions(backend, details, prefix);
        return backend;
    }

    private static void applyBackendOptions(StoredBackend backend, Map<String, Object> details, String prefix) {
        Integer weight = integer(details, "weight");
        if (weight != null) {
            if (weight < 1) {
                throw OciException.invalidParameter(prefix + "weight must be a positive integer");
            }
            backend.setWeight(weight);
        }
        Boolean backup = bool(details, "backup");
        if (backup != null) {
            backend.setBackup(backup);
        }
        Boolean drain = bool(details, "drain");
        if (drain != null) {
            backend.setDrain(drain);
        }
        Boolean offline = bool(details, "offline");
        if (offline != null) {
            backend.setOffline(offline);
        }
        if (details.containsKey("maxConnections")) {
            backend.setMaxConnections(integer(details, "maxConnections"));
        }
    }

    /** A Listener from CreateListenerDetails, ListenerDetails or UpdateListenerDetails. */
    private static StoredListener listener(StoredLoadBalancer lb, String name, Map<String, Object> details) {
        String defaultBackendSetName = requireString(details, "defaultBackendSetName");
        if (!lb.getBackendSets().containsKey(defaultBackendSetName)) {
            throw OciException.invalidParameter("Listener " + name + ": backend set " + defaultBackendSetName
                    + " does not exist in this load balancer");
        }
        Integer port = integer(details, "port");
        if (port == null) {
            throw OciException.missingParameter("Missing required parameter: port");
        }
        requirePort(port, "port");
        String protocol = requireString(details, "protocol");
        LoadBalancerCatalog.requireProtocol(protocol);
        Map<String, Object> ssl = map(details, "sslConfiguration");
        if (details.get("hostnameNames") instanceof Collection<?> items && !items.isEmpty()) {
            throw OciException.notImplemented("Listener hostnameNames are not emulated by floci-oci");
        }
        String routingPolicyName = string(details, "routingPolicyName");
        if (routingPolicyName != null) {
            if (!lb.getRoutingPolicies().containsKey(routingPolicyName)) {
                throw OciException.invalidParameter("Listener " + name + ": routing policy " + routingPolicyName
                        + " does not exist in this load balancer");
            }
            if ("TCP".equals(protocol)) {
                throw OciException.invalidParameter("Listener " + name + ": routing policies apply only to HTTP "
                        + "listeners");
            }
        }
        String pathRouteSetName = string(details, "pathRouteSetName");
        if (pathRouteSetName != null) {
            if (!lb.getPathRouteSets().containsKey(pathRouteSetName)) {
                throw OciException.invalidParameter("Listener " + name + ": path route set " + pathRouteSetName
                        + " does not exist in this load balancer");
            }
            if ("TCP".equals(protocol)) {
                throw OciException.invalidParameter("Listener " + name + ": path route sets apply only to HTTP "
                        + "listeners");
            }
        }
        Map<String, Object> connection = map(details, "connectionConfiguration");
        if (connection != null && connection.get("idleTimeout") == null) {
            throw OciException.missingParameter("Missing required parameter: connectionConfiguration.idleTimeout");
        }
        StoredListener listener = new StoredListener();
        listener.setName(name);
        listener.setDefaultBackendSetName(defaultBackendSetName);
        listener.setPort(port);
        listener.setProtocol(protocol);
        listener.setConnectionConfiguration(connection == null ? null : new LinkedHashMap<>(connection));
        listener.setSslConfiguration(ssl == null ? null
                : LoadBalancerSsl.listenerConfiguration(name, ssl, lb.getCertificates()));
        listener.setRuleSetNames(ruleSetNames(lb, listener, details.get("ruleSetNames")));
        listener.setRoutingPolicyName(routingPolicyName);
        listener.setPathRouteSetName(pathRouteSetName);
        requireCookiesFit(lb, listener);
        return listener;
    }

    /** "Rule sets apply only to HTTP listeners." The error codes are inferred. */
    private static List<String> ruleSetNames(StoredLoadBalancer lb, StoredListener listener, Object names) {
        List<String> ruleSetNames = new ArrayList<>();
        if (names == null) {
            return ruleSetNames;
        }
        if (!(names instanceof Collection<?> items)) {
            throw OciException.invalidParameter("Invalid ruleSetNames: expected a list");
        }
        for (Object item : items) {
            String name = String.valueOf(item);
            if (!lb.getRuleSets().containsKey(name)) {
                throw OciException.invalidParameter("Listener " + listener.getName() + ": rule set " + name
                        + " does not exist in this load balancer");
            }
            if (ruleSetNames.contains(name)) {
                throw OciException.invalidParameter("Listener " + listener.getName() + ": rule set " + name
                        + " is listed twice");
            }
            ruleSetNames.add(name);
        }
        if (!ruleSetNames.isEmpty() && "TCP".equals(listener.getProtocol())) {
            throw OciException.invalidParameter("Listener " + listener.getName() + ": rule sets apply only to HTTP "
                    + "listeners");
        }
        return ruleSetNames;
    }

    static void requirePort(int port, String field) {
        if (port < 1 || port > 65535) {
            throw OciException.invalidParameter(field + " must be between 1 and 65535");
        }
    }

    private static int orDefault(Integer value, int fallback) {
        return value != null ? value : fallback;
    }

    // ── Request parsing ────────────────────────────────────────────────────────

    static String string(Map<String, Object> body, String key) {
        Object value = body.get(key);
        return value == null || value.toString().isBlank() ? null : value.toString();
    }

    static String requireString(Map<String, Object> body, String key) {
        String value = string(body, key);
        if (value == null) {
            throw OciException.missingParameter("Missing required parameter: " + key);
        }
        return value;
    }

    static Map<String, Object> map(Map<String, Object> body, String key) {
        Object value = body.get(key);
        return value == null ? null : asMap(value, key);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> asMap(Object value, String key) {
        if (value instanceof Map<?, ?> map) {
            return (Map<String, Object>) map;
        }
        throw OciException.invalidParameter("Invalid " + key + ": expected an object");
    }

    static Integer integer(Map<String, Object> body, String key) {
        Object value = body.get(key);
        if (value == null) {
            return null;
        }
        if (value instanceof Number number) {
            try {
                return new BigDecimal(number.toString()).intValueExact();
            } catch (ArithmeticException | NumberFormatException e) {
                throw OciException.invalidParameter("Invalid " + key + ": expected a whole number from "
                        + Integer.MIN_VALUE + " to " + Integer.MAX_VALUE);
            }
        }
        throw OciException.invalidParameter("Invalid " + key + ": expected a whole number");
    }

    static Boolean bool(Map<String, Object> body, String key) {
        Object value = body.get(key);
        if (value == null) {
            return null;
        }
        if (value instanceof Boolean b) {
            return b;
        }
        throw OciException.invalidParameter("Invalid " + key + ": expected true or false");
    }

    private static Map<String, String> freeformTags(Map<String, Object> details) {
        Map<String, Object> tags = map(details, "freeformTags");
        Map<String, String> result = new LinkedHashMap<>();
        if (tags != null) {
            tags.forEach((key, value) -> result.put(key, value == null ? null : value.toString()));
        }
        return result;
    }

    private static Map<String, Map<String, Object>> nestedTags(Map<String, Object> details, String field) {
        Map<String, Object> tags = map(details, field);
        Map<String, Map<String, Object>> result = new LinkedHashMap<>();
        if (tags != null) {
            tags.forEach((namespace, values) -> result.put(namespace,
                    new LinkedHashMap<>(asMap(values, field + "." + namespace))));
        }
        return result;
    }
}
