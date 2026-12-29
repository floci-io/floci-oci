package io.floci.oci.services.oke;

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
import io.floci.oci.core.common.OciEvents;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.common.Ocids;
import io.floci.oci.core.common.RegistryMirrorLogin;
import io.floci.oci.core.common.RequestContextPropagation;
import io.floci.oci.core.common.ServiceDescriptor;
import io.floci.oci.core.common.ServiceRegistry;
import io.floci.oci.core.storage.TenancyAwareStorageBackend;
import io.floci.oci.core.workrequest.StoredWorkRequest;
import io.floci.oci.core.workrequest.WorkRequestService;
import io.floci.oci.services.oke.model.StoredNodePool;
import io.floci.oci.services.oke.model.StoredOkeCluster;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * Business logic service for OCI Container Engine for Kubernetes (OKE) API emulation.
 */
@ApplicationScoped
public class OkeService implements Resettable, CompartmentUsage, NetworkUsage, RegistryMirrorLogin {

    private static final Logger LOG = Logger.getLogger(OkeService.class);
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int API_TOKEN_BYTES = 32;
    private static final long READINESS_POLL_SECONDS = 3;

    /** A real-mode cluster still CREATING, with the tenancy that owns it and when it started. */
    record PendingCluster(String tenancyId, Instant since) {}

    /** A stored cluster together with the tenancy whose partition it lives in. */
    private record OwnedCluster(String tenancyId, StoredOkeCluster cluster) {}

    /** Runs the readiness poller's work in the partition of the cluster it is for. */
    interface Partitions {
        void runAs(String tenancyId, String region, Runnable task);
    }

    private final StorageBackend<String, StoredOkeCluster> clusters;
    private final StorageBackend<String, StoredNodePool> nodePools;
    private final EmulatorConfig config;
    private final OciContext ociContext;
    private final ServiceRegistry serviceRegistry;
    private final WorkRequestService workRequests;
    private final OkeClusterManager clusterManager;
    private final Supplier<String> tenancyId;
    private final Clock clock;
    private final Map<String, PendingCluster> pendingClusters = new ConcurrentHashMap<>();
    private final ScheduledExecutorService readinessPoller;
    private final NetworkReferences networkReferences;
    private final OkeEvents events;
    private final Partitions partitions;

    @Inject
    public OkeService(StorageFactory storageFactory, EmulatorConfig config,
                      ServiceRegistry serviceRegistry, WorkRequestService workRequests,
                      OkeClusterManager clusterManager, OciContext ociContext,
                      Instance<NetworkReferences> networkReferences, Instance<OciEvents> events,
                      RequestContextPropagation requestContexts) {
        this(
            storageFactory.create("oke", "oke-clusters.json",
                new TypeReference<Map<String, StoredOkeCluster>>() {}),
            storageFactory.create("oke", "oke-nodepools.json",
                new TypeReference<Map<String, StoredNodePool>>() {}),
            config,
            serviceRegistry,
            workRequests,
            clusterManager,
            ociContext::tenancyId,
            Clock.systemUTC(),
            ociContext,
            NetworkReferences.of(networkReferences),
            OciEvents.of(events),
            requestContexts::runAs
        );
    }

    OkeService(StorageBackend<String, StoredOkeCluster> clusters,
               StorageBackend<String, StoredNodePool> nodePools,
               EmulatorConfig config,
               ServiceRegistry serviceRegistry,
               WorkRequestService workRequests,
               OkeClusterManager clusterManager) {
        this(clusters, nodePools, config, serviceRegistry, workRequests, clusterManager,
                () -> config != null ? config.defaultTenancyId() : null, Clock.systemUTC(),
                OciContext.fromConfig(config));
    }

    OkeService(StorageBackend<String, StoredOkeCluster> clusters,
               StorageBackend<String, StoredNodePool> nodePools,
               EmulatorConfig config,
               ServiceRegistry serviceRegistry,
               WorkRequestService workRequests,
               OkeClusterManager clusterManager,
               Supplier<String> tenancyId,
               Clock clock,
               OciContext ociContext) {
        this(clusters, nodePools, config, serviceRegistry, workRequests, clusterManager, tenancyId, clock,
                ociContext, NetworkReferences.NONE, OciEvents.NONE, (tenancy, region, task) -> task.run());
    }

    OkeService(StorageBackend<String, StoredOkeCluster> clusters,
               StorageBackend<String, StoredNodePool> nodePools,
               EmulatorConfig config,
               ServiceRegistry serviceRegistry,
               WorkRequestService workRequests,
               OkeClusterManager clusterManager,
               Supplier<String> tenancyId,
               Clock clock,
               OciContext ociContext,
               NetworkReferences networkReferences,
               OciEvents events,
               Partitions partitions) {
        this.events = new OkeEvents(events);
        this.partitions = partitions;
        this.networkReferences = networkReferences;
        this.ociContext = ociContext;
        this.clusters = clusters;
        this.nodePools = nodePools;
        this.config = config;
        this.serviceRegistry = serviceRegistry;
        this.workRequests = workRequests;
        this.clusterManager = clusterManager;
        this.tenancyId = tenancyId;
        this.clock = clock;
        // No thread starts until the first task is scheduled, which only real mode does.
        this.readinessPoller = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "oke-readiness");
            thread.setDaemon(true);
            return thread;
        });
    }

    void onStart(@Observes StartupEvent ev) {
        if (config.services().oke().enabled()) {
            OkeKubeconfigGenerator.validateAuthMode(config.services().oke().kubeconfigAuth());
            OkeClusterManager.validateEndpointMode(config.services().oke().endpointMode());
        }
        if (serviceRegistry != null) {
            serviceRegistry.register(ServiceDescriptor.builder("oke")
                    .enabled(config.services().oke().enabled())
                    .storageKey("oke")
                    .resourceClasses(OkeController.class, OkeTokenWebhookController.class, LegacyOkeTokenWebhookController.class)
                    .build());
        }
        reconstructClusterState();
        if (realMode() && config.services().oke().enabled()) {
            startReadinessPoller();
        }
    }

    @PreDestroy
    void stopReadinessPoller() {
        readinessPoller.shutdownNow();
    }

    void reconstructClusterState() {
        List<OwnedCluster> existingClusters = backfillInternalFields();
        if (!realMode()) {
            return;
        }
        for (OwnedCluster owned : existingClusters) {
            StoredOkeCluster cluster = owned.cluster();
            if ("FAILED".equals(cluster.getLifecycleState())) {
                continue;
            }
            clusterManager.registerExistingCluster(cluster);
            if (cluster.getCaCertificate() == null || clusterManager.prunesVolumesOnStop()) {
                // Shutdown removed the volume holding the k3s CA, so the new sidecar has a new one.
                cluster.setCaCertificate(null);
                cluster.setLifecycleState("CREATING");
                pendingClusters.put(cluster.getId(), new PendingCluster(owned.tenancyId(), clock.instant()));
            }
            putCluster(owned.tenancyId(), cluster);
        }
    }

    /**
     * Fills the internal fields that clusters stored by an older floci-oci lack (API token,
     * tenancy, region) and persists the ones it changed, so the k3s token file, the webhook scope
     * and {@code CreateKubeconfig} agree after a restart.
     */
    private List<OwnedCluster> backfillInternalFields() {
        List<OwnedCluster> existingClusters = new ArrayList<>();
        // A store that is not tenancy-aware (unit tests) is one partition, named null: the
        // request tenancy in the default region.
        Map<String, Map<String, StoredOkeCluster>> partitions =
                TenancyAwareStorageBackend.entriesByPartition(clusters, null);
        for (Map.Entry<String, Map<String, StoredOkeCluster>> partition : partitions.entrySet()) {
            String name = partition.getKey();
            String owner = name == null ? tenancyId.get() : TenancyAwareStorageBackend.tenancyOf(name);
            String region = name == null
                    ? defaultRegion()
                    : TenancyAwareStorageBackend.regionOf(name).orElse(defaultRegion());
            for (StoredOkeCluster cluster : partition.getValue().values()) {
                if (backfill(cluster, owner, region)) {
                    TenancyAwareStorageBackend.putIn(clusters, partition.getKey(), cluster.getId(), cluster);
                }
                existingClusters.add(new OwnedCluster(owner, cluster));
            }
        }
        return existingClusters;
    }

    private boolean backfill(StoredOkeCluster cluster, String owner, String region) {
        boolean changed = false;
        if (cluster.getApiToken() == null) {
            cluster.setApiToken(newApiToken());
            changed = true;
        }
        if (cluster.getTenancyId() == null && owner != null) {
            cluster.setTenancyId(owner);
            changed = true;
        }
        if (cluster.getRegion() == null && region != null) {
            cluster.setRegion(region);
            changed = true;
        }
        // Clusters stored before GetCluster returned an etag, so their first update can use if-match.
        if (cluster.getEtag() == null) {
            cluster.setEtag(Etags.newEtag());
            changed = true;
        }
        return changed;
    }

    private String defaultRegion() {
        return config != null ? config.defaultRegion() : null;
    }

    private void startReadinessPoller() {
        readinessPoller.scheduleWithFixedDelay(this::pollReadinessSafely,
                READINESS_POLL_SECONDS, READINESS_POLL_SECONDS, TimeUnit.SECONDS);
    }

    private void pollReadinessSafely() {
        try {
            pollReadiness();
        } catch (RuntimeException e) {
            LOG.warnv(e, "OKE readiness poll failed");
        }
    }

    /**
     * One pass over the CREATING clusters: ACTIVE once the k3s API answers (capturing its CA),
     * FAILED when the sidecar has exited or the ready timeout has passed. Each outcome also
     * finishes the CLUSTER_CREATE work request, which is what Terraform and the CLI wait on.
     */
    void pollReadiness() {
        for (Map.Entry<String, PendingCluster> entry : pendingClusters.entrySet()) {
            String clusterId = entry.getKey();
            PendingCluster pending = entry.getValue();
            Optional<StoredOkeCluster> found = findCluster(pending.tenancyId(), clusterId);
            if (found.isEmpty() || !"CREATING".equals(found.get().getLifecycleState())) {
                LOG.debugv("OKE cluster {0} is no longer CREATING in tenancy {1}; stop polling it",
                        clusterId, pending.tenancyId());
                pendingClusters.remove(clusterId);
                continue;
            }
            try {
                pollOne(pending, found.get());
            } catch (RuntimeException e) {
                LOG.warnv(e, "OKE readiness poll failed for cluster {0}", clusterId);
            }
        }
    }

    private void pollOne(PendingCluster pending, StoredOkeCluster cluster) {
        Optional<String> caCertificate = clusterManager.probeReady(cluster);
        if (caCertificate.isPresent()) {
            cluster.setCaCertificate(caCertificate.get());
            finishCreate(pending.tenancyId(), cluster, "ACTIVE", "SUCCEEDED", null);
        } else if (!clusterManager.isClusterRunning(cluster)) {
            finishCreate(pending.tenancyId(), cluster, "FAILED", "FAILED",
                    "The k3s sidecar exited before its API server became ready");
        } else if (clock.instant().isAfter(
                pending.since().plusSeconds(config.services().oke().readyTimeoutSeconds()))) {
            finishCreate(pending.tenancyId(), cluster, "FAILED", "FAILED",
                    "The k3s API server was not ready after "
                            + config.services().oke().readyTimeoutSeconds() + " seconds");
        }
    }

    /**
     * Records the outcome only while the cluster is still pending, atomically with dropping it
     * from {@link #pendingClusters}: a delete or reset that removed it during the probe wins, so
     * the poller never writes back a cluster that is gone.
     */
    private void finishCreate(String owner, StoredOkeCluster cluster, String lifecycleState,
                              String workRequestStatus, String details) {
        AtomicBoolean recorded = new AtomicBoolean();
        pendingClusters.computeIfPresent(cluster.getId(), (id, pending) -> {
            cluster.setLifecycleState(lifecycleState);
            cluster.setLifecycleDetails(details);
            putCluster(owner, cluster);
            if (cluster.getCreateWorkRequestId() != null) {
                // Terraform builds its failure message from the work request's errors.
                List<StoredWorkRequest.ErrorEntry> errors = "FAILED".equals(workRequestStatus) && details != null
                        ? List.of(new StoredWorkRequest.ErrorEntry("InternalServerError", details))
                        : List.of();
                workRequests.finish(owner, cluster.getRegion(),
                        cluster.getCreateWorkRequestId(), workRequestStatus, errors);
            }
            recorded.set(true);
            return null;
        });
        if (!recorded.get()) {
            LOG.debugv("OKE cluster {0} left pending before it became {1}", cluster.getId(), lifecycleState);
            return;
        }
        LOG.infov("OKE cluster {0} is {1}", cluster.getId(), lifecycleState);
        if ("ACTIVE".equals(lifecycleState)) {
            partitions.runAs(owner, cluster.getRegion(), () -> events.clusterCreated(cluster));
        }
    }

    /**
     * Looks a cluster up in an explicit tenancy, for callers outside a request scope, across the
     * tenancy's region partitions: a cluster's OCID region code cannot name its region when a
     * custom default region shares that code.
     */
    Optional<StoredOkeCluster> findCluster(String owner, String clusterId) {
        return TenancyAwareStorageBackend.findInTenancy(clusters, owner, clusterId);
    }

    /** A cluster's nodes log in to the local OCIR with {@link OkeClusterManager#mirrorSecret}. */
    @Override
    public boolean accepts(String tenancyId, String clusterId, String secret) {
        return findCluster(tenancyId, clusterId)
                .filter(cluster -> cluster.getApiToken() != null && !cluster.getApiToken().isBlank())
                .map(cluster -> MessageDigest.isEqual(
                        OkeClusterManager.mirrorSecret(cluster).getBytes(StandardCharsets.UTF_8),
                        secret.getBytes(StandardCharsets.UTF_8)))
                .orElse(false);
    }

    /** Stores a cluster in the partition of the tenancy and region it was created in. */
    private void putCluster(String owner, StoredOkeCluster cluster) {
        TenancyAwareStorageBackend.putIn(clusters,
                TenancyAwareStorageBackend.regionalPartition(owner, cluster.getRegion()), cluster.getId(), cluster);
    }

    private boolean realMode() {
        return clusterManager != null && config != null && !config.services().oke().mock();
    }

    static String newApiToken() {
        byte[] bytes = new byte[API_TOKEN_BYTES];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    @Override
    public void clear() {
        pendingClusters.clear();
        clusters.clear();
        nodePools.clear();
        if (clusterManager != null) {
            clusterManager.clear();
        }
    }

    public record CreateClusterResult(String workRequestId, StoredOkeCluster cluster) {}

    /**
     * The optional settings of CreateClusterDetails, or of UpdateClusterDetails (where
     * {@code endpointConfig} and {@code clusterPodNetworkOptions} cannot change).
     */
    public record ClusterSettings(String type, Map<String, Object> endpointConfig, Map<String, Object> options,
                                  Map<String, Object> imagePolicyConfig,
                                  List<Map<String, Object>> clusterPodNetworkOptions) {
        static final ClusterSettings NONE = new ClusterSettings(null, null, null, null, null);
    }
    public record CreateNodePoolResult(String workRequestId, StoredNodePool nodePool) {}

    /**
     * Where a node pool's nodes go: the deprecated {@code subnetIds} (as the request carried it,
     * checked to be a list of OCIDs here) and {@code nodeConfigDetails}. Either may be null.
     */
    public record NodePoolNetwork(Object subnetIds, Map<String, Object> nodeConfigDetails) {
        static final NodePoolNetwork NONE = new NodePoolNetwork(null, null);
    }

    // ── Clusters ─────────────────────────────────────────────────────────────

    public CreateClusterResult createCluster(String compartmentId, String name, String vcnId,
                                String kubernetesVersion, String kmsKeyId,
                                Map<String, String> freeformTags,
                                Map<String, Map<String, Object>> definedTags) {
        return createCluster(compartmentId, name, vcnId, kubernetesVersion, kmsKeyId, freeformTags, definedTags,
                ClusterSettings.NONE);
    }

    /**
     * The network ids are claimed from before they are checked until the cluster is stored, so a
     * VCN, subnet or NSG delete in between (the sidecar starts in that window) is refused.
     */
    public CreateClusterResult createCluster(String compartmentId, String name, String vcnId,
                                String kubernetesVersion, String kmsKeyId,
                                Map<String, String> freeformTags,
                                Map<String, Map<String, Object>> definedTags,
                                ClusterSettings settings) {
        try (NetworkClaims.Claim claim = NetworkClaims.claim(NetworkUsage.ids(vcnId,
                NetworkUsage.field(settings.endpointConfig(), "subnetId"),
                NetworkUsage.field(settings.endpointConfig(), "nsgIds"),
                NetworkUsage.field(settings.options(), "serviceLbSubnetIds")))) {
            return createClaimedCluster(compartmentId, name, vcnId, kubernetesVersion, kmsKeyId, freeformTags,
                    definedTags, settings);
        }
    }

    private CreateClusterResult createClaimedCluster(String compartmentId, String name, String vcnId,
                                                     String kubernetesVersion, String kmsKeyId,
                                                     Map<String, String> freeformTags,
                                                     Map<String, Map<String, Object>> definedTags,
                                                     ClusterSettings settings) {
        if (compartmentId == null || compartmentId.isBlank()) {
            throw OciException.missingParameter("Missing required parameter: compartmentId");
        }
        if (name == null || name.isBlank()) {
            throw OciException.missingParameter("Missing required parameter: name");
        }
        if (vcnId == null || vcnId.isBlank()) {
            throw OciException.missingParameter("Missing required parameter: vcnId");
        }
        String type = OkeClusterSettings.type(settings.type());
        Map<String, Object> endpointConfig = OkeClusterSettings.endpointConfig(settings.endpointConfig());
        Map<String, Object> options = OkeClusterSettings.createOptions(settings.options());
        networkReferences.requireVcn(vcnId);
        requireEndpointNetwork(endpointConfig, vcnId);
        if (options != null) {
            networkReferences.requireSubnetsInVcn(NetworkReferences.ids(options.get("serviceLbSubnetIds"), "options.serviceLbSubnetIds"), vcnId,
                    "options.serviceLbSubnetIds");
        }
        Map<String, Object> imagePolicyConfig = OkeClusterSettings.imagePolicyConfig(settings.imagePolicyConfig());
        List<Map<String, Object>> podNetworkOptions =
                OkeClusterSettings.podNetworkOptions(settings.clusterPodNetworkOptions());

        String clusterId = Ocids.generate("cluster", ociContext.realm(), ociContext.regionCode());
        StoredOkeCluster cluster = new StoredOkeCluster();
        cluster.setId(clusterId);
        cluster.setName(name);
        cluster.setCompartmentId(compartmentId);
        cluster.setVcnId(vcnId);
        cluster.setKubernetesVersion(kubernetesVersion != null ? kubernetesVersion : "v1.30.1");
        cluster.setKmsKeyId(kmsKeyId);
        cluster.setLifecycleState("CREATING");
        cluster.setLifecycleDetails(null);
        cluster.setMetadata(new StoredOkeCluster.ClusterMetadata(Instant.now()));
        cluster.setFreeformTags(freeformTags);
        cluster.setDefinedTags(definedTags);
        cluster.setType(type);
        cluster.setEndpointConfig(endpointConfig);
        cluster.setOptions(options);
        cluster.setImagePolicyConfig(imagePolicyConfig);
        cluster.setClusterPodNetworkOptions(podNetworkOptions);
        cluster.setEtag(Etags.newEtag());
        cluster.setApiToken(newApiToken());
        cluster.setTenancyId(tenancyId.get());
        cluster.setRegion(ociContext.region());

        if (clusterManager != null) {
            clusterManager.startCluster(cluster);
        } else {
            cluster.setEndpoints(Map.of(
                "kubernetes", "https://127.0.0.1:6443",
                "privateEndpoint", "10.0.0.10:6443"
            ));
            cluster.setLifecycleState("ACTIVE");
        }

        StoredWorkRequest.Resource res = WorkRequestService.resource(
            "cluster", "CREATED", clusterId, "/20180222/clusters/" + clusterId
        );
        boolean creating = "CREATING".equals(cluster.getLifecycleState());
        String workRequestId = creating
                ? workRequests.inProgress("oke", "CLUSTER_CREATE", compartmentId, List.of(res))
                : workRequests.succeeded("oke", "CLUSTER_CREATE", compartmentId, List.of(res));
        if (creating) {
            cluster.setCreateWorkRequestId(workRequestId);
        }
        clusters.put(clusterId, cluster);
        events.clusterCreating(cluster);
        if (creating) {
            // Only once stored: the poller drops a pending entry whose cluster it cannot find.
            pendingClusters.put(clusterId, new PendingCluster(cluster.getTenancyId(), clock.instant()));
        } else {
            events.clusterCreated(cluster);
        }
        return new CreateClusterResult(workRequestId, cluster);
    }

    /**
     * OCI does not say what a node pool on a cluster that is not ACTIVE gets, so this is
     * floci-oci's choice: a CREATING cluster is 409 IncorrectState, which SDKs retry until the
     * cluster is ready, and a cluster that failed or is going away is 409 Conflict.
     */
    private static void requireClusterTakesNodePools(StoredOkeCluster cluster) {
        String state = cluster.getLifecycleState();
        if ("CREATING".equals(state)) {
            throw new OciException("IncorrectState", "Cluster " + cluster.getId()
                    + " is CREATING; node pools can be created once it is ACTIVE", 409);
        }
        if ("FAILED".equals(state) || "DELETING".equals(state) || "DELETED".equals(state)) {
            throw OciException.conflict("Cluster " + cluster.getId() + " is " + state
                    + " and cannot take node pools");
        }
    }

    public StoredOkeCluster getCluster(String clusterId) {
        return clusters.get(clusterId)
                .orElseThrow(() -> OciException.notAuthorizedOrNotFound("Cluster not found: " + clusterId));
    }

    public List<StoredOkeCluster> listClusters(String compartmentId) {
        return clusters.scan(k -> true).stream()
                .filter(c -> compartmentId == null || compartmentId.equals(c.getCompartmentId()))
                .toList();
    }

    public String updateCluster(String clusterId, String name, String kubernetesVersion) {
        return updateCluster(clusterId, name, kubernetesVersion, null, null, ClusterSettings.NONE, null);
    }

    /**
     * UpdateCluster: the name, version, tags, type, image policy and the options
     * UpdateClusterOptionsDetails allows. Everything is checked before anything changes. The
     * cluster updates are synchronized, so two writes carrying the same etag cannot both pass
     * {@code if-match}.
     */
    public synchronized String updateCluster(String clusterId, String name, String kubernetesVersion,
                                Map<String, String> freeformTags, Map<String, Map<String, Object>> definedTags,
                                ClusterSettings settings, String ifMatch) {
        StoredOkeCluster cluster = getCluster(clusterId);
        Etags.checkIfMatch(ifMatch, cluster.getEtag());
        String type = OkeClusterSettings.type(settings.type());
        Map<String, Object> imagePolicyConfig = OkeClusterSettings.imagePolicyConfig(settings.imagePolicyConfig());
        Map<String, Object> options = OkeClusterSettings.updatedOptions(cluster.getOptions(), settings.options());
        if (name != null && !name.isBlank()) {
            cluster.setName(name);
        }
        if (kubernetesVersion != null && !kubernetesVersion.isBlank()) {
            cluster.setKubernetesVersion(kubernetesVersion);
        }
        if (freeformTags != null) {
            cluster.setFreeformTags(freeformTags);
        }
        if (definedTags != null) {
            cluster.setDefinedTags(definedTags);
        }
        if (type != null) {
            cluster.setType(type);
        }
        if (imagePolicyConfig != null) {
            cluster.setImagePolicyConfig(imagePolicyConfig);
        }
        cluster.setOptions(options);
        return clusterUpdated(cluster);
    }

    /** UpdateClusterEndpointConfig: NSGs, public IP and security attributes; the subnet stays. */
    public synchronized String updateClusterEndpointConfig(String clusterId, Map<String, Object> details,
                                                           String ifMatch) {
        StoredOkeCluster cluster = getCluster(clusterId);
        Etags.checkIfMatch(ifMatch, cluster.getEtag());
        Map<String, Object> update = details != null ? details : Map.of();
        try (NetworkClaims.Claim claim = NetworkClaims.claim(NetworkUsage.ids(update.get("nsgIds")))) {
            networkReferences.requireNsgs(NetworkReferences.ids(update.get("nsgIds"), "nsgIds"));
            cluster.setEndpointConfig(OkeClusterSettings.updatedEndpointConfig(cluster.getEndpointConfig(), update));
            return clusterUpdated(cluster);
        }
    }

    /**
     * ClusterMigrateToNativeVcn: gives a cluster without one its endpoint config, which is what
     * Terraform calls when {@code endpoint_config} is added to an existing cluster. There is no
     * VCN, so nothing else changes.
     */
    public synchronized String migrateClusterToNativeVcn(String clusterId, Map<String, Object> details,
                                                         String ifMatch) {
        StoredOkeCluster cluster = getCluster(clusterId);
        Etags.checkIfMatch(ifMatch, cluster.getEtag());
        Object endpointConfig = details != null ? details.get("endpointConfig") : null;
        if (!(endpointConfig instanceof Map<?, ?> config)) {
            throw OciException.missingParameter("Missing required parameter: endpointConfig");
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> requested = (Map<String, Object>) config;
        Map<String, Object> endpoint = OkeClusterSettings.endpointConfig(requested);
        try (NetworkClaims.Claim claim = NetworkClaims.claim(NetworkUsage.ids(
                NetworkUsage.field(endpoint, "subnetId"), NetworkUsage.field(endpoint, "nsgIds")))) {
            requireEndpointNetwork(endpoint, cluster.getVcnId());
            cluster.setEndpointConfig(endpoint);
            return clusterUpdated(cluster);
        }
    }

    private void requireEndpointNetwork(Map<String, Object> endpointConfig, String vcnId) {
        if (endpointConfig == null) {
            return;
        }
        if (endpointConfig.get("subnetId") != null) {
            networkReferences.requireSubnetsInVcn(List.of(String.valueOf(endpointConfig.get("subnetId"))), vcnId,
                    "endpointConfig.subnetId");
        }
        networkReferences.requireNsgs(NetworkReferences.ids(endpointConfig.get("nsgIds"), "endpointConfig.nsgIds"));
    }

    private String clusterUpdated(StoredOkeCluster cluster) {
        cluster.setEtag(Etags.newEtag());
        clusters.put(cluster.getId(), cluster);
        StoredWorkRequest.Resource res = WorkRequestService.resource(
            "cluster", "UPDATED", cluster.getId(), "/20180222/clusters/" + cluster.getId()
        );
        events.cluster("updatecluster", cluster);
        return workRequests.succeeded("oke", "CLUSTER_UPDATE", cluster.getCompartmentId(), List.of(res));
    }

    public String deleteCluster(String clusterId) {
        StoredOkeCluster cluster = getCluster(clusterId);
        if (pendingClusters.remove(clusterId) != null && cluster.getCreateWorkRequestId() != null) {
            workRequests.finish(cluster.getTenancyId(), cluster.getRegion(),
                    cluster.getCreateWorkRequestId(), "CANCELED");
        }
        if (clusterManager != null) {
            clusterManager.stopCluster(cluster);
        }

        List<StoredNodePool> dependentPools = listNodePools(null, clusterId);
        for (StoredNodePool pool : dependentPools) {
            pool.setLifecycleState("DELETED");
            nodePools.delete(pool.getId());
        }

        cluster.setLifecycleState("DELETED");
        clusters.delete(clusterId);

        StoredWorkRequest.Resource res = WorkRequestService.resource(
            "cluster", "DELETED", clusterId, "/20180222/clusters/" + clusterId
        );
        events.cluster("deletecluster", cluster);
        return workRequests.succeeded("oke", "CLUSTER_DELETE", cluster.getCompartmentId(), List.of(res));
    }

    public CreateNodePoolResult createNodePool(String compartmentId, String clusterId, String name,
                                 String kubernetesVersion, String nodeShape,
                                 int quantityPerSubnet,
                                 Map<String, String> freeformTags,
                                 Map<String, Map<String, Object>> definedTags) {
        return createNodePool(compartmentId, clusterId, name, kubernetesVersion, nodeShape, quantityPerSubnet,
                freeformTags, definedTags, NodePoolNetwork.NONE);
    }

    /**
     * Each subnet the node pool names must be in the cluster's VCN. The network ids are claimed
     * from before they are checked until the node pool is stored, as on CreateCluster.
     */
    public CreateNodePoolResult createNodePool(String compartmentId, String clusterId, String name,
                                 String kubernetesVersion, String nodeShape,
                                 int quantityPerSubnet,
                                 Map<String, String> freeformTags,
                                 Map<String, Map<String, Object>> definedTags,
                                 NodePoolNetwork network) {
        List<String> subnetIds = OkeNodePoolSettings.subnetIds(network.subnetIds());
        try (NetworkClaims.Claim claim = NetworkClaims.claim(
                OkeNodePoolSettings.networkIds(subnetIds, network.nodeConfigDetails()))) {
            return createClaimedNodePool(compartmentId, clusterId, name, kubernetesVersion, nodeShape,
                    quantityPerSubnet, freeformTags, definedTags, subnetIds, network.nodeConfigDetails());
        }
    }

    private CreateNodePoolResult createClaimedNodePool(String compartmentId, String clusterId, String name,
                                                       String kubernetesVersion, String nodeShape,
                                                       int quantityPerSubnet,
                                                       Map<String, String> freeformTags,
                                                       Map<String, Map<String, Object>> definedTags,
                                                       List<String> subnetIds,
                                                       Map<String, Object> requestedNodeConfig) {
        if (compartmentId == null || compartmentId.isBlank()) {
            throw OciException.missingParameter("Missing required parameter: compartmentId");
        }
        if (clusterId == null || clusterId.isBlank()) {
            throw OciException.missingParameter("Missing required parameter: clusterId");
        }
        StoredOkeCluster cluster = getCluster(clusterId);
        requireClusterTakesNodePools(cluster);
        if (name == null || name.isBlank()) {
            throw OciException.missingParameter("Missing required parameter: name");
        }
        Map<String, Object> nodeConfig = OkeNodePoolSettings.createNodeConfig(requestedNodeConfig);
        OkeNodePoolSettings.requireNetwork(networkReferences, cluster.getVcnId(), subnetIds, nodeConfig);

        String nodePoolId = Ocids.generate("nodepool", ociContext.realm(), ociContext.regionCode());
        StoredNodePool pool = new StoredNodePool();
        pool.setId(nodePoolId);
        pool.setName(name);
        pool.setCompartmentId(compartmentId);
        pool.setClusterId(clusterId);
        pool.setKubernetesVersion(kubernetesVersion != null ? kubernetesVersion : "v1.30.1");
        pool.setNodeShape(nodeShape != null ? nodeShape : "VM.Standard.E4.Flex");
        pool.setQuantityPerSubnet(quantityPerSubnet > 0 ? quantityPerSubnet : 1);
        pool.setSubnetIds(subnetIds);
        pool.setNodeConfigDetails(nodeConfig);
        pool.setLifecycleState("ACTIVE");
        pool.setTimeCreated(Instant.now());
        pool.setFreeformTags(freeformTags);
        pool.setDefinedTags(definedTags);

        nodePools.put(nodePoolId, pool);

        StoredWorkRequest.Resource res = WorkRequestService.resource(
            "nodepool", "CREATED", nodePoolId, "/20180222/nodePools/" + nodePoolId
        );
        events.nodePool("createnodepool", pool);
        String workRequestId = workRequests.succeeded("oke", "NODEPOOL_CREATE", compartmentId, List.of(res));
        return new CreateNodePoolResult(workRequestId, pool);
    }

    public StoredNodePool getNodePool(String nodePoolId) {
        return nodePools.get(nodePoolId)
                .orElseThrow(() -> OciException.notAuthorizedOrNotFound("NodePool not found: " + nodePoolId));
    }

    public List<StoredNodePool> listNodePools(String compartmentId, String clusterId) {
        return nodePools.scan(k -> true).stream()
                .filter(p -> compartmentId == null || compartmentId.equals(p.getCompartmentId()))
                .filter(p -> clusterId == null || clusterId.equals(p.getClusterId()))
                .toList();
    }

    public String updateNodePool(String nodePoolId, String name, String kubernetesVersion, Integer quantityPerSubnet) {
        return updateNodePool(nodePoolId, name, kubernetesVersion, quantityPerSubnet, NodePoolNetwork.NONE);
    }

    /**
     * UpdateNodePool. A new {@code subnetIds} replaces the old one, and a {@code nodeConfigDetails}
     * replaces the fields it carries; both are checked like on CreateNodePool before anything
     * changes, under a claim held until the node pool is stored.
     */
    public synchronized String updateNodePool(String nodePoolId, String name, String kubernetesVersion,
                                              Integer quantityPerSubnet, NodePoolNetwork network) {
        StoredNodePool pool = getNodePool(nodePoolId);
        List<String> subnetIds = OkeNodePoolSettings.subnetIds(network.subnetIds());
        Map<String, Object> nodeConfig =
                OkeNodePoolSettings.updatedNodeConfig(pool.getNodeConfigDetails(), network.nodeConfigDetails());
        try (NetworkClaims.Claim claim = NetworkClaims.claim(
                OkeNodePoolSettings.networkIds(subnetIds, network.nodeConfigDetails()))) {
            if (subnetIds != null || network.nodeConfigDetails() != null) {
                String vcnId = clusters.get(pool.getClusterId()).map(StoredOkeCluster::getVcnId).orElse(null);
                OkeNodePoolSettings.requireNetwork(networkReferences, vcnId, subnetIds,
                        network.nodeConfigDetails() != null ? nodeConfig : null);
            }
            if (subnetIds != null) {
                pool.setSubnetIds(subnetIds);
            }
            pool.setNodeConfigDetails(nodeConfig);
            return nodePoolUpdated(pool, name, kubernetesVersion, quantityPerSubnet);
        }
    }

    private String nodePoolUpdated(StoredNodePool pool, String name, String kubernetesVersion,
                                   Integer quantityPerSubnet) {
        String nodePoolId = pool.getId();
        if (name != null && !name.isBlank()) {
            pool.setName(name);
        }
        if (kubernetesVersion != null && !kubernetesVersion.isBlank()) {
            pool.setKubernetesVersion(kubernetesVersion);
        }
        if (quantityPerSubnet != null && quantityPerSubnet > 0) {
            pool.setQuantityPerSubnet(quantityPerSubnet);
        }
        nodePools.put(nodePoolId, pool);

        StoredWorkRequest.Resource res = WorkRequestService.resource(
            "nodepool", "UPDATED", nodePoolId, "/20180222/nodePools/" + nodePoolId
        );
        events.nodePool("updatenodepool", pool);
        return workRequests.succeeded("oke", "NODEPOOL_UPDATE", pool.getCompartmentId(), List.of(res));
    }

    public String deleteNodePool(String nodePoolId) {
        StoredNodePool pool = getNodePool(nodePoolId);
        pool.setLifecycleState("DELETED");
        nodePools.delete(nodePoolId);

        StoredWorkRequest.Resource res = WorkRequestService.resource(
            "nodepool", "DELETED", nodePoolId, "/20180222/nodePools/" + nodePoolId
        );
        events.nodePool("deletenodepool", pool);
        return workRequests.succeeded("oke", "NODEPOOL_DELETE", pool.getCompartmentId(), List.of(res));
    }

    @Override
    public List<String> resourcesIn(String tenancyId, String compartmentId) {
        return Stream.concat(
                CompartmentUsage.live(clusters, tenancyId, compartmentId, StoredOkeCluster::getCompartmentId,
                        StoredOkeCluster::getLifecycleState, c -> "cluster " + c.getId()),
                CompartmentUsage.live(nodePools, tenancyId, compartmentId, StoredNodePool::getCompartmentId,
                        StoredNodePool::getLifecycleState, p -> "node pool " + p.getId())).toList();
    }

    /**
     * A cluster holds its VCN, its endpoint subnet and NSGs, and its service load balancer
     * subnets; a node pool holds its node subnets, NSGs, pod subnets and pod NSGs.
     */
    @Override
    public List<String> resourcesUsing(String networkId) {
        return Stream.concat(
                NetworkUsage.using(clusters.scan(k -> true), networkId, StoredOkeCluster::getLifecycleState,
                        cluster -> NetworkUsage.ids(cluster.getVcnId(),
                                NetworkUsage.field(cluster.getEndpointConfig(), "subnetId"),
                                NetworkUsage.field(cluster.getEndpointConfig(), "nsgIds"),
                                NetworkUsage.field(cluster.getOptions(), "serviceLbSubnetIds")),
                        cluster -> "cluster " + cluster.getId()),
                NetworkUsage.using(nodePools.scan(k -> true), networkId, StoredNodePool::getLifecycleState,
                        pool -> OkeNodePoolSettings.networkIds(pool.getSubnetIds(), pool.getNodeConfigDetails()),
                        pool -> "node pool " + pool.getId())).toList();
    }
}
