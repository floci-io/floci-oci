package io.floci.oci.services.redis;

import com.fasterxml.jackson.core.type.TypeReference;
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
import io.floci.oci.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.oci.core.storage.StorageBackend;
import io.floci.oci.core.storage.StorageFactory;
import io.floci.oci.core.storage.TenancyAwareStorageBackend;
import io.floci.oci.core.workrequest.StoredWorkRequest;
import io.floci.oci.core.workrequest.WorkRequestService;
import io.floci.oci.services.redis.model.StoredRedisCluster;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

/**
 * OCI Cache clusters, API version {@code 20220315}, each served by a real Valkey or Redis
 * container unless the service runs in mock mode. Shapes follow oci-go-sdk/redis; the work
 * requests Terraform waits on and the action types it matches follow
 * terraform-provider-oci/internal/service/redis/redis_redis_cluster_resource.go.
 *
 * <p>A non-sharded cluster runs as one container that every node of the cluster points at; a
 * sharded one as one container per shard, joined into a Valkey cluster. Replicas are not
 * emulated, and every server accepts TLS only. Create, a restart (a new software version or shard
 * count) and delete run on one worker thread; a poller moves a starting cluster to ACTIVE once it
 * serves clients, or to FAILED when a container exits or the ready timeout passes. Every outcome
 * finishes the work request clients wait on.
 */
@ApplicationScoped
public class RedisService implements Resettable, CompartmentUsage, NetworkUsage {

    private static final Logger LOG = Logger.getLogger(RedisService.class);

    static final String WR_SERVICE = "redis";
    static final String API_PREFIX = "/20220315";
    /** Terraform takes the cluster id from the first resource whose entityType contains "cluster". */
    static final String ENTITY_TYPE = "redisCluster";
    private static final String BASE_PATH = API_PREFIX + "/redisClusters/";
    private static final long READINESS_POLL_SECONDS = 1;
    static final String INTERRUPTED = "The operation was interrupted by a restart of floci-oci";
    static final String SUPERSEDED = "The operation was superseded by another operation on the cluster";

    static final Set<String> LIFECYCLE_STATES = Set.of("CREATING", "UPDATING", "ACTIVE", "DELETING", "DELETED",
            "FAILED");
    static final Set<String> SOFTWARE_VERSIONS = Set.of("V7_0_5", "REDIS_7_0", "VALKEY_7_2", "VALKEY_8_1");
    static final Set<String> CLUSTER_MODES = Set.of("SHARDED", "NONSHARDED");
    static final Set<String> SORT_ORDERS = Set.of("ASC", "DESC");
    static final Set<String> SORT_FIELDS = Set.of("displayName", "timeCreated");
    private static final Set<String> TRANSIENT_STATES = Set.of("CREATING", "UPDATING", "DELETING");
    /**
     * Inferred: the console asks for at least three shards
     * (docs.oracle.com/en-us/iaas/Content/ocicache/createcluster.htm).
     */
    static final int DEFAULT_SHARD_COUNT = 3;
    private static final String LOOPBACK = "127.0.0.1";

    /** A cluster whose container is starting: who owns it and when it began. */
    record Pending(String tenancyId, String region, Instant since) {
    }

    /** What CreateRedisCluster returns: the body and the work request to poll. */
    public record Created(StoredRedisCluster cluster, String workRequestId) {
    }

    private final StorageBackend<String, StoredRedisCluster> clusters;
    private final EmulatorConfig config;
    private final ServiceRegistry serviceRegistry;
    private final WorkRequestService workRequests;
    private final RedisContainerManager containers;
    private final OciContext ociContext;
    private final NetworkReferences networkReferences;
    private final Clock clock;
    private final Executor lifecycle;
    private final ExecutorService ownedLifecycle;
    private final ScheduledExecutorService readinessPoller;
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();

    @Inject
    public RedisService(StorageFactory storageFactory, EmulatorConfig config, ServiceRegistry serviceRegistry,
                        WorkRequestService workRequests, RedisContainerManager containers, OciContext ociContext,
                        Instance<NetworkReferences> networkReferences) {
        this(storageFactory.create("redis", "redis-clusters.json",
                        new TypeReference<Map<String, StoredRedisCluster>>() {}),
                config, serviceRegistry, workRequests, containers, ociContext,
                NetworkReferences.of(networkReferences), Clock.systemUTC(), null);
    }

    /**
     * Storage-injecting constructor for tests.
     *
     * @param containers null for a service that never touches Docker, whatever the mock flag says
     * @param lifecycle  runs the Docker work; null for the service's own single worker thread
     */
    RedisService(StorageBackend<String, StoredRedisCluster> clusters, EmulatorConfig config,
                 ServiceRegistry serviceRegistry, WorkRequestService workRequests, RedisContainerManager containers,
                 OciContext ociContext, NetworkReferences networkReferences, Clock clock, Executor lifecycle) {
        this.clusters = clusters;
        this.config = config;
        this.serviceRegistry = serviceRegistry;
        this.workRequests = workRequests;
        this.containers = containers;
        this.ociContext = ociContext;
        this.networkReferences = networkReferences;
        this.clock = clock;
        // No thread starts until the first task is submitted, which only real mode does.
        this.ownedLifecycle = lifecycle != null ? null : Executors.newSingleThreadExecutor(daemon("redis-lifecycle"));
        this.lifecycle = lifecycle != null ? lifecycle : ownedLifecycle;
        this.readinessPoller = Executors.newSingleThreadScheduledExecutor(daemon("redis-readiness"));
    }

    void onStart(@Observes StartupEvent ev) {
        serviceRegistry.register(ServiceDescriptor.builder("redis")
                .enabled(config.services().redis().enabled())
                .storageKey("redis")
                .resourceClasses(RedisClusterController.class)
                .build());
        if (realMode() && config.services().redis().enabled()) {
            readinessPoller.scheduleWithFixedDelay(this::pollReadinessSafely,
                    READINESS_POLL_SECONDS, READINESS_POLL_SECONDS, TimeUnit.SECONDS);
            restartPersistedClusters();
        }
    }

    @PreDestroy
    void shutdown() {
        readinessPoller.shutdownNow();
        if (ownedLifecycle != null) {
            ownedLifecycle.shutdownNow();
        }
        if (realMode()) {
            for (StoredRedisCluster cluster : allClusters()) {
                stopQuietly(cluster);
            }
        }
    }

    /**
     * Removes every container, then forgets every cluster. Holds the lock lifecycle steps record
     * their outcome under, so a step still running finds its cluster gone and removes what it
     * started.
     */
    @Override
    public synchronized void clear() {
        pending.clear();
        if (realMode()) {
            for (StoredRedisCluster cluster : allClusters()) {
                stopQuietly(cluster);
            }
        }
        clusters.clear();
    }

    @Override
    public List<String> resourcesIn(String tenancyId, String compartmentId) {
        return CompartmentUsage.live(clusters, tenancyId, compartmentId, StoredRedisCluster::getCompartmentId,
                StoredRedisCluster::getLifecycleState, cluster -> "OCI Cache cluster " + cluster.getId()).toList();
    }

    @Override
    public List<String> resourcesUsing(String networkId) {
        return NetworkUsage.using(clusters.scan(k -> true), networkId, StoredRedisCluster::getLifecycleState,
                cluster -> NetworkUsage.ids(cluster.getSubnetId(), cluster.getNsgIds()),
                cluster -> "OCI Cache cluster " + cluster.getId()).toList();
    }

    private static Set<String> networkIds(Map<String, Object> details) {
        return details == null ? Set.of() : NetworkUsage.ids(details.get("subnetId"), details.get("nsgIds"));
    }

    // ── Clusters ───────────────────────────────────────────────────────────────

    /** The subnet and NSGs are claimed from their check until the cluster is stored. */
    public Created createCluster(Map<String, Object> details) {
        try (NetworkClaims.Claim claim = NetworkClaims.claim(networkIds(details))) {
            return create(details);
        }
    }

    private synchronized Created create(Map<String, Object> details) {
        String displayName = RedisRequests.requireString(details, "displayName");
        String compartmentId = RedisRequests.requireString(details, "compartmentId");
        Integer nodeCount = RedisRequests.positiveInteger(details, "nodeCount");
        if (nodeCount == null) {
            throw OciException.missingParameter("Missing required parameter: nodeCount");
        }
        String softwareVersion = RedisRequests.requireString(details, "softwareVersion");
        RedisRequests.requireEnum(softwareVersion, SOFTWARE_VERSIONS, "softwareVersion");
        Double memory = RedisRequests.positiveNumber(details, "nodeMemoryInGBs");
        if (memory == null) {
            throw OciException.missingParameter("Missing required parameter: nodeMemoryInGBs");
        }
        String subnetId = RedisRequests.requireString(details, "subnetId");
        String clusterMode = RedisRequests.string(details, "clusterMode");
        RedisRequests.requireEnum(clusterMode, CLUSTER_MODES, "clusterMode");
        clusterMode = clusterMode != null ? clusterMode : "NONSHARDED";
        Integer shardCount = RedisRequests.positiveInteger(details, "shardCount");
        if ("NONSHARDED".equals(clusterMode) && shardCount != null) {
            throw OciException.invalidParameter("shardCount applies to SHARDED clusters only");
        }
        if ("SHARDED".equals(clusterMode) && shardCount == null) {
            shardCount = DEFAULT_SHARD_COUNT;
        }
        rejectUnsupported(details);
        List<String> nsgIds = RedisRequests.stringList(details, "nsgIds");
        networkReferences.requireSubnet(subnetId);
        networkReferences.requireNsgs(nsgIds);

        String now = clock.instant().toString();
        StoredRedisCluster cluster = new StoredRedisCluster();
        cluster.setId(Ocids.generate("rediscluster", ociContext.realm(), ociContext.regionCode()));
        cluster.setDisplayName(displayName);
        cluster.setCompartmentId(compartmentId);
        cluster.setNodeCount(nodeCount);
        cluster.setNodeMemoryInGBs(memory);
        cluster.setSoftwareVersion(softwareVersion);
        cluster.setSubnetId(subnetId);
        cluster.setNsgIds(nsgIds != null ? nsgIds : List.of());
        cluster.setClusterMode(clusterMode);
        cluster.setShardCount(shardCount);
        cluster.setFreeformTags(RedisRequests.stringMap(details, "freeformTags"));
        cluster.setDefinedTags(RedisRequests.definedTags(details));
        cluster.setTimeCreated(now);
        cluster.setTimeUpdated(now);
        cluster.setEtag(Etags.newEtag());
        cluster.setTenancyId(ociContext.tenancyId());
        cluster.setRegion(ociContext.region());
        // Recorded in mock mode too, so a cluster created then can be started after a switch to real mode.
        cluster.setContainerName(containers != null ? containers.containerName(cluster.getId()) : null);

        if (!realMode()) {
            cluster.setLifecycleState("ACTIVE");
            applyMockEndpoints(cluster);
            clusters.put(cluster.getId(), cluster);
            String workRequestId = workRequests.succeeded(WR_SERVICE, "CREATE_REDIS_CLUSTER", compartmentId,
                    resources(cluster, "CREATED"));
            return new Created(cluster, workRequestId);
        }
        cluster.setLifecycleState("CREATING");
        String workRequestId = workRequests.inProgress(WR_SERVICE, "CREATE_REDIS_CLUSTER", compartmentId,
                resources(cluster, "CREATED"));
        cluster.setWorkRequestId(workRequestId);
        // Stored before the start is queued: the worker looks the cluster up by its partition.
        clusters.put(cluster.getId(), cluster);
        launchStart(cluster);
        LOG.infov("createRedisCluster {0} ({1}), {2}", cluster.getId(), displayName, softwareVersion);
        return new Created(cluster, workRequestId);
    }

    /** Backups, Object Storage imports, config sets and cross-region replicas are not emulated. */
    private static void rejectUnsupported(Map<String, Object> details) {
        for (String field : List.of("ociCacheConfigSetId", "backupId", "primaryClusterId")) {
            String id = RedisRequests.string(details, field);
            if (id != null) {
                throw OciException.relatedResourceNotAuthorizedOrNotFound(
                        "Authorization failed or requested resource not found: " + field + " " + id);
            }
        }
        if (details.get("importFromObjectStorageDetails") != null) {
            throw OciException.invalidParameter(
                    "importFromObjectStorageDetails is not supported: floci-oci only creates empty clusters");
        }
    }

    public StoredRedisCluster getCluster(String clusterId) {
        return clusters.get(clusterId).orElseThrow(() -> notFound(clusterId));
    }

    public List<StoredRedisCluster> listClusters(String compartmentId, String lifecycleState, String displayName,
                                                 String id, String sortBy, String sortOrder) {
        RedisRequests.requireEnum(lifecycleState, LIFECYCLE_STATES, "lifecycleState");
        return clusters.scan(k -> true).stream()
                .filter(c -> compartmentId == null || compartmentId.equals(c.getCompartmentId()))
                .filter(c -> lifecycleState == null || lifecycleState.equals(c.getLifecycleState()))
                .filter(c -> displayName == null || displayName.equals(c.getDisplayName()))
                .filter(c -> id == null || id.equals(c.getId()))
                .sorted(order(sortBy, sortOrder, StoredRedisCluster::getDisplayName, StoredRedisCluster::getTimeCreated,
                        StoredRedisCluster::getId))
                .toList();
    }

    public List<Map<String, Object>> listNodes(String clusterId, String displayName, String sortBy, String sortOrder) {
        StoredRedisCluster cluster = getCluster(clusterId);
        RedisRequests.requireEnum(sortOrder, SORT_ORDERS, "sortOrder");
        RedisRequests.requireEnum(sortBy, SORT_FIELDS, "sortBy");
        List<Map<String, Object>> nodes = new ArrayList<>(cluster.nodesWire().stream()
                .filter(node -> displayName == null || displayName.equals(node.get("displayName")))
                .toList());
        // Nodes share the cluster's creation time, so only displayName gives them an order.
        if ("displayName".equals(sortBy)) {
            Comparator<Map<String, Object>> byName = Comparator.comparing(node -> (String) node.get("displayName"));
            nodes.sort("DESC".equals(sortOrder) ? byName.reversed() : byName);
        }
        return nodes;
    }

    /**
     * The order of a list: by {@code sortBy}, timeCreated newest first and displayName ascending by
     * default, as OCI lists do, then by id.
     */
    static <T> Comparator<T> order(String sortBy, String sortOrder, Function<T, String> name,
                                   Function<T, String> created,
                                   Function<T, String> id) {
        RedisRequests.requireEnum(sortOrder, SORT_ORDERS, "sortOrder");
        RedisRequests.requireEnum(sortBy, SORT_FIELDS, "sortBy");
        boolean byName = "displayName".equals(sortBy);
        // Times compare as instants: Instant.toString drops a zero fraction, so the strings do not sort.
        Comparator<T> order = byName ? Comparator.comparing(name)
                : Comparator.comparing(item -> Instant.parse(created.apply(item)));
        order = order.thenComparing(id);
        boolean descending = sortOrder != null ? "DESC".equals(sortOrder) : !byName;
        return descending ? order.reversed() : order;
    }

    /**
     * Applies the editable fields. A new {@code softwareVersion} or {@code shardCount} reaches the
     * running servers by restarting them, on the new image or with the new number of shards, which
     * empties the cache; every other field is a management-plane fact, so its work request is
     * finished at once.
     */
    public String updateCluster(String clusterId, Map<String, Object> details, String ifMatch) {
        try (NetworkClaims.Claim claim = NetworkClaims.claim(networkIds(details))) {
            return update(clusterId, details, ifMatch);
        }
    }

    private synchronized String update(String clusterId, Map<String, Object> details, String ifMatch) {
        StoredRedisCluster cluster = mutable(clusterId, ifMatch, "ACTIVE");
        // Everything that can be rejected is checked before anything changes: the store hands out
        // the stored object itself, so a half-applied update would stick.
        String configSetId = RedisRequests.string(details, "ociCacheConfigSetId");
        if (configSetId != null) {
            throw OciException.relatedResourceNotAuthorizedOrNotFound(
                    "Authorization failed or requested resource not found: ociCacheConfigSetId " + configSetId);
        }
        Integer nodeCount = RedisRequests.positiveInteger(details, "nodeCount");
        Double memory = RedisRequests.positiveNumber(details, "nodeMemoryInGBs");
        Integer shardCount = RedisRequests.positiveInteger(details, "shardCount");
        if (shardCount != null && !"SHARDED".equals(cluster.getClusterMode())) {
            throw OciException.invalidParameter("shardCount applies to SHARDED clusters only");
        }
        String softwareVersion = RedisRequests.string(details, "softwareVersion");
        RedisRequests.requireEnum(softwareVersion, SOFTWARE_VERSIONS, "softwareVersion");
        List<String> nsgIds = RedisRequests.stringList(details, "nsgIds");
        networkReferences.requireNsgs(nsgIds);

        if (RedisRequests.string(details, "displayName") != null) {
            cluster.setDisplayName(RedisRequests.string(details, "displayName"));
        }
        if (nodeCount != null) {
            cluster.setNodeCount(nodeCount);
        }
        if (memory != null) {
            cluster.setNodeMemoryInGBs(memory);
        }
        boolean newShardCount = shardCount != null && !shardCount.equals(cluster.getShardCount());
        if (shardCount != null) {
            cluster.setShardCount(shardCount);
        }
        if (nsgIds != null) {
            cluster.setNsgIds(nsgIds);
        }
        if (RedisRequests.stringMap(details, "freeformTags") != null) {
            cluster.setFreeformTags(RedisRequests.stringMap(details, "freeformTags"));
        }
        if (RedisRequests.definedTags(details) != null) {
            cluster.setDefinedTags(RedisRequests.definedTags(details));
        }
        boolean newVersion = softwareVersion != null && !softwareVersion.equals(cluster.getSoftwareVersion());
        if (softwareVersion != null) {
            cluster.setSoftwareVersion(softwareVersion);
        }
        if ((newVersion || newShardCount) && realMode()) {
            String workRequestId = begin(cluster, "UPDATING", "UPDATE_REDIS_CLUSTER", "UPDATED");
            launchStart(cluster);
            return workRequestId;
        }
        if (realMode()) {
            applyRealEndpoints(cluster);
        } else {
            applyMockEndpoints(cluster);
        }
        touch(cluster);
        clusters.put(cluster.getId(), cluster);
        return workRequests.succeeded(WR_SERVICE, "UPDATE_REDIS_CLUSTER", cluster.getCompartmentId(),
                resources(cluster, "UPDATED"));
    }

    /** ChangeRedisClusterCompartment: a management-plane move, finished at once. */
    public synchronized String changeCompartment(String clusterId, String compartmentId, String ifMatch) {
        StoredRedisCluster cluster = mutable(clusterId, ifMatch, "ACTIVE", "FAILED");
        cluster.setCompartmentId(compartmentId);
        touch(cluster);
        clusters.put(cluster.getId(), cluster);
        return workRequests.succeeded(WR_SERVICE, "MOVE_REDIS_CLUSTER", compartmentId,
                resources(cluster, "UPDATED"));
    }

    /**
     * Deletes the cluster: its record goes once the container is removed, so a Get then answers
     * 404, which Terraform reads as deleted. An operation still running is canceled.
     */
    public synchronized String deleteCluster(String clusterId, String ifMatch) {
        StoredRedisCluster cluster = getCluster(clusterId);
        Etags.checkIfMatch(ifMatch, cluster.getEtag());
        if ("DELETING".equals(cluster.getLifecycleState())) {
            throw incorrectState(cluster, "deleted");
        }
        pending.remove(clusterId);
        finishWorkRequest(cluster, "CANCELED", null);
        if (!realMode()) {
            clusters.delete(cluster.getId());
            return workRequests.succeeded(WR_SERVICE, "DELETE_REDIS_CLUSTER", cluster.getCompartmentId(),
                    resources(cluster, "DELETED"));
        }
        String workRequestId = begin(cluster, "DELETING", "DELETE_REDIS_CLUSTER", "DELETED");
        runDelete(cluster);
        return workRequestId;
    }

    /**
     * Queues the removal of the container; the record goes once it is removed. When Docker cannot
     * remove it the cluster is FAILED with the error instead, keeps its record and port, and can
     * be deleted again.
     */
    private void runDelete(StoredRedisCluster cluster) {
        runAsync(cluster, current -> {
            try {
                containers.stop(current);
            } catch (RuntimeException e) {
                return () -> recordDeleteFailure(current,
                        "The cache container could not be removed: " + e.getMessage());
            }
            return () -> {
                TenancyAwareStorageBackend.deleteAllIn(clusters, partition(current.getTenancyId(), current.getRegion()),
                        Set.of(current.getId()));
                finishWorkRequest(current, "SUCCEEDED", null);
                LOG.infov("deleteRedisCluster {0}", current.getId());
            };
        });
    }

    boolean realMode() {
        return containers != null && !config.services().redis().mock();
    }

    // ── Endpoints ──────────────────────────────────────────────────────────────

    /**
     * Mock mode: endpoints in the shape OCI documents, {@code <ID>-p.redis.<region>.oci.oraclecloud.com}
     * (docs.oracle.com/en-us/iaas/Content/ocicache/connecttocluster.htm). The {@code -r} replicas
     * host, the node hosts and the loopback address are inferred: nothing listens on them.
     */
    private void applyMockEndpoints(StoredRedisCluster cluster) {
        String unique = shortId(cluster.getId());
        String domain = ".redis." + cluster.getRegion() + ".oci.oraclecloud.com";
        boolean sharded = "SHARDED".equals(cluster.getClusterMode());
        if (sharded) {
            clearPrimaryEndpoints(cluster);
            cluster.setDiscoveryFqdn(unique + domain);
            cluster.setDiscoveryEndpointIpAddress(LOOPBACK);
        } else {
            cluster.setPrimaryFqdn(unique + "-p" + domain);
            cluster.setPrimaryEndpointIpAddress(LOOPBACK);
            cluster.setReplicasFqdn(unique + "-r" + domain);
            cluster.setReplicasEndpointIpAddress(LOOPBACK);
        }
        List<StoredRedisCluster.Node> nodes = new ArrayList<>();
        int shards = sharded ? cluster.getShardCount() : 1;
        for (int shard = 1; shard <= shards; shard++) {
            for (int n = 1; n <= cluster.getNodeCount(); n++) {
                String nodeName = sharded ? cluster.getDisplayName() + "-" + shard + "-" + n
                        : cluster.getDisplayName() + "-" + n;
                nodes.add(new StoredRedisCluster.Node(nodeName,
                        unique + "-" + (sharded ? shard + "-" : "") + n + domain, LOOPBACK,
                        sharded ? shard : null));
            }
        }
        cluster.setNodes(nodes);
    }

    /**
     * Real mode, at the hosts the client endpoints name. Non-sharded: the primary, the replicas and
     * every node are the one container. Sharded: there is no primary or replicas endpoint, the
     * discovery endpoint is the first shard's container, and each shard's nodes are that shard's
     * container. Ports cannot travel on the wire, so they are logged when the cluster goes ACTIVE.
     */
    private void applyRealEndpoints(StoredRedisCluster cluster) {
        List<EndpointInfo> endpoints = containers.clientEndpoints(cluster);
        List<StoredRedisCluster.Node> nodes = new ArrayList<>();
        if (!"SHARDED".equals(cluster.getClusterMode())) {
            String host = endpoints.getFirst().host();
            String ip = ipOf(host);
            cluster.setPrimaryFqdn(host);
            cluster.setPrimaryEndpointIpAddress(ip);
            cluster.setReplicasFqdn(host);
            cluster.setReplicasEndpointIpAddress(ip);
            cluster.setDiscoveryFqdn(null);
            cluster.setDiscoveryEndpointIpAddress(null);
            for (int n = 1; n <= cluster.getNodeCount(); n++) {
                nodes.add(new StoredRedisCluster.Node(cluster.getDisplayName() + "-" + n, host, ip, null));
            }
            cluster.setNodes(nodes);
            return;
        }
        clearPrimaryEndpoints(cluster);
        cluster.setDiscoveryFqdn(endpoints.getFirst().host());
        cluster.setDiscoveryEndpointIpAddress(ipOf(endpoints.getFirst().host()));
        for (int shard = 1; shard <= endpoints.size(); shard++) {
            String host = endpoints.get(shard - 1).host();
            String ip = ipOf(host);
            for (int n = 1; n <= cluster.getNodeCount(); n++) {
                nodes.add(new StoredRedisCluster.Node(cluster.getDisplayName() + "-" + shard + "-" + n, host, ip,
                        shard));
            }
        }
        cluster.setNodes(nodes);
    }

    /**
     * A sharded cluster has no cluster-level primary or replicas endpoint
     * (docs.oracle.com/en-us/iaas/Content/ocicache/connecttocluster.htm); the fields are mandatory
     * in the SDK model, so they go out empty (inferred).
     */
    private static void clearPrimaryEndpoints(StoredRedisCluster cluster) {
        cluster.setPrimaryFqdn(null);
        cluster.setPrimaryEndpointIpAddress(null);
        cluster.setReplicasFqdn(null);
        cluster.setReplicasEndpointIpAddress(null);
    }

    /** The address of {@code host}, or loopback when it does not resolve from here. */
    static String ipOf(String host) {
        if (host == null || "localhost".equalsIgnoreCase(host)) {
            return LOOPBACK;
        }
        try {
            return InetAddress.getByName(host).getHostAddress();
        } catch (UnknownHostException e) {
            LOG.debugv("Could not resolve {0}: {1}", host, e.getMessage());
            return LOOPBACK;
        }
    }

    private static String shortId(String id) {
        String unique = id.substring(id.lastIndexOf('.') + 1);
        return unique.substring(Math.max(0, unique.length() - 16)).toLowerCase(Locale.ROOT);
    }

    // ── Lifecycle engine ───────────────────────────────────────────────────────

    /**
     * Moves the cluster to {@code state} and opens the work request the operation is tracked by.
     * Called under the service lock. A work request the cluster still carries is failed first, so
     * replacing it never leaves it IN_PROGRESS.
     */
    private String begin(StoredRedisCluster cluster, String state, String operationType, String actionType) {
        finishWorkRequest(cluster, "FAILED", SUPERSEDED);
        cluster.setLifecycleState(state);
        cluster.setLifecycleDetails(null);
        touch(cluster);
        String workRequestId = workRequests.inProgress(WR_SERVICE, operationType, cluster.getCompartmentId(),
                resources(cluster, actionType));
        cluster.setWorkRequestId(workRequestId);
        clusters.put(cluster.getId(), cluster);
        return workRequestId;
    }

    /** The Docker work of an operation, returning what to record once it is done. */
    private interface LifecycleStep {
        Runnable run(StoredRedisCluster current);
    }

    /**
     * Runs {@code step} on the lifecycle worker against the cluster as stored at that moment,
     * found in its own partition since the worker has no request scope. The step is skipped when
     * the cluster has gone or has moved on to another operation, which shows as a different work
     * request. Ownership is checked again, under the service lock, before the outcome is
     * recorded. A skipped or dropped step still finishes its own work request.
     */
    private void runAsync(StoredRedisCluster cluster, LifecycleStep step) {
        String tenancyId = cluster.getTenancyId();
        String region = cluster.getRegion();
        String id = cluster.getId();
        String workRequestId = cluster.getWorkRequestId();
        lifecycle.execute(() -> {
            Optional<StoredRedisCluster> current;
            synchronized (this) {
                current = owned(tenancyId, region, id, workRequestId);
                if (current.isEmpty()) {
                    LOG.debugv("OCI Cache cluster {0} has moved on; skipping its queued lifecycle step", id);
                    finishAbandoned(tenancyId, region, id, workRequestId);
                    return;
                }
            }
            Runnable outcome;
            try {
                outcome = step.run(current.get());
            } catch (RuntimeException e) {
                LOG.warnv(e, "Lifecycle step failed for OCI Cache cluster {0}", id);
                outcome = () -> fail(current.get(), e.getMessage());
            }
            synchronized (this) {
                if (owned(tenancyId, region, id, workRequestId).isPresent()) {
                    outcome.run();
                } else if (findIn(tenancyId, region, id).isEmpty()) {
                    LOG.debugv("OCI Cache cluster {0} was reset during its lifecycle step", id);
                    stopQuietly(current.get());
                } else {
                    LOG.debugv("OCI Cache cluster {0} moved on during its lifecycle step", id);
                    finishAbandoned(tenancyId, region, id, workRequestId);
                }
            }
        });
    }

    private void finishAbandoned(String tenancyId, String region, String id, String workRequestId) {
        if (workRequestId == null || findIn(tenancyId, region, id).isEmpty()) {
            return;
        }
        workRequests.finish(tenancyId, region, workRequestId, "FAILED",
                List.of(new StoredWorkRequest.ErrorEntry("InternalServerError", SUPERSEDED)));
    }

    private Optional<StoredRedisCluster> owned(String tenancyId, String region, String id, String workRequestId) {
        return findIn(tenancyId, region, id)
                .filter(cluster -> Objects.equals(workRequestId, cluster.getWorkRequestId()));
    }

    /** Queues a (re)start of the container; the poller takes over once it is running. */
    private void launchStart(StoredRedisCluster cluster) {
        runAsync(cluster, current -> {
            try {
                containers.stop(current);
                containers.start(current);
            } catch (RuntimeException e) {
                return () -> fail(current, "The cache container could not be started: " + e.getMessage());
            }
            return () -> {
                saveIn(current);
                pending.put(current.getId(), new Pending(current.getTenancyId(), current.getRegion(),
                        clock.instant()));
            };
        });
    }

    private void pollReadinessSafely() {
        try {
            pollReadiness();
        } catch (RuntimeException e) {
            LOG.warnv(e, "OCI Cache readiness poll failed");
        }
    }

    /**
     * One pass over the starting clusters: ACTIVE once they serve clients (a PING answered, and for
     * a sharded cluster every slot assigned), FAILED when a container has exited or the ready
     * timeout has passed.
     */
    void pollReadiness() {
        for (Map.Entry<String, Pending> entry : pending.entrySet()) {
            String id = entry.getKey();
            Pending waiting = entry.getValue();
            Optional<StoredRedisCluster> found = findIn(waiting.tenancyId(), waiting.region(), id);
            if (found.isEmpty()) {
                pending.remove(id);
                continue;
            }
            try {
                pollOne(waiting, found.get());
            } catch (RuntimeException e) {
                LOG.warnv(e, "OCI Cache readiness poll failed for cluster {0}", id);
            }
        }
    }

    private void pollOne(Pending waiting, StoredRedisCluster cluster) {
        int timeout = config.services().redis().readyTimeoutSeconds();
        if (probeReady(cluster)) {
            settle(cluster, () -> {
                applyRealEndpoints(cluster);
                cluster.setLifecycleState("ACTIVE");
                cluster.setLifecycleDetails(null);
                touch(cluster);
                saveIn(cluster);
                finishWorkRequest(cluster, "SUCCEEDED", null);
                List<EndpointInfo> endpoints = containers.clientEndpoints(cluster);
                if (endpoints.getFirst().port() != RedisContainerManager.REDIS_PORT) {
                    LOG.infov("OCI Cache cluster {0} is ACTIVE at {1} (TLS): clients must use port {2}, not 6379",
                            cluster.getId(), endpoints, String.valueOf(endpoints.getFirst().port()));
                } else {
                    LOG.infov("OCI Cache cluster {0} is ACTIVE at {1} (TLS)", cluster.getId(), endpoints);
                }
            });
        } else if (!containers.isRunning(cluster)) {
            settle(cluster, () -> fail(cluster, "A cache container exited before the cluster served clients"));
        } else if (clock.instant().isAfter(waiting.since().plusSeconds(timeout))) {
            settle(cluster, () -> fail(cluster, "The cache did not serve clients after " + timeout + " seconds"));
        }
    }

    /** A probe that throws means not ready yet; the checks after it notice an exit or the timeout. */
    private boolean probeReady(StoredRedisCluster cluster) {
        try {
            return containers.probeReady(cluster);
        } catch (RuntimeException e) {
            LOG.debugv("Could not probe OCI Cache cluster {0}: {1}", cluster.getId(), e.getMessage());
            return false;
        }
    }

    /**
     * Records an outcome only while the cluster is still pending, atomically with dropping it from
     * {@link #pending}: a delete or reset that removed it during the probe wins.
     */
    private synchronized void settle(StoredRedisCluster cluster, Runnable outcome) {
        AtomicBoolean recorded = new AtomicBoolean();
        pending.computeIfPresent(cluster.getId(), (id, waiting) -> {
            outcome.run();
            recorded.set(true);
            return null;
        });
        if (!recorded.get()) {
            LOG.debugv("OCI Cache cluster {0} left pending before its start was settled", cluster.getId());
        }
    }

    /** Records a refused removal without trying it again: the retry is the caller's next delete. */
    private void recordDeleteFailure(StoredRedisCluster cluster, String message) {
        cluster.setLifecycleState("FAILED");
        cluster.setLifecycleDetails(message);
        touch(cluster);
        saveIn(cluster);
        finishWorkRequest(cluster, "FAILED", message);
        LOG.warnv("OCI Cache cluster {0} could not be deleted: {1}", cluster.getId(), message);
    }

    private void fail(StoredRedisCluster cluster, String message) {
        stopQuietly(cluster);
        cluster.setLifecycleState("FAILED");
        cluster.setLifecycleDetails(message);
        touch(cluster);
        saveIn(cluster);
        finishWorkRequest(cluster, "FAILED", message);
        LOG.warnv("OCI Cache cluster {0} is FAILED: {1}", cluster.getId(), message);
    }

    private void finishWorkRequest(StoredRedisCluster cluster, String status, String error) {
        if (cluster.getWorkRequestId() == null) {
            return;
        }
        List<StoredWorkRequest.ErrorEntry> errors = error == null ? List.of()
                : List.of(new StoredWorkRequest.ErrorEntry("InternalServerError", error));
        workRequests.finish(cluster.getTenancyId(), cluster.getRegion(), cluster.getWorkRequestId(), status, errors);
        cluster.setWorkRequestId(null);
    }

    /**
     * After a restart of the emulator, brings back the container of every cluster that was up or
     * starting, empty, since a cache keeps no data on disk. A create or version change keeps its
     * work request, which the poller then finishes; a delete is finished.
     */
    void restartPersistedClusters() {
        for (StoredRedisCluster cluster : allClusters()) {
            switch (cluster.getLifecycleState()) {
                case "DELETING" -> runDelete(cluster);
                case "CREATING", "UPDATING" -> launchStart(cluster);
                case "ACTIVE" -> {
                    cluster.setLifecycleState("UPDATING");
                    saveIn(cluster);
                    launchStart(cluster);
                }
                default -> finishWorkRequest(cluster, "FAILED", INTERRUPTED);
            }
        }
    }

    private void stopQuietly(StoredRedisCluster cluster) {
        if (cluster.getContainerName() == null) {
            return;
        }
        try {
            containers.stop(cluster);
        } catch (RuntimeException e) {
            LOG.warnv("Could not stop the sidecar of OCI Cache cluster {0}: {1}", cluster.getId(), e.getMessage());
        }
    }

    private static String partition(String tenancyId, String region) {
        return TenancyAwareStorageBackend.regionalPartition(tenancyId, region);
    }

    private Optional<StoredRedisCluster> findIn(String tenancyId, String region, String id) {
        return TenancyAwareStorageBackend.getIn(clusters, partition(tenancyId, region), id);
    }

    private void saveIn(StoredRedisCluster cluster) {
        TenancyAwareStorageBackend.putIn(clusters, partition(cluster.getTenancyId(), cluster.getRegion()),
                cluster.getId(), cluster);
    }

    private List<StoredRedisCluster> allClusters() {
        return TenancyAwareStorageBackend.scanAll(clusters);
    }

    /** The cluster, when it may be changed: its etag matches and it is in one of {@code states}. */
    private StoredRedisCluster mutable(String clusterId, String ifMatch, String... states) {
        StoredRedisCluster cluster = getCluster(clusterId);
        Etags.checkIfMatch(ifMatch, cluster.getEtag());
        if (!List.of(states).contains(cluster.getLifecycleState())) {
            throw incorrectState(cluster, "changed");
        }
        return cluster;
    }

    private void touch(StoredRedisCluster cluster) {
        cluster.setTimeUpdated(clock.instant().toString());
        cluster.setEtag(Etags.newEtag());
    }

    private static List<StoredWorkRequest.Resource> resources(StoredRedisCluster cluster, String actionType) {
        return List.of(WorkRequestService.resource(ENTITY_TYPE, actionType, cluster.getId(),
                BASE_PATH + cluster.getId()));
    }

    private static OciException notFound(String clusterId) {
        return OciException.notAuthorizedOrNotFound(
                "Authorization failed or requested resource not found: redis cluster " + clusterId);
    }

    /**
     * A request the cluster's lifecycle state refuses. While the state is one an operation passes
     * through, the refusal is {@code 409 IncorrectState}, which OCI SDKs retry; in a settled state
     * a retry cannot succeed, so it is {@code 409 Conflict}, which they do not.
     */
    private static OciException incorrectState(StoredRedisCluster cluster, String action) {
        String message = "OCI Cache cluster " + cluster.getId() + " is " + cluster.getLifecycleState()
                + " and cannot be " + action;
        return TRANSIENT_STATES.contains(cluster.getLifecycleState())
                ? new OciException("IncorrectState", message, 409) : OciException.conflict(message);
    }

    private static ThreadFactory daemon(String name) {
        return runnable -> {
            Thread thread = new Thread(runnable, name);
            thread.setDaemon(true);
            return thread;
        };
    }
}
