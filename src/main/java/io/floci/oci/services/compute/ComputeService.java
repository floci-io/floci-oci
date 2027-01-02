package io.floci.oci.services.compute;

import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageFactory;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.CompartmentUsage;
import io.floci.oci.core.common.Etags;
import io.floci.oci.core.common.KeyedSerialExecutor;
import io.floci.oci.core.common.NetworkReferences;
import io.floci.oci.core.common.NetworkUsage;
import io.floci.oci.core.common.OciContext;
import io.floci.oci.core.common.OciEvents;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.common.Ocids;
import io.floci.oci.core.common.PartitionRunner;
import io.floci.oci.core.common.Regions;
import io.floci.oci.core.common.RequestContextPropagation;
import io.floci.oci.core.common.ServiceDescriptor;
import io.floci.oci.core.common.ServiceRegistry;
import io.floci.oci.core.common.Timestamps;
import io.floci.oci.core.storage.TenancyAwareStorageBackend;
import io.floci.oci.core.workrequest.StoredWorkRequest;
import io.floci.oci.core.workrequest.WorkRequestService;
import io.floci.oci.services.compute.model.StoredBlockVolumeReplica;
import io.floci.oci.services.compute.model.StoredBootVolume;
import io.floci.oci.services.compute.model.StoredBootVolumeAttachment;
import io.floci.oci.services.compute.model.StoredImage;
import io.floci.oci.services.compute.model.StoredInstance;
import io.floci.oci.services.compute.model.StoredVnicAttachment;
import io.floci.oci.services.compute.model.StoredVolume;
import io.floci.oci.services.compute.model.StoredVolumeAttachment;
import io.floci.oci.services.identity.IdentityService;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * OCI Compute instances ({@code /20160918}, oci-go-sdk/core ComputeClient), with the VNIC and boot
 * volume attachments and the boot volume each launch creates. LaunchInstance answers at once with
 * the instance PROVISIONING; the container is started in the background and the instance becomes
 * RUNNING, which is what the Terraform provider and the CLI's {@code --wait-for-state} poll for.
 * InstanceAction and TerminateInstance work the same way: STOPPING, STARTING and TERMINATING are
 * read until Docker has done the work. In mock mode nothing touches Docker and every transition is
 * immediate.
 *
 * <p>Every change to stored state happens under this object's lock. The Docker work runs outside
 * it, on one serial queue per instance, inside a request context for the instance's tenancy and
 * region, and records its outcome under the lock again; a step whose instance was terminated or
 * forgotten meanwhile only cleans up what it started. A TERMINATED instance stays readable for
 * {@code terminated-retention-seconds}, then is forgotten.
 */
@ApplicationScoped
public class ComputeService implements Resettable, CompartmentUsage, NetworkUsage {

    private static final Logger LOG = Logger.getLogger(ComputeService.class);

    static final String WR_SERVICE = "compute";
    static final String API_PREFIX = "/20160918";
    static final String ENTITY_TYPE = "instance";
    static final String INTERRUPTED = "The operation was interrupted by a restart of floci-oci";
    static final Set<String> ACTIONS = Set.of("STOP", "START", "SOFTRESET", "RESET", "SOFTSTOP",
            "SENDDIAGNOSTICINTERRUPT", "DIAGNOSTICREBOOT", "REBOOTMIGRATE");
    private static final Set<String> FAULT_DOMAINS = Set.of("FAULT-DOMAIN-1", "FAULT-DOMAIN-2", "FAULT-DOMAIN-3");
    private static final Set<String> GONE = Set.of("TERMINATING", "TERMINATED");
    // UpdateInstanceDetails.metadata: these cannot be changed, removed or added after launch.
    private static final List<String> LAUNCH_ONLY_METADATA = List.of("user_data", "ssh_authorized_keys");
    // STOPPING keeps its address: a refused stop returns the instance to RUNNING with the container
    // still up. The metadata service answers RUNNING instances only, so it is never served meanwhile.
    private static final Set<String> NO_CONTAINER_ADDRESS = Set.of("STOPPED", "TERMINATING", "TERMINATED");
    static final List<String> ECHOED_BLOCKS = List.of("launchOptions", "agentConfig", "availabilityConfig",
            "instanceOptions", "platformConfig", "preemptibleInstanceConfig");
    static final long DEFAULT_VOLUME_GBS = 1024;
    static final long MIN_VOLUME_GBS = 50;
    static final long MAX_VOLUME_GBS = 32768;
    static final long MAX_VPUS_PER_GB = 120;
    static final String DEVICE_PREFIX = "/dev/oracleoci/oraclevd";
    static final String MOUNT_ROOT = "/mnt/";
    // Block volume replicas: OCI's own wording, double period included (probed 2026-12-19).
    static final String TOO_MANY_REPLICAS = "The maximum number of volume replicas you can specify is one. Remove"
            + " all of the volume replicas from the list except for one and retry the operation..";
    static final String BAD_REPLICA_DOMAIN = "availabilityDomain of volume replica is invalid or incorrectly formatted.";
    static final String NOTHING_TO_UPDATE = "Parameters are invalid or incorrectly formatted. Update volume requires"
            + " at least one parameter to update.";
    static final String REPLICATION_ENABLED = "Volume %s cannot be deleted while volume replication is enabled."
            + " Disable volume replication before deleting the volume.";
    // UpdateVolume's replica refusals, as OCI words them (probed 2026-12-20).
    static final String REPLICA_EXISTS = "A volume replica %s already exists for volume %s in a different"
            + " Availability Domain.";
    static final String REPLICA_IN_OWN_DOMAIN = "Target AD %s cannot be the same as the source volume";
    static final DateTimeFormatter NAME_STAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmm").withZone(ZoneOffset.UTC);

    /** A volume as an answer shows it, with the replicas it lists. */
    public record VolumeAnswer(StoredVolume volume, List<StoredBlockVolumeReplica> replicas) {
    }

    /**
     * The files a new volume starts with.
     *
     * @param details   the {@code sourceDetails} the volume reads back
     * @param sizeInGBs the volume's size unless the create asks for more
     * @param queue     the OCID whose background work the copy waits its turn with
     * @param copyInto  copies the files into the volume with the given OCID; it throws when that fails
     */
    record VolumeSource(Map<String, Object> details, long sizeInGBs, String queue, Consumer<String> copyInto) {
    }

    /** One entry of a create's or an update's {@code blockVolumeReplicas}, with the region of its domain. */
    private record ReplicaRequest(String availabilityDomain, String region, String displayName, String kmsKeyId) {
    }

    /** What LaunchInstance and UpdateInstance return: the body and the work request. */
    public record Changed(StoredInstance instance, String workRequestId) {
    }

    private final StorageBackend<String, StoredInstance> instances;
    private final StorageBackend<String, StoredVnicAttachment> vnicAttachments;
    private final StorageBackend<String, StoredBootVolume> bootVolumes;
    private final StorageBackend<String, StoredBootVolumeAttachment> bootVolumeAttachments;
    private final StorageBackend<String, StoredVolume> volumes;
    private final StorageBackend<String, StoredVolumeAttachment> volumeAttachments;
    private final StorageBackend<String, StoredImage> images;
    private final EmulatorConfig config;
    private final ServiceRegistry serviceRegistry;
    private final WorkRequestService workRequests;
    private final ComputeInstanceManager manager;
    private final OciContext ociContext;
    private final NetworkReferences networkReferences;
    private final Function<String, String> vnicPrivateIp;
    private final Predicate<String> knownAvailabilityDomain;
    private final StorageBackend<String, StoredBlockVolumeReplica> replicas;
    private final Function<String, Optional<String>> availabilityDomainRegion;
    private final PartitionRunner partitions;
    private final Clock clock;
    private final ComputeInstanceEvents events;
    private final ComputeImageEvents imageEvents;
    private final BlockVolumeEvents volumeEvents;
    private final KeyedSerialExecutor lifecycle;
    private final ExecutorService ownedLifecycle;
    private final Executor userDataRunner;
    private final Map<String, FutureTask<Void>> userDataRuns = new ConcurrentHashMap<>();
    /** How many backups of a volume are under way; guarded by this. */
    private final Map<String, Integer> beingBackedUp = new HashMap<>();
    /** Held while a volume's files are copied and while a container that mounts it starts. */
    private final Map<String, ReentrantLock> volumeLocks = new ConcurrentHashMap<>();

    @Inject
    public ComputeService(StorageFactory storageFactory, EmulatorConfig config, ServiceRegistry serviceRegistry,
                          WorkRequestService workRequests, ComputeInstanceManager manager, OciContext ociContext,
                          Instance<NetworkReferences> networkReferences, ComputeVnics vnics,
                          IdentityService identity, RequestContextPropagation requestContexts,
                          Instance<OciEvents> events) {
        this(storageFactory.create("compute", "compute-instances.json",
                        new TypeReference<Map<String, StoredInstance>>() {}),
                storageFactory.create("compute", "compute-vnic-attachments.json",
                        new TypeReference<Map<String, StoredVnicAttachment>>() {}),
                storageFactory.create("compute", "compute-boot-volumes.json",
                        new TypeReference<Map<String, StoredBootVolume>>() {}),
                storageFactory.create("compute", "compute-boot-volume-attachments.json",
                        new TypeReference<Map<String, StoredBootVolumeAttachment>>() {}),
                storageFactory.create("compute", "compute-volumes.json",
                        new TypeReference<Map<String, StoredVolume>>() {}),
                storageFactory.create("compute", "compute-volume-attachments.json",
                        new TypeReference<Map<String, StoredVolumeAttachment>>() {}),
                storageFactory.create("compute", "compute-images.json",
                        new TypeReference<Map<String, StoredImage>>() {}),
                config, serviceRegistry, workRequests, manager, ociContext, NetworkReferences.of(networkReferences),
                vnics::privateIp,
                ad -> !config.services().identity().enabled() || identity.isAvailabilityDomain(ad),
                storageFactory.create("compute", "compute-block-volume-replicas.json",
                        new TypeReference<Map<String, StoredBlockVolumeReplica>>() {}),
                // With Identity disabled any domain is accepted, and one it cannot place is in this region.
                ad -> config.services().identity().enabled() ? identity.availabilityDomainRegion(ad)
                        : identity.availabilityDomainRegion(ad).or(() -> Optional.of(ociContext.region())),
                requestContexts::runAs, Clock.systemUTC(), null, OciEvents.of(events));
    }

    /**
     * Storage-injecting constructor for tests.
     *
     * @param vnicPrivateIp the private IP Networking gave a VNIC, or null
     * @param lifecycle     runs the Docker work, serialized per instance on top of it, and each
     *                      instance's user_data outside that queue; null for the service's own
     *                      daemon thread pool
     */
    ComputeService(StorageBackend<String, StoredInstance> instances,
                   StorageBackend<String, StoredVnicAttachment> vnicAttachments,
                   StorageBackend<String, StoredBootVolume> bootVolumes,
                   StorageBackend<String, StoredBootVolumeAttachment> bootVolumeAttachments,
                   StorageBackend<String, StoredVolume> volumes,
                   StorageBackend<String, StoredVolumeAttachment> volumeAttachments,
                   StorageBackend<String, StoredImage> images,
                   EmulatorConfig config, ServiceRegistry serviceRegistry, WorkRequestService workRequests,
                   ComputeInstanceManager manager, OciContext ociContext, NetworkReferences networkReferences,
                   Function<String, String> vnicPrivateIp, Predicate<String> knownAvailabilityDomain,
                   StorageBackend<String, StoredBlockVolumeReplica> replicas,
                   Function<String, Optional<String>> availabilityDomainRegion,
                   PartitionRunner partitions, Clock clock, Executor lifecycle, OciEvents events) {
        this.instances = instances;
        this.vnicAttachments = vnicAttachments;
        this.bootVolumes = bootVolumes;
        this.bootVolumeAttachments = bootVolumeAttachments;
        this.volumes = volumes;
        this.volumeAttachments = volumeAttachments;
        this.images = images;
        this.config = config;
        this.serviceRegistry = serviceRegistry;
        this.workRequests = workRequests;
        this.manager = manager;
        this.ociContext = ociContext;
        this.networkReferences = networkReferences;
        this.vnicPrivateIp = vnicPrivateIp;
        this.knownAvailabilityDomain = knownAvailabilityDomain;
        this.replicas = replicas;
        this.availabilityDomainRegion = availabilityDomainRegion;
        this.partitions = partitions;
        this.clock = clock;
        this.events = new ComputeInstanceEvents(events);
        this.imageEvents = new ComputeImageEvents(events);
        this.volumeEvents = new BlockVolumeEvents(events);
        // No thread starts until the first task is submitted, which only real mode does.
        this.ownedLifecycle = lifecycle != null ? null : Executors.newCachedThreadPool(daemon());
        this.userDataRunner = lifecycle != null ? lifecycle : ownedLifecycle;
        this.lifecycle = new KeyedSerialExecutor(userDataRunner);
    }

    void onStart(@Observes StartupEvent ev) {
        serviceRegistry.register(ServiceDescriptor.builder("compute")
                .enabled(config.services().compute().enabled())
                .storageKey("compute")
                .resourceClasses(ComputeController.class, ComputeMetadataController.class,
                        ComputeFederationController.class, VolumeBackupPolicyController.class,
                        VolumeBackupController.class)
                .build());
        if (realMode() && config.services().compute().enabled()) {
            restartPersisted();
        }
    }

    @PreDestroy
    void shutdown() {
        cancelAllUserData();
        if (ownedLifecycle != null) {
            ownedLifecycle.shutdownNow();
        }
        if (realMode()) {
            for (StoredInstance instance : TenancyAwareStorageBackend.scanAll(instances)) {
                if (!GONE.contains(instance.getLifecycleState()) && instance.getDockerName() != null) {
                    try {
                        manager.stop(instance);
                    } catch (RuntimeException e) {
                        LOG.warnv("Could not stop compute instance {0}: {1}", instance.getId(), e.getMessage());
                    }
                }
            }
        }
    }

    /**
     * Removes every instance container, boot volume image, block volume's Docker volume and custom
     * image's Docker image, then forgets every instance, attachment, volume and image.
     */
    @Override
    public synchronized void clear() {
        cancelAllUserData();
        if (realMode()) {
            for (StoredInstance instance : TenancyAwareStorageBackend.scanAll(instances)) {
                try {
                    manager.remove(instance);
                } catch (RuntimeException e) {
                    LOG.warnv("Could not remove compute instance {0}: {1}", instance.getId(), e.getMessage());
                }
            }
            for (StoredBootVolume bootVolume : TenancyAwareStorageBackend.scanAll(bootVolumes)) {
                try {
                    manager.removeBootVolume(bootVolume.id());
                } catch (RuntimeException e) {
                    LOG.warnv("Could not remove the image of boot volume {0}: {1}", bootVolume.id(), e.getMessage());
                }
            }
            for (StoredVolume volume : TenancyAwareStorageBackend.scanAll(volumes)) {
                try {
                    manager.removeVolume(volume.getId());
                } catch (RuntimeException e) {
                    LOG.warnv("Could not remove the Docker volume of volume {0}: {1}", volume.getId(), e.getMessage());
                }
            }
            for (StoredImage image : TenancyAwareStorageBackend.scanAll(images)) {
                try {
                    manager.removeCustomImage(image.getId());
                } catch (RuntimeException e) {
                    LOG.warnv("Could not remove the Docker image of custom image {0}: {1}", image.getId(), e.getMessage());
                }
            }
        }
        instances.clear();
        vnicAttachments.clear();
        bootVolumes.clear();
        bootVolumeAttachments.clear();
        volumes.clear();
        replicas.clear();
        volumeAttachments.clear();
        images.clear();
    }

    @Override
    public List<String> resourcesIn(String tenancyId, String compartmentId) {
        List<String> live = new ArrayList<>();
        for (StoredInstance instance : TenancyAwareStorageBackend.scanTenancy(instances, tenancyId)) {
            if (compartmentId.equals(instance.getCompartmentId()) && !"TERMINATED".equals(instance.getLifecycleState())) {
                live.add("instance " + instance.getId());
            }
        }
        for (StoredBootVolume volume : TenancyAwareStorageBackend.scanTenancy(bootVolumes, tenancyId)) {
            if (compartmentId.equals(volume.compartmentId()) && !"TERMINATED".equals(volume.lifecycleState())) {
                live.add("boot volume " + volume.id());
            }
        }
        for (StoredVolume volume : TenancyAwareStorageBackend.scanTenancy(volumes, tenancyId)) {
            if (compartmentId.equals(volume.getCompartmentId()) && !"TERMINATED".equals(volume.getLifecycleState())) {
                live.add("volume " + volume.getId());
            }
        }
        for (StoredBlockVolumeReplica replica : TenancyAwareStorageBackend.scanTenancy(replicas, tenancyId)) {
            if (compartmentId.equals(replica.compartmentId()) && replica.isLive()) {
                live.add("block volume replica " + replica.id());
            }
        }
        for (StoredImage image : TenancyAwareStorageBackend.scanTenancy(images, tenancyId)) {
            if (compartmentId.equals(image.getCompartmentId()) && !"DELETED".equals(image.getLifecycleState())) {
                live.add("image " + image.getId());
            }
        }
        return live;
    }

    @Override
    public List<String> resourcesUsing(String networkId) {
        return NetworkUsage.using(instances.scan(k -> true), networkId, StoredInstance::getLifecycleState,
                i -> NetworkUsage.ids(i.getSubnetId(), i.getNsgIds()), i -> "instance " + i.getId()).toList();
    }

    boolean realMode() {
        return manager != null && !config.services().compute().mock();
    }

    // ── Launch ─────────────────────────────────────────────────────────────────

    public synchronized Changed launch(Map<String, Object> details) {
        Map<String, Object> d = details != null ? details : Map.of();
        String compartmentId = ComputeRequests.requireString(d, "compartmentId");
        String availabilityDomain = ComputeRequests.requireString(d, "availabilityDomain");
        if (!knownAvailabilityDomain.test(availabilityDomain)) {
            throw OciException.invalidParameter("Unknown availability domain: " + availabilityDomain);
        }
        String faultDomain = ComputeRequests.string(d, "faultDomain");
        if (faultDomain != null && !FAULT_DOMAINS.contains(faultDomain)) {
            throw OciException.invalidParameter("Invalid faultDomain: " + faultDomain);
        }
        String shapeName = ComputeRequests.requireString(d, "shape");
        ComputeCatalog.Shape shape = ComputeCatalog.shape(shapeName)
                .orElseThrow(() -> OciException.invalidParameter("Invalid shape: " + shapeName));
        Map<String, Object> shapeConfig = ComputeCatalog.shapeConfig(shape, ComputeRequests.map(d, "shapeConfig"));

        Map<String, Object> sourceRequest = ComputeRequests.map(d, "sourceDetails");
        String imageId = ComputeRequests.string(d, "imageId");
        Map<String, Object> sourceDetails = new LinkedHashMap<>();
        Long bootVolumeSize = null;
        Long bootVolumeVpus = null;
        StoredBootVolume sourceBootVolume = null;
        if (sourceRequest != null) {
            String sourceType = ComputeRequests.requireString(sourceRequest, "sourceType", "sourceDetails.sourceType");
            if ("bootVolume".equals(sourceType)) {
                sourceBootVolume = launchableBootVolume(sourceRequest, availabilityDomain);
                imageId = sourceBootVolume.imageId();
                sourceDetails.putAll(sourceRequest);
            } else if (!"image".equals(sourceType)) {
                throw OciException.invalidParameter("Invalid sourceDetails.sourceType: " + sourceType);
            } else {
                imageId = ComputeRequests.requireString(sourceRequest, "imageId", "sourceDetails.imageId");
                bootVolumeSize = ComputeRequests.longValue(sourceRequest, "bootVolumeSizeInGBs");
                bootVolumeVpus = ComputeRequests.longValue(sourceRequest, "bootVolumeVpusPerGB");
                sourceDetails.putAll(sourceRequest);
            }
        } else if (imageId == null) {
            throw OciException.missingParameter("Missing required parameter: sourceDetails");
        } else {
            sourceDetails.put("sourceType", "image");
            sourceDetails.put("imageId", imageId);
        }
        ComputeCatalog.Image image = launchableImage(imageId, sourceBootVolume != null);
        if (bootVolumeSize != null && (bootVolumeSize < 50 || bootVolumeSize > 32768)) {
            throw OciException.invalidParameter("sourceDetails.bootVolumeSizeInGBs must be between 50 and 32768: "
                    + bootVolumeSize);
        }

        Map<String, Object> vnic = ComputeRequests.map(d, "createVnicDetails");
        Map<String, Object> v = vnic != null ? vnic : Map.of();
        String subnetId = ComputeRequests.string(v, "subnetId");
        if (subnetId == null) {
            subnetId = ComputeRequests.string(d, "subnetId");
        }
        if (subnetId == null) {
            throw OciException.missingParameter("Missing required parameter: createVnicDetails.subnetId");
        }
        String hostnameLabel = ComputeRequests.string(v, "hostnameLabel");
        if (hostnameLabel == null) {
            hostnameLabel = ComputeRequests.string(d, "hostnameLabel");
        }
        List<String> nsgIds = NetworkReferences.ids(v.get("nsgIds"), "createVnicDetails.nsgIds");
        Map<String, String> metadata = ComputeRequests.stringMap(d, "metadata");
        Map<String, Object> extendedMetadata = ComputeRequests.map(d, "extendedMetadata");
        Map<String, String> freeformTags = ComputeRequests.stringMap(d, "freeformTags");
        Map<String, Map<String, Object>> definedTags = ComputeRequests.definedTags(d, "definedTags");
        Map<String, Object> securityAttributes = ComputeRequests.map(d, "securityAttributes");

        Instant now = clock.instant();
        String realm = ociContext.realm();
        String regionCode = ociContext.regionCode();
        StoredInstance instance = new StoredInstance();
        instance.setId(Ocids.generate("instance", realm, regionCode));
        instance.setTenancyId(ociContext.tenancyId());
        instance.setRegion(ociContext.region());
        instance.setCompartmentId(compartmentId);
        String displayName = ComputeRequests.string(d, "displayName");
        instance.setDisplayName(displayName != null ? displayName : "instance-" + NAME_STAMP.format(now));
        instance.setAvailabilityDomain(availabilityDomain);
        instance.setFaultDomain(faultDomain != null ? faultDomain : "FAULT-DOMAIN-1");
        instance.setShape(shape.name());
        instance.setImageId(imageId);
        instance.setTimeCreated(now.toString());
        instance.setTimeUpdated(now.toString());
        instance.setEtag(Etags.newEtag());
        instance.setSubnetId(subnetId);
        instance.setNsgIds(new ArrayList<>(nsgIds));
        instance.setMetadata(metadata != null ? metadata : new LinkedHashMap<>());
        instance.setExtendedMetadata(extendedMetadata != null ? new LinkedHashMap<>(extendedMetadata) : new LinkedHashMap<>());
        instance.setFreeformTags(freeformTags != null ? freeformTags : new LinkedHashMap<>());
        instance.setDefinedTags(definedTags != null ? definedTags : new LinkedHashMap<>());
        Map<String, Object> a = instance.getAttributes();
        a.put("securityAttributes", securityAttributes != null ? new LinkedHashMap<>(securityAttributes)
                : new LinkedHashMap<>());
        a.put("shapeConfig", shapeConfig);
        a.put("sourceDetails", sourceDetails);
        for (String block : ECHOED_BLOCKS) {
            Map<String, Object> value = ComputeRequests.map(d, block);
            if (value != null) {
                a.put(block, value);
            }
        }

        String requestedIp = ComputeRequests.string(v, "privateIp");
        instance.setVnicAddressFromWorkload(realMode() && requestedIp == null);
        Object assignPublicIp = v.get("assignPublicIp");
        Object skipCheck = v.get("skipSourceDestCheck");
        String vnicDisplayName = ComputeRequests.string(v, "displayName");
        Map<String, String> vnicFreeformTags = ComputeRequests.stringMap(v, "freeformTags");
        Map<String, Map<String, Object>> vnicDefinedTags = ComputeRequests.definedTags(v, "definedTags");
        List<LaunchVolumes.Entry> launchVolumes = LaunchVolumes.parse(d, instance.getId(), availabilityDomain,
                this::availableVolume, volumeAttachments.scan(k -> true));

        List<Runnable> undos = new ArrayList<>();
        String workRequestId;
        try {
            String vnicId = networkReferences.attachVnic(new NetworkReferences.VnicRequest(instance.getId(),
                    compartmentId, availabilityDomain, subnetId, vnicDisplayName, hostnameLabel, nsgIds,
                    skipCheck instanceof Boolean skip ? skip : null, requestedIp, !instance.isVnicAddressFromWorkload(),
                    Boolean.TRUE.equals(assignPublicIp), vnicFreeformTags, vnicDefinedTags));
            undos.add(() -> networkReferences.detachVnic(vnicId));
            instance.setVnicId(vnicId);
            instance.setPrivateIp(vnicPrivateIp.apply(vnicId));
            StoredVnicAttachment vnicAttachment = new StoredVnicAttachment(
                    Ocids.generate("vnicattachment", realm, regionCode), instance.getId(), compartmentId,
                    availabilityDomain, subnetId, vnicId, null, 0, "ATTACHED", now.toString());
            instance.setVnicAttachmentId(vnicAttachment.id());

            StoredBootVolume bootVolume = sourceBootVolume != null ? sourceBootVolume
                    : new StoredBootVolume(Ocids.generate("bootvolume", realm, regionCode),
                    compartmentId, availabilityDomain, instance.getDisplayName() + " (Boot Volume)", imageId,
                    bootVolumeSize != null ? bootVolumeSize : ComputeCatalog.DEFAULT_BOOT_VOLUME_GBS,
                    bootVolumeVpus != null ? bootVolumeVpus : 10L, "AVAILABLE", now.toString(),
                    new LinkedHashMap<>(), new LinkedHashMap<>());
            StoredBootVolumeAttachment bootAttachment = new StoredBootVolumeAttachment(
                    Ocids.generate("bootvolumeattachment", realm, regionCode), instance.getId(), bootVolume.id(),
                    compartmentId, availabilityDomain, "Remote boot attachment for instance", "ATTACHED",
                    now.toString(), now.toString());
            instance.setBootVolumeId(bootVolume.id());
            instance.setBootVolumeAttachmentId(bootAttachment.id());

            String attachmentState = realMode() ? "ATTACHING" : "ATTACHED";
            List<StoredVolumeAttachment> createdAttachments = new ArrayList<>(launchVolumes.size());
            for (LaunchVolumes.Entry entry : launchVolumes) {
                String volumeId;
                if (entry.createsVolume()) {
                    StoredVolume createdVolume = createVolume(
                            entry.createDetails().toCreateVolumeBody(compartmentId, availabilityDomain));
                    volumeId = createdVolume.getId();
                    undos.add(() -> volumes.delete(volumeId));
                } else {
                    volumeId = entry.volumeId();
                }
                createdAttachments.add(new StoredVolumeAttachment(
                        Ocids.generate("volumeattachment", realm, regionCode), instance.getId(), volumeId,
                        compartmentId, availabilityDomain, entry.attachmentType(), entry.device(),
                        entry.displayName(), entry.readOnly(), entry.shareable(),
                        entry.pvEncryptionInTransitEnabled(), entry.mountPath(), attachmentState,
                        now.toString(), null, entry.createsVolume()));
            }

            vnicAttachments.put(vnicAttachment.id(), vnicAttachment);
            undos.add(() -> vnicAttachments.delete(vnicAttachment.id()));
            if (sourceBootVolume == null) {
                bootVolumes.put(bootVolume.id(), bootVolume);
                undos.add(() -> bootVolumes.delete(bootVolume.id()));
            }
            bootVolumeAttachments.put(bootAttachment.id(), bootAttachment);
            undos.add(() -> bootVolumeAttachments.delete(bootAttachment.id()));
            for (StoredVolumeAttachment attachment : createdAttachments) {
                volumeAttachments.put(attachment.id(), attachment);
                undos.add(() -> volumeAttachments.delete(attachment.id()));
            }

            List<StoredWorkRequest.Resource> resources = List.of(resource("CREATED", instance.getId()));
            if (realMode()) {
                instance.setLifecycleState("PROVISIONING");
                workRequestId = workRequests.inProgress(WR_SERVICE, "LaunchInstance", compartmentId, resources);
                instance.setWorkRequestId(workRequestId);
            } else {
                instance.setLifecycleState("RUNNING");
                workRequestId = workRequests.succeeded(WR_SERVICE, "LaunchInstance", compartmentId, resources);
            }
            instances.put(instance.getId(), instance);
            undos.add(() -> instances.delete(instance.getId()));
        } catch (RuntimeException e) {
            throw undoAll(e, undos);
        }
        LOG.infov("launchInstance {0} ({1}) from {2}", instance.getDisplayName(), instance.getId(), image.displayName());
        events.begin(ComputeInstanceEvents.LAUNCH, instance);
        if (realMode()) {
            String launchWorkRequest = workRequestId;
            submit(instance, () -> runLaunch(instance.getId(), launchWorkRequest));
        } else {
            events.end(ComputeInstanceEvents.LAUNCH, instance);
        }
        return new Changed(instance, workRequestId);
    }

    // ── Read ───────────────────────────────────────────────────────────────────

    public synchronized StoredInstance get(String id) {
        purgeExpired();
        return instances.get(id).orElseThrow(() -> OciException.notAuthorizedOrNotFound(
                "Authorization failed or requested resource not found: instance " + id));
    }

    public synchronized List<StoredInstance> list(String compartmentId, String availabilityDomain, String displayName,
                                                  String lifecycleState, String sortBy, String sortOrder) {
        requireCompartment(compartmentId);
        purgeExpired();
        return instances.scan(k -> true).stream()
                .filter(i -> compartmentId.equals(i.getCompartmentId()))
                .filter(i -> availabilityDomain == null || availabilityDomain.equalsIgnoreCase(i.getAvailabilityDomain()))
                .filter(i -> displayName == null || displayName.equals(i.getDisplayName()))
                .filter(i -> lifecycleState == null || lifecycleState.equals(i.getLifecycleState()))
                .sorted(order(sortBy, sortOrder, StoredInstance::getDisplayName, StoredInstance::getTimeCreated))
                .toList();
    }

    public StoredVnicAttachment getVnicAttachment(String id) {
        return vnicAttachments.get(id).orElseThrow(() -> OciException.notAuthorizedOrNotFound(
                "Authorization failed or requested resource not found: vnic attachment " + id));
    }

    public List<StoredVnicAttachment> listVnicAttachments(String compartmentId, String availabilityDomain,
                                                          String instanceId, String vnicId) {
        requireCompartment(compartmentId);
        return vnicAttachments.scan(k -> true).stream()
                .filter(va -> compartmentId.equals(va.compartmentId()))
                .filter(va -> availabilityDomain == null || availabilityDomain.equalsIgnoreCase(va.availabilityDomain()))
                .filter(va -> instanceId == null || instanceId.equals(va.instanceId()))
                .filter(va -> vnicId == null || vnicId.equals(va.vnicId()))
                .sorted(Timestamps.<StoredVnicAttachment>byTime(StoredVnicAttachment::timeCreated)
                        .thenComparing(StoredVnicAttachment::id))
                .toList();
    }

    /**
     * AttachVnic: a secondary VNIC on {@code createVnicDetails.subnetId}, ATTACHED at once. Networking
     * gives it the requested private IP or the next free one of its subnet. The instance's container
     * is not connected to anything for it: no Docker network carries a secondary VNIC's address.
     * A VM has one physical NIC, so {@code nicIndex} is 0 (vnic_attachment.go), and the instance
     * holds at most its shape config's {@code maxVnicAttachments} (400 LimitExceeded, inferred).
     */
    public synchronized StoredVnicAttachment attachVnic(Map<String, Object> details) {
        Map<String, Object> d = details != null ? details : Map.of();
        Map<String, Object> vnic = ComputeRequests.map(d, "createVnicDetails");
        if (vnic == null) {
            throw OciException.missingParameter("Missing required parameter: createVnicDetails");
        }
        String instanceId = ComputeRequests.requireString(d, "instanceId");
        String subnetId = ComputeRequests.string(vnic, "subnetId");
        if (subnetId == null) {
            if (ComputeRequests.string(vnic, "vlanId") != null) {
                throw OciException.notImplemented("VNICs on a VLAN are not emulated by floci-oci");
            }
            throw OciException.missingParameter("Missing required parameter: createVnicDetails.subnetId");
        }
        Long nicIndex = ComputeRequests.longValue(d, "nicIndex");
        if (nicIndex != null && nicIndex != 0) {
            throw OciException.invalidParameter("Invalid nicIndex " + nicIndex + ": a virtual machine has one physical"
                    + " NIC, 0");
        }
        purgeExpired();
        StoredInstance instance = instances.get(instanceId)
                .orElseThrow(() -> OciException.relatedResourceNotAuthorizedOrNotFound(
                        "Authorization failed or requested resource not found: instance " + instanceId));
        if (!Set.of("RUNNING", "STOPPED").contains(instance.getLifecycleState())) {
            throw incorrectState(instance);
        }
        long live = vnicAttachmentsOf(instanceId).stream().filter(StoredVnicAttachment::isLive).count();
        Map<String, Object> shapeConfig = ComputeRequests.map(instance.getAttributes(), "shapeConfig");
        if (shapeConfig != null && shapeConfig.get("maxVnicAttachments") instanceof Number limit
                && live >= limit.longValue()) {
            throw OciException.limitExceeded("Instance " + instanceId + " already has " + live + " VNICs, the most its"
                    + " shape config allows");
        }
        List<String> nsgIds = NetworkReferences.ids(vnic.get("nsgIds"), "createVnicDetails.nsgIds");
        Object skipCheck = vnic.get("skipSourceDestCheck");
        String vnicId = networkReferences.attachVnic(new NetworkReferences.VnicRequest(instanceId,
                instance.getCompartmentId(), instance.getAvailabilityDomain(), subnetId,
                ComputeRequests.string(vnic, "displayName"), ComputeRequests.string(vnic, "hostnameLabel"), nsgIds,
                skipCheck instanceof Boolean skip ? skip : null, ComputeRequests.string(vnic, "privateIp"), true,
                Boolean.TRUE.equals(vnic.get("assignPublicIp")), ComputeRequests.stringMap(vnic, "freeformTags"),
                ComputeRequests.definedTags(vnic, "definedTags"), false));
        StoredVnicAttachment attachment = new StoredVnicAttachment(
                Ocids.generate("vnicattachment", ociContext.realm(), ociContext.regionCode()), instanceId,
                instance.getCompartmentId(), instance.getAvailabilityDomain(), subnetId, vnicId,
                ComputeRequests.string(d, "displayName"), 0, "ATTACHED", clock.instant().toString());
        vnicAttachments.put(attachment.id(), attachment);
        LOG.infov("attachVnic {0} to {1} on {2}", vnicId, instanceId, subnetId);
        events.vnicAttached(instance, subnetId);
        return attachment;
    }

    /**
     * DetachVnic: DETACHED at once, and the VNIC is deleted. The primary VNIC cannot be detached
     * (409 Conflict, inferred); detaching a DETACHED attachment changes nothing.
     */
    public synchronized void detachVnic(String id, String ifMatch) {
        StoredVnicAttachment attachment = getVnicAttachment(id);
        Etags.checkIfMatch(ifMatch, etagOf(attachment));
        if ("DETACHED".equals(attachment.lifecycleState())) {
            return;
        }
        boolean primary = instances.get(attachment.instanceId())
                .map(instance -> id.equals(instance.getVnicAttachmentId()))
                .orElse(false);
        if (primary) {
            throw OciException.conflict("VNIC attachment " + id + " is the primary VNIC of instance "
                    + attachment.instanceId() + ", which is detached only when the instance is terminated");
        }
        networkReferences.detachVnic(attachment.vnicId());
        vnicAttachments.put(id, attachment.withLifecycleState("DETACHED"));
        LOG.infov("detachVnic {0} from {1}", attachment.vnicId(), attachment.instanceId());
        instances.get(attachment.instanceId())
                .ifPresent(instance -> events.vnicDetached(instance, attachment.subnetId()));
    }

    /** The VNICs attached to the instance, the primary one first, for the metadata service's {@code vnics/}. */
    public synchronized List<String> attachedVnicIds(StoredInstance instance) {
        List<String> ids = new ArrayList<>();
        ids.add(instance.getVnicId());
        vnicAttachmentsOf(instance.getId()).stream()
                .filter(va -> va.isLive() && !va.id().equals(instance.getVnicAttachmentId()))
                .sorted(Timestamps.<StoredVnicAttachment>byTime(StoredVnicAttachment::timeCreated)
                        .thenComparing(StoredVnicAttachment::id))
                .forEach(va -> ids.add(va.vnicId()));
        return ids;
    }

    private List<StoredVnicAttachment> vnicAttachmentsOf(String instanceId) {
        return vnicAttachments.scan(k -> true).stream()
                .filter(va -> instanceId.equals(va.instanceId()))
                .toList();
    }

    public StoredBootVolumeAttachment getBootVolumeAttachment(String id) {
        return bootVolumeAttachments.get(id).orElseThrow(() -> OciException.notAuthorizedOrNotFound(
                "Authorization failed or requested resource not found: boot volume attachment " + id));
    }

    /** ListBootVolumeAttachments: {@code availabilityDomain} and {@code compartmentId} are both mandatory. */
    public List<StoredBootVolumeAttachment> listBootVolumeAttachments(String availabilityDomain, String compartmentId,
                                                                      String instanceId, String bootVolumeId) {
        if (availabilityDomain == null || availabilityDomain.isBlank()) {
            throw OciException.missingParameter("Missing required parameter: availabilityDomain");
        }
        requireCompartment(compartmentId);
        return bootVolumeAttachments.scan(k -> true).stream()
                .filter(ba -> compartmentId.equals(ba.compartmentId()))
                .filter(ba -> availabilityDomain.equalsIgnoreCase(ba.availabilityDomain()))
                .filter(ba -> instanceId == null || instanceId.equals(ba.instanceId()))
                .filter(ba -> bootVolumeId == null || bootVolumeId.equals(ba.bootVolumeId()))
                .sorted(Timestamps.<StoredBootVolumeAttachment>byTime(StoredBootVolumeAttachment::timeCreated)
                        .thenComparing(StoredBootVolumeAttachment::id))
                .toList();
    }

    public StoredBootVolume getBootVolume(String id) {
        return bootVolumes.get(id).orElseThrow(() -> OciException.notAuthorizedOrNotFound(
                "Authorization failed or requested resource not found: boot volume " + id));
    }

    /** A platform image or a custom one: what GetImage and ListImages answer. Exactly one is set. */
    public record CatalogImage(ComputeCatalog.Image platform, StoredImage custom) {
    }

    /** GetImage: a platform image, or a custom image in any state (a DELETED one stays readable). */
    public synchronized CatalogImage getImage(String id) {
        Optional<ComputeCatalog.Image> platform = ComputeCatalog.image(id, ociContext.realm(), ociContext.regionCode());
        if (platform.isPresent()) {
            return new CatalogImage(platform.get(), null);
        }
        return new CatalogImage(null, getCustomImage(id));
    }

    private StoredImage getCustomImage(String id) {
        return images.get(id).orElseThrow(() -> OciException.notAuthorizedOrNotFound(
                "Authorization failed or requested resource not found: image " + id));
    }

    /**
     * ListImages over the platform images and the custom images of {@code compartmentId}. An image
     * filter on a shape keeps every image when the shape is one floci-oci offers (each image runs on
     * each of them) and none otherwise. DELETED custom images are listed only when
     * {@code lifecycleState} asks for them (inferred).
     */
    public synchronized List<CatalogImage> listImages(String compartmentId, String displayName,
                                                      String operatingSystem, String operatingSystemVersion,
                                                      String shape, String lifecycleState, String sortBy,
                                                      String sortOrder) {
        requireCompartment(compartmentId);
        ComputeRequests.requireEnum(sortBy, Set.of("TIMECREATED", "DISPLAYNAME"), "sortBy");
        ComputeRequests.requireEnum(sortOrder, Set.of("ASC", "DESC"), "sortOrder");
        boolean byName = "DISPLAYNAME".equals(sortBy);
        Comparator<CatalogImage> comparator = byName
                ? Comparator.comparing(ComputeService::imageName, String.CASE_INSENSITIVE_ORDER)
                : Timestamps.<CatalogImage>byTime(ComputeService::imageTimeCreated)
                        .thenComparing(ComputeService::imageName);
        boolean descending = sortOrder == null ? !byName : "DESC".equals(sortOrder);
        List<CatalogImage> all = new ArrayList<>();
        for (ComputeCatalog.Image platform : ComputeCatalog.IMAGES) {
            all.add(new CatalogImage(platform, null));
        }
        for (StoredImage custom : images.scan(k -> true)) {
            if (compartmentId.equals(custom.getCompartmentId())
                    && (!"DELETED".equals(custom.getLifecycleState()) || "DELETED".equals(lifecycleState))) {
                all.add(new CatalogImage(null, custom));
            }
        }
        return all.stream()
                .filter(i -> displayName == null || displayName.equals(imageName(i)))
                .filter(i -> operatingSystem == null || operatingSystem.equals(i.platform() != null
                        ? i.platform().operatingSystem() : i.custom().getOperatingSystem()))
                .filter(i -> operatingSystemVersion == null || operatingSystemVersion.equals(i.platform() != null
                        ? i.platform().operatingSystemVersion() : i.custom().getOperatingSystemVersion()))
                .filter(i -> shape == null || ComputeCatalog.shape(shape).isPresent())
                .filter(i -> lifecycleState == null || lifecycleState.equals(i.platform() != null
                        ? "AVAILABLE" : i.custom().getLifecycleState()))
                .sorted(descending ? comparator.reversed() : comparator)
                .toList();
    }

    private static String imageName(CatalogImage image) {
        return image.platform() != null ? image.platform().displayName()
                : Objects.toString(image.custom().getDisplayName(), "");
    }

    private static String imageTimeCreated(CatalogImage image) {
        return image.platform() != null ? image.platform().timeCreated() : image.custom().getTimeCreated();
    }

    public synchronized List<ComputeCatalog.Shape> listShapes(String compartmentId, String imageId, String shape) {
        requireCompartment(compartmentId);
        if (imageId != null && ComputeCatalog.image(imageId, ociContext.realm(), ociContext.regionCode()).isEmpty()
                && images.get(imageId).filter(i -> !"DELETED".equals(i.getLifecycleState())).isEmpty()) {
            return List.of();
        }
        return ComputeCatalog.SHAPES.stream().filter(s -> shape == null || shape.equals(s.name())).toList();
    }

    /**
     * The platform image an instance of {@code imageId} runs: the image itself, or the platform image
     * at the root of a custom image's lineage. A launch needs an AVAILABLE custom image; a launch from
     * a boot volume takes the custom image its boot volume came from in any state, since the boot
     * volume, not the image, holds its files.
     */
    private ComputeCatalog.Image launchableImage(String imageId, boolean fromBootVolume) {
        Optional<ComputeCatalog.Image> platform = ComputeCatalog.image(imageId, ociContext.realm(),
                ociContext.regionCode());
        if (platform.isPresent()) {
            return platform.get();
        }
        return images.get(imageId)
                .filter(i -> fromBootVolume || "AVAILABLE".equals(i.getLifecycleState()))
                .flatMap(i -> ComputeCatalog.image(i.getPlatformImageId(), ociContext.realm(), ociContext.regionCode()))
                .orElseThrow(() -> OciException.relatedResourceNotAuthorizedOrNotFound(
                        "Authorization failed or requested resource not found: image " + imageId));
    }

    /** The platform image behind {@code imageId}, a platform or a custom image. */
    private synchronized Optional<ComputeCatalog.Image> platformImageOf(String imageId) {
        Optional<ComputeCatalog.Image> platform = ComputeCatalog.image(imageId, ociContext.realm(),
                ociContext.regionCode());
        if (platform.isPresent()) {
            return platform;
        }
        return images.get(imageId)
                .flatMap(i -> ComputeCatalog.image(i.getPlatformImageId(), ociContext.realm(), ociContext.regionCode()));
    }

    private synchronized boolean isCustomImage(String imageId) {
        return imageId != null && images.get(imageId).isPresent();
    }

    // ── Custom images ──────────────────────────────────────────────────────────

    private static final Set<String> IMAGE_LAUNCH_MODES = Set.of("NATIVE", "EMULATED", "PARAVIRTUALIZED", "CUSTOM");

    /** What CreateImage returns: the image and its work request. */
    public record ImageChange(StoredImage image, String workRequestId) {
    }

    /**
     * CreateImage from {@code instanceId}, a RUNNING or STOPPED instance, in {@code compartmentId}.
     * In real mode the image is PROVISIONING while the instance's filesystem is committed to a Docker
     * image, on the instance's own queue so it never races a volume change, then AVAILABLE; the
     * instance keeps running, where OCI stops it while the image is taken. An image the commit fails
     * for is DELETED with its work request FAILED (OCI has no FAILED image state; inferred). Mock mode
     * makes it AVAILABLE at once. Importing from Object Storage ({@code imageSourceDetails}) is not
     * emulated.
     */
    public synchronized ImageChange createImage(Map<String, Object> details) {
        Map<String, Object> d = details != null ? details : Map.of();
        String compartmentId = ComputeRequests.requireString(d, "compartmentId");
        if (d.get("imageSourceDetails") != null) {
            throw OciException.notImplemented("Importing an image from Object Storage is not emulated by floci-oci");
        }
        String instanceId = ComputeRequests.requireString(d, "instanceId");
        String launchMode = ComputeRequests.string(d, "launchMode");
        if (launchMode != null && !IMAGE_LAUNCH_MODES.contains(launchMode)) {
            throw OciException.invalidParameter("Invalid launchMode: " + launchMode);
        }
        purgeExpired();
        StoredInstance instance = instances.get(instanceId)
                .orElseThrow(() -> OciException.relatedResourceNotAuthorizedOrNotFound(
                        "Authorization failed or requested resource not found: instance " + instanceId));
        if (!Set.of("RUNNING", "STOPPED").contains(instance.getLifecycleState())) {
            throw incorrectState(instance);
        }
        ComputeCatalog.Image platform = platformImageOf(instance.getImageId())
                .orElseThrow(() -> new IllegalStateException("Unknown image " + instance.getImageId()));
        Map<String, String> freeformTags = ComputeRequests.stringMap(d, "freeformTags");
        Map<String, Map<String, Object>> definedTags = ComputeRequests.definedTags(d, "definedTags");
        Instant now = clock.instant();
        StoredImage image = new StoredImage();
        image.setId(Ocids.generate("image", ociContext.realm(), ociContext.regionCode()));
        image.setTenancyId(ociContext.tenancyId());
        image.setRegion(ociContext.region());
        image.setCompartmentId(compartmentId);
        String displayName = ComputeRequests.string(d, "displayName");
        image.setDisplayName(displayName != null ? displayName : "image-" + NAME_STAMP.format(now));
        image.setOperatingSystem(platform.operatingSystem());
        image.setOperatingSystemVersion(platform.operatingSystemVersion());
        image.setBaseImageId(instance.getImageId());
        image.setPlatformImageId(platform.id(ociContext.realm(), ociContext.regionCode()));
        image.setInstanceId(instanceId);
        image.setLaunchMode(launchMode != null ? launchMode : "PARAVIRTUALIZED");
        image.setSizeInMBs(platform.sizeInMBs());
        image.setTimeCreated(now.toString());
        image.setEtag(Etags.newEtag());
        image.setFreeformTags(freeformTags != null ? freeformTags : new LinkedHashMap<>());
        image.setDefinedTags(definedTags != null ? definedTags : new LinkedHashMap<>());
        List<StoredWorkRequest.Resource> resources = List.of(imageResource("CREATED", image.getId()));
        String workRequestId;
        if (realMode()) {
            image.setLifecycleState("PROVISIONING");
            workRequestId = workRequests.inProgress(WR_SERVICE, "CreateImage", compartmentId, resources);
            image.setWorkRequestId(workRequestId);
        } else {
            image.setLifecycleState("AVAILABLE");
            workRequestId = workRequests.succeeded(WR_SERVICE, "CreateImage", compartmentId, resources);
        }
        images.put(image.getId(), image);
        LOG.infov("createImage {0} ({1}) from instance {2}", image.getDisplayName(), image.getId(), instanceId);
        imageEvents.createBegin(image);
        if (realMode()) {
            submit(instance, () -> runCreateImage(image.getId(), instanceId));
        } else {
            imageEvents.createEnd(image);
        }
        return new ImageChange(image, workRequestId);
    }

    private void runCreateImage(String imageId, String instanceId) {
        StoredInstance current = snapshot(instanceId);
        RuntimeException failure = null;
        if (current == null || GONE.contains(current.getLifecycleState())) {
            failure = new IllegalStateException("Instance " + instanceId + " was terminated before the image was taken");
        } else {
            try {
                manager.commitImage(current, imageId);
            } catch (RuntimeException e) {
                LOG.warnv("Could not take image {0} from compute instance {1}: {2}", imageId, instanceId, e.getMessage());
                failure = e;
            }
        }
        synchronized (this) {
            StoredImage image = images.get(imageId).orElse(null);
            if (image == null || !"PROVISIONING".equals(image.getLifecycleState())) {
                if (failure == null) {
                    removeCustomImageLater(imageId);
                }
                return;
            }
            String workRequestId = image.getWorkRequestId();
            image.setWorkRequestId(null);
            image.setEtag(Etags.newEtag());
            if (failure == null) {
                image.setLifecycleState("AVAILABLE");
                workRequests.finish(image.getTenancyId(), image.getRegion(), workRequestId, "SUCCEEDED");
            } else {
                image.setLifecycleState("DELETED");
                image.setTimeDeleted(clock.instant().toString());
                workRequests.finish(image.getTenancyId(), image.getRegion(), workRequestId, "FAILED",
                        List.of(new StoredWorkRequest.ErrorEntry("InternalServerError",
                                Objects.toString(failure.getMessage(), failure.getClass().getSimpleName()))));
            }
            images.put(imageId, image);
            if (failure == null) {
                imageEvents.createEnd(image);
            }
        }
    }

    /** UpdateImageDetails: the name, the operating system and its version, and the tags. */
    public synchronized StoredImage updateImage(String id, Map<String, Object> details, String ifMatch) {
        StoredImage image = ownImage(id);
        Etags.checkIfMatch(ifMatch, image.getEtag());
        if ("DELETED".equals(image.getLifecycleState())) {
            throw OciException.incorrectState("Image " + id + " is DELETED");
        }
        Map<String, Object> d = details != null ? details : Map.of();
        String displayName = ComputeRequests.string(d, "displayName");
        String operatingSystem = ComputeRequests.string(d, "operatingSystem");
        String operatingSystemVersion = ComputeRequests.string(d, "operatingSystemVersion");
        Map<String, String> freeformTags = ComputeRequests.stringMap(d, "freeformTags");
        Map<String, Map<String, Object>> definedTags = ComputeRequests.definedTags(d, "definedTags");
        if (displayName != null) {
            image.setDisplayName(displayName);
        }
        if (operatingSystem != null) {
            image.setOperatingSystem(operatingSystem);
        }
        if (operatingSystemVersion != null) {
            image.setOperatingSystemVersion(operatingSystemVersion);
        }
        if (freeformTags != null) {
            image.setFreeformTags(freeformTags);
        }
        if (definedTags != null) {
            image.setDefinedTags(definedTags);
        }
        image.setEtag(Etags.newEtag());
        images.put(id, image);
        imageEvents.updated(image);
        return image;
    }

    /**
     * DeleteImage: DELETED at once, and in real mode its Docker image is removed. Instances launched
     * from it keep their files: each started from its own copy, its boot volume's image. An image
     * still PROVISIONING, or one an accepted launch has not copied yet (the instance is still
     * PROVISIONING), is 409 IncorrectState (inferred); deleting a DELETED one changes nothing.
     */
    public synchronized void deleteImage(String id, String ifMatch) {
        StoredImage image = ownImage(id);
        Etags.checkIfMatch(ifMatch, image.getEtag());
        if ("DELETED".equals(image.getLifecycleState())) {
            return;
        }
        if ("PROVISIONING".equals(image.getLifecycleState())) {
            throw OciException.incorrectState("Image " + id + " is PROVISIONING");
        }
        Optional<StoredInstance> launching = instances.scan(k -> true).stream()
                .filter(i -> id.equals(i.getImageId()) && "PROVISIONING".equals(i.getLifecycleState())
                        && !launchedFromBootVolume(i))
                .findFirst();
        if (launching.isPresent()) {
            throw OciException.incorrectState("Image " + id + " is still being copied to instance "
                    + launching.get().getId() + ", which is PROVISIONING");
        }
        image.setLifecycleState("DELETED");
        image.setTimeDeleted(clock.instant().toString());
        image.setEtag(Etags.newEtag());
        images.put(id, image);
        LOG.infov("deleteImage {0}", id);
        imageEvents.deleted(image);
        removeCustomImageLater(id);
    }

    /** ChangeImageCompartment: synchronous (change_image_compartment_request_response.go has no work request). */
    public synchronized StoredImage changeImageCompartment(String id, String compartmentId, String ifMatch) {
        if (compartmentId == null || compartmentId.isBlank()) {
            throw OciException.missingParameter("Missing required parameter: compartmentId");
        }
        StoredImage image = ownImage(id);
        Etags.checkIfMatch(ifMatch, image.getEtag());
        if ("DELETED".equals(image.getLifecycleState())) {
            throw OciException.incorrectState("Image " + id + " is DELETED");
        }
        image.setCompartmentId(compartmentId);
        image.setEtag(Etags.newEtag());
        images.put(id, image);
        imageEvents.moved(image);
        return image;
    }

    /**
     * A custom image this tenancy owns. A platform image belongs to Oracle, so changing or deleting one
     * is 404 NotAuthorizedOrNotFound, the answer OCI gives a resource the caller may not act on
     * (inferred).
     */
    private StoredImage ownImage(String id) {
        return images.get(id).orElseThrow(() -> OciException.notAuthorizedOrNotFound(
                "Authorization failed or requested resource not found: image " + id));
    }

    private void removeCustomImageLater(String imageId) {
        if (!realMode()) {
            return;
        }
        lifecycle.execute(imageId, () -> {
            try {
                manager.removeCustomImage(imageId);
            } catch (RuntimeException e) {
                LOG.warnv("Could not remove the Docker image of custom image {0}: {1}", imageId, e.getMessage());
            }
        });
    }

    private static StoredWorkRequest.Resource imageResource(String actionType, String id) {
        return WorkRequestService.resource("image", actionType, id, API_PREFIX + "/images/" + id);
    }

    // ── Update ─────────────────────────────────────────────────────────────────

    /**
     * UpdateInstanceDetails: names, tags, metadata, the shape and its config, the fault domain and
     * the echoed option blocks. In real mode a shape change also sets the container's memory and CPU
     * limits in place, without the reboot OCI performs; its work request stays IN_PROGRESS until
     * Docker has applied them, and when Docker refuses, it is FAILED and the instance takes its old
     * shape back.
     */
    public synchronized Changed update(String id, Map<String, Object> details, String ifMatch) {
        StoredInstance instance = get(id);
        Etags.checkIfMatch(ifMatch, instance.getEtag());
        if (GONE.contains(instance.getLifecycleState())) {
            throw incorrectState(instance);
        }
        Map<String, Object> d = details != null ? details : Map.of();
        String displayName = ComputeRequests.string(d, "displayName");
        Map<String, String> freeformTags = ComputeRequests.stringMap(d, "freeformTags");
        Map<String, Map<String, Object>> definedTags = ComputeRequests.definedTags(d, "definedTags");
        Map<String, Object> securityAttributes = ComputeRequests.map(d, "securityAttributes");
        Map<String, String> metadata = ComputeRequests.stringMap(d, "metadata");
        Map<String, Object> extendedMetadata = ComputeRequests.map(d, "extendedMetadata");
        if (metadata != null) {
            for (String key : LAUNCH_ONLY_METADATA) {
                if (!Objects.equals(instance.getMetadata().get(key), metadata.get(key))) {
                    throw OciException.invalidParameter("The metadata field " + key
                            + " cannot be changed, removed or added after the instance has launched");
                }
            }
        }
        String faultDomain = ComputeRequests.string(d, "faultDomain");
        if (faultDomain != null && !FAULT_DOMAINS.contains(faultDomain)) {
            throw OciException.invalidParameter("Invalid faultDomain: " + faultDomain);
        }
        String shapeName = ComputeRequests.string(d, "shape");
        Map<String, Object> shapeConfigRequest = ComputeRequests.map(d, "shapeConfig");
        Map<String, Object> shapeConfig = null;
        ComputeCatalog.Shape shape = null;
        if (shapeName != null || shapeConfigRequest != null) {
            String target = shapeName != null ? shapeName : instance.getShape();
            shape = ComputeCatalog.shape(target)
                    .orElseThrow(() -> OciException.invalidParameter("Invalid shape: " + target));
            shapeConfig = ComputeCatalog.shapeConfig(shape, shapeConfigRequest);
        }
        Map<String, Map<String, Object>> blocks = new LinkedHashMap<>();
        for (String block : ECHOED_BLOCKS) {
            Map<String, Object> value = ComputeRequests.map(d, block);
            if (value != null) {
                Map<String, Object> current = ComputeRequests.map(instance.getAttributes(), block);
                Map<String, Object> merged = new LinkedHashMap<>(current != null ? current : Map.of());
                merged.putAll(value);
                blocks.put(block, merged);
            }
        }
        // Everything is validated: nothing below can refuse the request halfway through.
        String previousShape = instance.getShape();
        Map<String, Object> previousShapeConfig = ComputeRequests.map(instance.getAttributes(), "shapeConfig");
        if (displayName != null) {
            instance.setDisplayName(displayName);
        }
        if (freeformTags != null) {
            instance.setFreeformTags(freeformTags);
        }
        if (definedTags != null) {
            instance.setDefinedTags(definedTags);
        }
        if (securityAttributes != null) {
            instance.getAttributes().put("securityAttributes", new LinkedHashMap<>(securityAttributes));
        }
        if (metadata != null) {
            instance.setMetadata(metadata);
        }
        if (extendedMetadata != null) {
            instance.setExtendedMetadata(new LinkedHashMap<>(extendedMetadata));
        }
        if (faultDomain != null) {
            instance.setFaultDomain(faultDomain);
        }
        if (shape != null) {
            instance.setShape(shape.name());
            instance.getAttributes().put("shapeConfig", shapeConfig);
        }
        instance.getAttributes().putAll(blocks);
        touch(instance);
        List<StoredWorkRequest.Resource> resources = List.of(resource("UPDATED", id));
        if (shape != null && realMode()) {
            String workRequestId = workRequests.inProgress(WR_SERVICE, "UpdateInstance", instance.getCompartmentId(),
                    resources);
            long generation = queueResize(instance, workRequestId, previousShape, previousShapeConfig,
                    !SHAPE_FIELDS.containsAll(d.keySet()));
            submit(instance, () -> runResize(id, generation));
            return new Changed(instance, workRequestId);
        }
        events.updated(instance);
        String workRequestId = workRequests.succeeded(WR_SERVICE, "UpdateInstance", instance.getCompartmentId(),
                resources);
        return new Changed(instance, workRequestId);
    }

    /** Attributes floci-oci keeps on an instance for its resizes; none of them is on the wire. */
    static final String PENDING_RESIZES = "pendingResizes";
    static final String APPLIED_SHAPE = "appliedShape";
    static final String APPLIED_SHAPE_CONFIG = "appliedShapeConfig";
    static final String RESIZE_GENERATION = "resizeGeneration";
    private static final String UPDATES_MORE = "updatesMore";
    private static final Set<String> SHAPE_FIELDS = Set.of("shape", "shapeConfig");

    /**
     * Records a shape change waiting for its resize on the stored instance, so a restart of
     * floci-oci can carry it out: its work request, its generation (one more than the instance's
     * last) and the shape it asks for. The first one also records the shape the container has,
     * {@code appliedShape}, which a refused resize falls back to.
     *
     * @param updatesMore whether the request also changes something that a refused resize leaves changed
     */
    private long queueResize(StoredInstance instance, String workRequestId, String previousShape,
                             Map<String, Object> previousShapeConfig, boolean updatesMore) {
        Map<String, Object> a = instance.getAttributes();
        a.putIfAbsent(APPLIED_SHAPE, previousShape);
        a.putIfAbsent(APPLIED_SHAPE_CONFIG, previousShapeConfig);
        long generation = (a.get(RESIZE_GENERATION) instanceof Number last ? last.longValue() : 0) + 1;
        a.put(RESIZE_GENERATION, generation);
        Map<String, Object> pending = new LinkedHashMap<>();
        pending.put("workRequestId", workRequestId);
        pending.put("generation", generation);
        pending.put("shape", instance.getShape());
        pending.put("shapeConfig", a.get("shapeConfig"));
        pending.put(UPDATES_MORE, updatesMore);
        List<Map<String, Object>> queued = pendingResizes(instance);
        queued.add(pending);
        a.put(PENDING_RESIZES, queued);
        instances.put(instance.getId(), instance);
        return generation;
    }

    /**
     * Gives the instance's container the limits of the shape change of {@code generation}, then
     * closes its work request. A container that is gone, or not created yet, takes them when it is
     * created. The record follows the latest shape change only: when that one succeeds the instance
     * has the shape it asked for, and when Docker refuses it the instance goes back to the shape its
     * container last took ({@code appliedShape}). An earlier change, overtaken by a later one, only
     * closes its work request.
     *
     * <p>The pending entry on the stored instance outlives its work request: the work request is
     * finished first and the entry removed after, so a restart of floci-oci in between finds the
     * entry again. A rerun whose work request is already finished does not call Docker again; it
     * settles the record by the recorded outcome and removes the entry.
     */
    private void runResize(String id, long generation) {
        StoredInstance current;
        Map<String, Object> pending;
        synchronized (this) {
            current = instances.get(id).orElse(null);
            pending = current == null ? null : pendingResizes(current).stream()
                    .filter(p -> generationOf(p) == generation).findFirst().orElse(null);
        }
        if (pending == null) {
            return;
        }
        String workRequestId = String.valueOf(pending.get("workRequestId"));
        Map<String, Object> requested = ComputeRequests.map(pending, "shapeConfig");
        String recorded = finishedStatus(workRequestId);
        RuntimeException failure = null;
        if (recorded == null) {
            if (GONE.contains(current.getLifecycleState())) {
                failure = new IllegalStateException("The instance was terminated before its new shape was applied");
            } else {
                try {
                    manager.resize(current, requested != null ? requested : Map.of());
                } catch (RuntimeException e) {
                    LOG.warnv("Could not apply the new shape of compute instance {0} to its container: {1}", id,
                            e.getMessage());
                    failure = e;
                }
            }
        }
        boolean succeeded = recorded == null ? failure == null : "SUCCEEDED".equals(recorded);
        synchronized (this) {
            if (recorded == null) {
                if (succeeded) {
                    workRequests.finish(current.getTenancyId(), current.getRegion(), workRequestId, "SUCCEEDED");
                } else {
                    String message = "The new shape could not be applied: "
                            + Objects.toString(failure.getMessage(), failure.getClass().getSimpleName());
                    workRequests.finish(current.getTenancyId(), current.getRegion(), workRequestId, "FAILED",
                            List.of(new StoredWorkRequest.ErrorEntry("InternalServerError", message)));
                }
            }
            instances.get(id).ifPresent(instance -> settleResize(instance, generation, pending, succeeded));
        }
    }

    /**
     * The terminal status of a resize's work request, or null while it is open. A work request that
     * is gone (a state reset) counts as FAILED, so its entry is dropped without calling Docker.
     */
    private String finishedStatus(String workRequestId) {
        try {
            StoredWorkRequest wr = workRequests.get(WR_SERVICE, workRequestId);
            return wr.getTimeFinished() != null ? wr.getStatus() : null;
        } catch (OciException e) {
            LOG.debugv("Work request {0} of a pending resize is gone: {1}", workRequestId, e.getMessage());
            return "FAILED";
        }
    }

    /**
     * Applies a finished resize to the record and removes its pending entry, in one write. The event of
     * the update follows: a refused resize has one only when the update changed something else too.
     */
    private void settleResize(StoredInstance instance, long generation, Map<String, Object> pending,
                              boolean succeeded) {
        Map<String, Object> a = instance.getAttributes();
        Map<String, Object> requested = ComputeRequests.map(pending, "shapeConfig");
        List<Map<String, Object>> queued = pendingResizes(instance);
        queued.removeIf(p -> generationOf(p) == generation);
        a.put(PENDING_RESIZES, queued);
        boolean latest = a.get(RESIZE_GENERATION) instanceof Number last && last.longValue() == generation;
        if (succeeded) {
            a.put(APPLIED_SHAPE, pending.get("shape"));
            a.put(APPLIED_SHAPE_CONFIG, requested);
        }
        String shape = String.valueOf(succeeded ? pending.get("shape") : a.get(APPLIED_SHAPE));
        Object shapeConfig = succeeded ? requested : a.get(APPLIED_SHAPE_CONFIG);
        if (latest && !GONE.contains(instance.getLifecycleState())
                && (!shape.equals(instance.getShape()) || !Objects.equals(shapeConfig, a.get("shapeConfig")))) {
            instance.setShape(shape);
            a.put("shapeConfig", shapeConfig);
            touch(instance);
        } else {
            instances.put(instance.getId(), instance);
        }
        if (!GONE.contains(instance.getLifecycleState())
                && (succeeded || Boolean.TRUE.equals(pending.get(UPDATES_MORE)))) {
            events.updated(instance);
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> pendingResizes(StoredInstance instance) {
        List<Map<String, Object>> queued = new ArrayList<>();
        if (instance.getAttributes().get(PENDING_RESIZES) instanceof List<?> list) {
            for (Object entry : list) {
                if (entry instanceof Map<?, ?> map) {
                    queued.add((Map<String, Object>) map);
                }
            }
        }
        return queued;
    }

    private static long generationOf(Map<String, Object> pending) {
        return pending.get("generation") instanceof Number generation ? generation.longValue() : -1;
    }

    // ── Compartment ────────────────────────────────────────────────────────────

    /**
     * ChangeInstanceCompartment. The instance moves with its VNIC, boot volume and volume
     * attachments, whose compartment is the instance's (the Terraform provider finds the primary VNIC
     * by listing attachments in the instance's compartment); its VNICs, boot volume and volumes stay
     * where they are, as Oracle's documentation for moving instances says. The work request is
     * SUCCEEDED at once.
     */
    public synchronized Changed changeCompartment(String id, String compartmentId, String ifMatch) {
        if (compartmentId == null || compartmentId.isBlank()) {
            throw OciException.missingParameter("Missing required parameter: compartmentId");
        }
        StoredInstance instance = get(id);
        Etags.checkIfMatch(ifMatch, instance.getEtag());
        if (GONE.contains(instance.getLifecycleState())) {
            throw incorrectState(instance);
        }
        String now = clock.instant().toString();
        events.begin(ComputeInstanceEvents.CHANGE_COMPARTMENT, instance);
        instance.setCompartmentId(compartmentId);
        for (StoredVnicAttachment attachment : vnicAttachmentsOf(id)) {
            vnicAttachments.put(attachment.id(), attachment.withCompartmentId(compartmentId));
        }
        bootVolumeAttachments.get(instance.getBootVolumeAttachmentId())
                .ifPresent(ba -> bootVolumeAttachments.put(ba.id(), ba.withCompartmentId(compartmentId, now)));
        for (StoredVolumeAttachment attachment : attachmentsOf(id)) {
            volumeAttachments.put(attachment.id(), attachment.withCompartmentId(compartmentId));
        }
        touch(instance);
        LOG.infov("changeInstanceCompartment {0} to {1}", id, compartmentId);
        events.end(ComputeInstanceEvents.CHANGE_COMPARTMENT, instance);
        String workRequestId = workRequests.succeeded(WR_SERVICE, "ChangeInstanceCompartment", compartmentId,
                List.of(resource("UPDATED", id)));
        return new Changed(instance, workRequestId);
    }

    // ── Actions ────────────────────────────────────────────────────────────────

    /**
     * InstanceAction. START, STOP and SOFTSTOP on an instance already in (or moving to) the asked
     * state change nothing (inferred). An action on a TERMINATING or TERMINATED instance, or a
     * power action while another one is still running, is 409 IncorrectState.
     */
    public synchronized StoredInstance action(String id, String action, String ifMatch) {
        if (action == null || action.isBlank()) {
            throw OciException.missingParameter("Missing required parameter: action");
        }
        if (!ACTIONS.contains(action)) {
            throw OciException.invalidParameter("Invalid action: " + action);
        }
        StoredInstance instance = get(id);
        Etags.checkIfMatch(ifMatch, instance.getEtag());
        String state = instance.getLifecycleState();
        if (GONE.contains(state)) {
            throw incorrectState(instance);
        }
        switch (action) {
            case "START" -> {
                if (Set.of("RUNNING", "STARTING").contains(state)) {
                    return instance;
                }
                requireState(instance, "STOPPED");
                if (!realMode()) {
                    return actAtOnce(instance, action, "RUNNING");
                }
                beginAction(instance, action, "STARTING");
                submit(instance, () -> {
                    runPower(id, "STARTING", "RUNNING", this::startOrResume);
                    startUserDataAgain(id);
                });
            }
            case "STOP", "SOFTSTOP" -> {
                if (Set.of("STOPPED", "STOPPING").contains(state)) {
                    return instance;
                }
                requireState(instance, "RUNNING");
                if (!realMode()) {
                    return actAtOnce(instance, action, "STOPPED");
                }
                beginAction(instance, action, "STOPPING");
                cancelUserData(id);
                submit(instance, () -> runPower(id, "STOPPING", "STOPPED", this::stopContainer));
            }
            case "RESET", "SOFTRESET" -> {
                requireState(instance, "RUNNING");
                if (!realMode()) {
                    return actAtOnce(instance, action, "RUNNING");
                }
                beginAction(instance, action, "STARTING");
                cancelUserData(id);
                submit(instance, () -> {
                    runPower(id, "STARTING", "RUNNING", this::resetContainer);
                    startUserDataAgain(id);
                });
            }
            default -> throw OciException.notImplemented("Instance action " + action + " is not emulated by floci-oci");
        }
        return instance;
    }

    /** The InstanceAction an instance is carrying out, kept in its attributes and never on the wire. */
    static final String PENDING_ACTION = "pendingAction";

    /** Records {@code action} on the instance, so its end event also follows a restart of floci-oci. */
    private void beginAction(StoredInstance instance, String action, String state) {
        instance.getAttributes().put(PENDING_ACTION, action);
        transition(instance, state);
        events.actionBegin(action, instance);
    }

    private StoredInstance actAtOnce(StoredInstance instance, String action, String state) {
        events.actionBegin(action, instance);
        transition(instance, state);
        events.actionEnd(action, instance);
        return instance;
    }

    // ── Terminate ──────────────────────────────────────────────────────────────

    /**
     * TerminateInstance: TERMINATING, then TERMINATED once the container is gone. The VNIC is
     * deleted and the boot volume terminated unless {@code preserveBootVolume}, in which case it
     * stays AVAILABLE. When Docker refuses to remove the container the instance stays TERMINATING
     * with the error in {@code lifecycleDetails}, keeps its VNIC and port, and its work request
     * FAILED; terminating it again retries. Terminating an instance that is already terminated, or
     * whose termination is still running, changes nothing (inferred).
     */
    public synchronized String terminate(String id, String ifMatch, Boolean preserveBootVolume) {
        return terminate(id, ifMatch, preserveBootVolume, null);
    }

    public synchronized String terminate(String id, String ifMatch, Boolean preserveBootVolume,
                                         Boolean preserveDataVolumesCreatedAtLaunch) {
        StoredInstance instance = get(id);
        Etags.checkIfMatch(ifMatch, instance.getEtag());
        List<StoredWorkRequest.Resource> resources = List.of(resource("DELETED", id));
        boolean retry = "TERMINATING".equals(instance.getLifecycleState()) && instance.getWorkRequestId() == null;
        if (GONE.contains(instance.getLifecycleState()) && !retry) {
            return workRequests.succeeded(WR_SERVICE, "TerminateInstance", instance.getCompartmentId(), resources);
        }
        boolean preserve = Boolean.TRUE.equals(preserveBootVolume);
        boolean preserveData = !Boolean.FALSE.equals(preserveDataVolumesCreatedAtLaunch);
        if (!realMode()) {
            events.begin(ComputeInstanceEvents.TERMINATE, instance);
            markTerminated(instance, preserve, preserveData);
            events.end(ComputeInstanceEvents.TERMINATE, instance);
            return workRequests.succeeded(WR_SERVICE, "TerminateInstance", instance.getCompartmentId(), resources);
        }
        finishPending(instance, "The instance was terminated");
        String workRequestId = workRequests.inProgress(WR_SERVICE, "TerminateInstance", instance.getCompartmentId(),
                resources);
        instance.setWorkRequestId(workRequestId);
        instance.getAttributes().put("preserveBootVolume", preserve);
        instance.getAttributes().put("preserveDataVolumesCreatedAtLaunch", preserveData);
        transition(instance, "TERMINATING");
        events.begin(ComputeInstanceEvents.TERMINATE, instance);
        cancelUserData(id);
        submit(instance, () -> runTerminate(id, workRequestId));
        return workRequestId;
    }

    // ── Boot volumes ───────────────────────────────────────────────────────────

    /** ListBootVolumes; every filter is optional (list_boot_volumes_request_response.go). */
    public synchronized List<StoredBootVolume> listBootVolumes(String availabilityDomain, String compartmentId) {
        purgeExpired();
        return bootVolumes.scan(k -> true).stream()
                .filter(bv -> compartmentId == null || compartmentId.equals(bv.compartmentId()))
                .filter(bv -> availabilityDomain == null || availabilityDomain.equalsIgnoreCase(bv.availabilityDomain()))
                .sorted(Timestamps.byTime(StoredBootVolume::timeCreated).thenComparing(StoredBootVolume::id))
                .toList();
    }

    /**
     * UpdateBootVolumeDetails: the name, the tags, the size and the performance. A boot volume only
     * grows (inferred from Oracle's resizing documentation); nothing backs the size.
     */
    public synchronized StoredBootVolume updateBootVolume(String id, Map<String, Object> details, String ifMatch) {
        StoredBootVolume volume = getBootVolume(id);
        Etags.checkIfMatch(ifMatch, etagOf(volume));
        if (!"AVAILABLE".equals(volume.lifecycleState())) {
            throw OciException.incorrectState("Boot volume " + id + " is " + volume.lifecycleState());
        }
        Map<String, Object> d = details != null ? details : Map.of();
        String displayName = ComputeRequests.string(d, "displayName");
        Map<String, String> freeformTags = ComputeRequests.stringMap(d, "freeformTags");
        Map<String, Map<String, Object>> definedTags = ComputeRequests.definedTags(d, "definedTags");
        Long size = ComputeRequests.longValue(d, "sizeInGBs");
        if (size != null) {
            requireVolumeSize(size, "sizeInGBs");
            if (size < volume.sizeInGBs()) {
                throw OciException.invalidParameter("A boot volume cannot shrink: sizeInGBs " + size + " is below "
                        + volume.sizeInGBs());
            }
        }
        Long vpus = ComputeRequests.longValue(d, "vpusPerGB");
        if (vpus != null) {
            requireVpus(vpus);
        }
        StoredBootVolume updated = volume.withChanges(displayName != null ? displayName : volume.displayName(),
                size != null ? size : volume.sizeInGBs(), vpus != null ? vpus : volume.vpusPerGB(),
                freeformTags != null ? freeformTags : volume.freeformTags(),
                definedTags != null ? definedTags : volume.definedTags());
        bootVolumes.put(id, updated);
        volumeEvents.updated(updated);
        return updated;
    }

    /**
     * DeleteBootVolume: TERMINATED at once, and in real mode its committed image is removed. A boot
     * volume attached to an instance is 409 IncorrectState; deleting a TERMINATED one changes nothing.
     */
    public synchronized void deleteBootVolume(String id, String ifMatch) {
        StoredBootVolume volume = getBootVolume(id);
        Etags.checkIfMatch(ifMatch, etagOf(volume));
        if ("TERMINATED".equals(volume.lifecycleState())) {
            return;
        }
        Optional<StoredBootVolumeAttachment> attached = liveBootAttachment(id);
        if (attached.isPresent()) {
            throw OciException.incorrectState("Boot volume " + id + " is attached to instance "
                    + attached.get().instanceId());
        }
        bootVolumes.put(id, volume.withLifecycleState("TERMINATED"));
        volumeEvents.deleted(volume);
        if (realMode()) {
            removeBootImage(id);
        }
    }

    /** The AVAILABLE boot volume a launch with {@code sourceType: bootVolume} names, checked. */
    private StoredBootVolume launchableBootVolume(Map<String, Object> sourceRequest, String availabilityDomain) {
        String bootVolumeId = ComputeRequests.requireString(sourceRequest, "bootVolumeId", "sourceDetails.bootVolumeId");
        StoredBootVolume volume = bootVolumes.get(bootVolumeId)
                .filter(bv -> !"TERMINATED".equals(bv.lifecycleState()))
                .orElseThrow(() -> OciException.relatedResourceNotAuthorizedOrNotFound(
                        "Authorization failed or requested resource not found: boot volume " + bootVolumeId));
        if (!availabilityDomain.equalsIgnoreCase(volume.availabilityDomain())) {
            throw OciException.invalidParameter("Boot volume " + bootVolumeId + " is in "
                    + volume.availabilityDomain() + ", not " + availabilityDomain);
        }
        Optional<StoredBootVolumeAttachment> attached = liveBootAttachment(bootVolumeId);
        if (attached.isPresent()) {
            throw OciException.conflict("Boot volume " + bootVolumeId + " is attached to instance "
                    + attached.get().instanceId());
        }
        return volume;
    }

    private Optional<StoredBootVolumeAttachment> liveBootAttachment(String bootVolumeId) {
        return bootVolumeAttachments.scan(k -> true).stream()
                .filter(ba -> bootVolumeId.equals(ba.bootVolumeId()) && "ATTACHED".equals(ba.lifecycleState()))
                .findFirst();
    }

    private void removeBootImage(String bootVolumeId) {
        lifecycle.execute(bootVolumeId, () -> {
            try {
                manager.removeBootVolume(bootVolumeId);
            } catch (RuntimeException e) {
                LOG.warnv("Could not remove the image of boot volume {0}: {1}", bootVolumeId, e.getMessage());
            }
        });
    }

    // ── Block volumes ──────────────────────────────────────────────────────────

    /**
     * CreateVolume: AVAILABLE at once. Without a size it gets {@link #DEFAULT_VOLUME_GBS} (inferred
     * from Oracle's documentation, as are the size and performance bounds). A replica the request asks
     * for in {@code blockVolumeReplicas} is AVAILABLE at once too; OCI accepts one even in the volume's
     * own availability domain, unlike an update. A volume activated from a replica
     * ({@code sourceDetails} of type {@code blockVolumeReplica}) takes the replica's size; one made from
     * another volume is not emulated. A create whose replica cannot be stored keeps no volume either.
     */
    public synchronized StoredVolume createVolume(Map<String, Object> details) {
        return createVolume(details, null);
    }

    /** {@link #createVolume}, in real mode PROVISIONING until the files of {@code filledFrom}, if any, are in it. */
    synchronized StoredVolume createVolume(Map<String, Object> details, VolumeSource filledFrom) {
        Map<String, Object> d = details != null ? details : Map.of();
        String compartmentId = ComputeRequests.requireString(d, "compartmentId");
        StoredBlockVolumeReplica sourceReplica = filledFrom != null ? null : activationSource(d);
        String availabilityDomain = ComputeRequests.requireString(d, "availabilityDomain");
        if (!knownAvailabilityDomain.test(availabilityDomain)) {
            throw OciException.invalidParameter("Unknown availability domain: " + availabilityDomain);
        }
        if (sourceReplica != null && !sourceReplica.availabilityDomain().equalsIgnoreCase(availabilityDomain)) {
            throw OciException.invalidParameter("A volume activated from block volume replica " + sourceReplica.id()
                    + " must be in its availability domain " + sourceReplica.availabilityDomain());
        }
        Long sizeInGBs = ComputeRequests.longValue(d, "sizeInGBs");
        Long sizeInMBs = ComputeRequests.longValue(d, "sizeInMBs");
        long defaultSize = sourceReplica != null ? sourceReplica.sizeInGBs()
                : filledFrom != null ? filledFrom.sizeInGBs() : DEFAULT_VOLUME_GBS;
        long size = sizeInGBs != null ? sizeInGBs
                : sizeInMBs != null ? Math.ceilDiv(sizeInMBs, 1024L) : defaultSize;
        requireVolumeSize(size, sizeInGBs != null || sizeInMBs == null ? "sizeInGBs" : "sizeInMBs");
        if (sourceReplica != null && size < sourceReplica.sizeInGBs()) {
            throw OciException.invalidParameter("A volume activated from a replica cannot be smaller than it: "
                    + size + " GB is below " + sourceReplica.sizeInGBs());
        }
        Long vpus = ComputeRequests.longValue(d, "vpusPerGB");
        if (vpus != null) {
            requireVpus(vpus);
        }
        List<ReplicaRequest> requestedReplicas = replicaRequests(d);
        Object autoTune = d.get("isAutoTuneEnabled");
        Map<String, String> freeformTags = ComputeRequests.stringMap(d, "freeformTags");
        Map<String, Map<String, Object>> definedTags = ComputeRequests.definedTags(d, "definedTags");
        Instant now = clock.instant();
        if (filledFrom != null && size < filledFrom.sizeInGBs()) {
            throw OciException.invalidParameter("A volume cannot be smaller than its source: " + size
                    + " GB is below " + filledFrom.sizeInGBs());
        }
        StoredVolume volume = new StoredVolume();
        volume.setId(Ocids.generate("volume", ociContext.realm(), ociContext.regionCode()));
        volume.setCompartmentId(compartmentId);
        volume.setAvailabilityDomain(availabilityDomain);
        String displayName = ComputeRequests.string(d, "displayName");
        volume.setDisplayName(displayName != null ? displayName : "volume" + NAME_STAMP.format(now));
        volume.setSizeInGBs(size);
        volume.setVpusPerGB(vpus != null ? vpus : 10L);
        volume.setKmsKeyId(ComputeRequests.string(d, "kmsKeyId"));
        volume.setAutoTuneEnabled(autoTune instanceof Boolean enabled ? enabled : false);
        volume.setFreeformTags(freeformTags != null ? freeformTags : new LinkedHashMap<>());
        volume.setDefinedTags(definedTags != null ? definedTags : new LinkedHashMap<>());
        if (sourceReplica != null) {
            Map<String, Object> source = new LinkedHashMap<>();
            source.put("type", "blockVolumeReplica");
            source.put("id", sourceReplica.id());
            volume.setSourceDetails(source);
        }
        if (filledFrom != null) {
            volume.setSourceDetails(new LinkedHashMap<>(filledFrom.details()));
        }
        boolean toFill = filledFrom != null && realMode();
        volume.setLifecycleState(toFill ? "PROVISIONING" : "AVAILABLE");
        volume.setTimeCreated(now.toString());
        volume.setEtag(Etags.newEtag());
        volumes.put(volume.getId(), volume);
        if (requestedReplicas != null) {
            // A volume has at most one replica, so a failed replica write is the only one: forgetting
            // the volume leaves the store as it was before the create.
            try {
                for (ReplicaRequest requested : requestedReplicas) {
                    addReplica(volume, requested, now);
                }
            } catch (RuntimeException e) {
                throw undoing(e, () -> volumes.delete(volume.getId()));
            }
        }
        LOG.infov("createVolume {0} ({1}), {2} GB", volume.getDisplayName(), volume.getId(), String.valueOf(size));
        if (toFill) {
            volumeEvents.creating(volume);
            StoredVolume answer = volume.copy();
            inBackground(filledFrom.queue(), () -> fill(answer.getId(), filledFrom));
            return answer;
        }
        volumeEvents.created(volume);
        return volume;
    }

    /** Copies the source's files into the volume, which is then AVAILABLE, or FAULTY when that failed. */
    private void fill(String id, VolumeSource source) {
        boolean filled = false;
        if (volumeState(id).isPresent()) {
            try {
                source.copyInto().accept(id);
                filled = true;
            } catch (RuntimeException e) {
                LOG.warnv("Could not copy the files of {0} into volume {1}: {2}", source.queue(), id, e.getMessage());
            }
        }
        if (!settleFilled(id, filled)) {
            removeBacking(id);
        }
    }

    /** False when the volume is gone: its create was undone, or everything was reset. */
    private synchronized boolean settleFilled(String id, boolean filled) {
        StoredVolume volume = volumes.get(id).orElse(null);
        if (volume == null) {
            return false;
        }
        StoredVolume settled = volume.copy();
        settled.setLifecycleState(filled ? "AVAILABLE" : "FAULTY");
        settled.setBackingCreated(filled);
        settled.setEtag(Etags.newEtag());
        volumes.put(id, settled);
        if (filled) {
            volumeEvents.filled(settled);
        }
        return true;
    }

    /** The volumes a restart of floci-oci left half filled, FAULTY from now on, in every tenancy and region. */
    synchronized List<String> abandonFilling() {
        List<String> abandoned = new ArrayList<>();
        TenancyAwareStorageBackend.entriesByPartition(volumes, null).forEach((partition, entries) ->
                entries.forEach((id, volume) -> {
                    if ("PROVISIONING".equals(volume.getLifecycleState())) {
                        StoredVolume faulty = volume.copy();
                        faulty.setLifecycleState("FAULTY");
                        faulty.setEtag(Etags.newEtag());
                        TenancyAwareStorageBackend.putIn(volumes, partition, id, faulty);
                        abandoned.add(id);
                    }
                }));
        return abandoned;
    }

    /**
     * Runs {@code task} for the caller's tenancy and region, after the earlier tasks of the same {@code queue}.
     * False when no more work is taken, because floci-oci stops.
     */
    boolean inBackground(String queue, Runnable task) {
        String tenancyId = ociContext.tenancyId();
        String region = ociContext.region();
        return lifecycle.execute(queue, () -> partitions.runAs(tenancyId, region, task));
    }

    /**
     * The AVAILABLE volume {@code id}, which cannot be deleted from now on until the backup it is reserved for is
     * done or {@link #releaseFromBackup} gives it up.
     */
    synchronized StoredVolume reserveForBackup(String id) {
        StoredVolume volume = availableVolume(id);
        beingBackedUp.merge(id, 1, Integer::sum);
        return volume;
    }

    /** Ends one reservation of {@link #reserveForBackup}; false when a reset forgot the volume meanwhile. */
    synchronized boolean releaseFromBackup(String id) {
        beingBackedUp.computeIfPresent(id, (key, count) -> count > 1 ? count - 1 : null);
        return volumes.get(id).isPresent();
    }

    /**
     * Whether the volume has had files, which a backup then needs to find.
     *
     * @throws IllegalStateException when the volume is gone: a reset forgot it while its backup waited
     */
    synchronized boolean hasFiles(String id) {
        return volumes.get(id).orElseThrow(() -> new IllegalStateException("The volume is gone")).isBackingCreated();
    }

    /**
     * Runs {@code backup} of a reserved volume in the background, between the steps of the instance the volume is
     * attached to, so the container is neither stopped nor created again meanwhile. It ends the reservation. A
     * reset cannot remove a Docker volume that is being copied, so that is done here once the copy is over.
     */
    synchronized void backUp(String volumeId, Runnable backup) {
        String queue = volumeAttachments.scan(k -> true).stream()
                .filter(va -> volumeId.equals(va.volumeId()) && va.isLive())
                .map(StoredVolumeAttachment::instanceId).findFirst().orElse(volumeId);
        boolean accepted = inBackground(queue, () -> {
            try {
                backup.run();
            } finally {
                if (!releaseFromBackup(volumeId)) {
                    removeBacking(volumeId);
                }
            }
        });
        if (!accepted) {
            throw new IllegalStateException("The backup of volume " + volumeId + " cannot start: floci-oci stops");
        }
    }

    /**
     * Runs {@code copy} while nothing writes to the volume: the containers that mount it are paused, and none that
     * would mount it starts. So the files are those of one moment, as in a snapshot of a disk.
     */
    void whileFrozen(String volumeId, Runnable copy) {
        ReentrantLock lock = volumeLocks.computeIfAbsent(volumeId, id -> new ReentrantLock());
        List<StoredInstance> frozen = new ArrayList<>();
        lock.lock();
        try {
            for (StoredInstance instance : writersOf(volumeId)) {
                if (manager.freeze(instance)) {
                    frozen.add(instance);
                }
            }
            copy.run();
        } finally {
            frozen.forEach(manager::unfreeze);
            lock.unlock();
        }
    }

    private synchronized List<StoredInstance> writersOf(String volumeId) {
        return instances.scan(k -> true).stream()
                .filter(instance -> !"TERMINATED".equals(instance.getLifecycleState())
                        && instance.getMountedAttachmentIds() != null)
                .filter(instance -> instance.getMountedAttachmentIds().stream()
                        .map(id -> volumeAttachments.get(id).orElse(null))
                        .anyMatch(va -> va != null && volumeId.equals(va.volumeId()) && !va.readOnly()))
                .toList();
    }

    /** The volumes the instance's container has mounted since it was created. */
    private synchronized List<String> mountedVolumes(StoredInstance instance) {
        List<String> mounted = instance.getMountedAttachmentIds();
        return mounted == null ? List.of() : mounted.stream()
                .map(id -> volumeAttachments.get(id).orElse(null))
                .filter(Objects::nonNull).map(StoredVolumeAttachment::volumeId).toList();
    }

    /** Runs {@code start}, which mounts these volumes, once no copy of any of them is under way. */
    private <T> T unfrozen(List<String> volumeIds, Supplier<T> start) {
        List<ReentrantLock> locks = volumeIds.stream().distinct().sorted()
                .map(id -> volumeLocks.computeIfAbsent(id, key -> new ReentrantLock())).toList();
        locks.forEach(ReentrantLock::lock);
        try {
            return start.get();
        } finally {
            locks.forEach(ReentrantLock::unlock);
        }
    }

    /**
     * {@code failure}, after the volume a create just stored and its replica are forgotten: the backup
     * policy the create names is assigned once the volume is there, and a create that cannot save the
     * assignment keeps no volume. Nothing but these records exists yet, so none is left TERMINATED.
     */
    synchronized RuntimeException undoingCreate(StoredVolume volume, RuntimeException failure) {
        return undoing(failure, () -> {
            List<StoredBlockVolumeReplica> created = replicasOf(volume.getId());
            volumes.delete(volume.getId());
            created.forEach(replica -> TenancyAwareStorageBackend.deleteAllIn(replicas, replicaPartition(replica),
                    List.of(replica.id())));
        });
    }

    /**
     * The replica a create activates as a volume, or null for a plain create. It must be AVAILABLE and
     * in this region: OCI serves a replica in its own region only. Every other source is 501; a backup
     * comes with {@link VolumeBackupService#createVolume}.
     */
    private StoredBlockVolumeReplica activationSource(Map<String, Object> d) {
        Object source = d.get("sourceDetails");
        if (d.get("volumeBackupId") != null || source != null && !(source instanceof Map<?, ?> map
                && map.get("type") instanceof String type && "blockVolumeReplica".equalsIgnoreCase(type))) {
            throw OciException.notImplemented("Creating a volume from another volume or from the changes between two"
                    + " backups is not emulated by floci-oci");
        }
        if (source == null) {
            return null;
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> sourceDetails = (Map<String, Object>) source;
        String replicaId = ComputeRequests.requireString(sourceDetails, "id", "sourceDetails.id");
        StoredBlockVolumeReplica replica = getBlockVolumeReplica(replicaId);
        if (!"AVAILABLE".equals(replica.lifecycleState())) {
            throw OciException.incorrectState("Block volume replica " + replicaId + " is " + replica.lifecycleState());
        }
        return replica;
    }

    /**
     * The {@code blockVolumeReplicas} of a create or an update, or null when the member is absent. As
     * on OCI, a volume has at most one replica, and its availability domain must be one of the
     * caller's, in this region or another region of the realm.
     */
    private List<ReplicaRequest> replicaRequests(Map<String, Object> d) {
        Object value = d.get("blockVolumeReplicas");
        if (value == null) {
            return null;
        }
        if (!(value instanceof List<?> entries)) {
            throw OciException.invalidParameter("blockVolumeReplicas must be a list");
        }
        if (entries.size() > 1) {
            throw OciException.invalidParameter(TOO_MANY_REPLICAS);
        }
        List<ReplicaRequest> requested = new ArrayList<>();
        for (Object entry : entries) {
            if (!(entry instanceof Map<?, ?> replica)
                    || !(replica.get("availabilityDomain") instanceof String domain) || domain.isBlank()) {
                throw OciException.invalidParameter(BAD_REPLICA_DOMAIN);
            }
            String region = availabilityDomainRegion.apply(domain)
                    .orElseThrow(() -> OciException.invalidParameter(BAD_REPLICA_DOMAIN));
            @SuppressWarnings("unchecked")
            Map<String, Object> fields = (Map<String, Object>) replica;
            requested.add(new ReplicaRequest(domain, region, ComputeRequests.string(fields, "displayName"),
                    ComputeRequests.string(fields, "xrrKmsKeyId")));
        }
        return requested;
    }

    /** A replica of the volume, AVAILABLE at once: its name defaults to the volume's, as on OCI. */
    private void addReplica(StoredVolume volume, ReplicaRequest requested, Instant now) {
        String id = Ocids.generate("blockvolumereplica", ociContext.realm(), Regions.code(requested.region()));
        StoredBlockVolumeReplica replica = new StoredBlockVolumeReplica(id, requested.region(),
                requested.availabilityDomain(), volume.getCompartmentId(),
                requested.displayName() != null ? requested.displayName() : volume.getDisplayName(), volume.getId(),
                volume.getSizeInGBs(), requested.kmsKeyId(), "AVAILABLE", now.toString(), now.toString(),
                new LinkedHashMap<>(volume.getFreeformTags()), new LinkedHashMap<>(volume.getDefinedTags()));
        TenancyAwareStorageBackend.putIn(replicas, replicaPartition(replica), id, replica);
        LOG.infov("Block volume replica {0} of volume {1} in {2}", id, volume.getId(), requested.availabilityDomain());
    }

    /** A replica is stored in its own region, whichever region the request that made it addressed. */
    private String replicaPartition(StoredBlockVolumeReplica replica) {
        return TenancyAwareStorageBackend.regionalPartition(ociContext.tenancyId(), replica.region());
    }

    /**
     * The replicas a volume lists: the ones not TERMINATING or TERMINATED, oldest first, read across
     * the tenancy's regions since each lives in its own.
     */
    public synchronized List<StoredBlockVolumeReplica> replicasOf(String volumeId) {
        return replicasByVolume().getOrDefault(volumeId, List.of());
    }

    /** {@link #replicasOf} for every volume at once, from one read of the tenancy's replicas. */
    public synchronized Map<String, List<StoredBlockVolumeReplica>> replicasByVolume() {
        return TenancyAwareStorageBackend.scanTenancy(replicas, ociContext.tenancyId()).stream()
                .filter(StoredBlockVolumeReplica::isLive)
                .sorted(Timestamps.byTime(StoredBlockVolumeReplica::timeCreated))
                .collect(Collectors.groupingBy(StoredBlockVolumeReplica::blockVolumeId, Collectors.toList()));
    }

    /** GetBlockVolumeReplica: served in the replica's own region only, 404 anywhere else as on OCI. */
    public synchronized StoredBlockVolumeReplica getBlockVolumeReplica(String id) {
        return replicas.get(id)
                .filter(r -> r.region().equals(ociContext.region()))
                .orElseThrow(() -> OciException.notAuthorizedOrNotFound(
                        "Authorization failed or requested resource not found: block volume replica " + id));
    }

    /**
     * ListBlockVolumeReplicas: the replicas in this region. {@code compartmentId} is required, worded as
     * OCI words it: "Missing compartmentId" beside another filter, "Missing Parameter" with none.
     * floci-oci has no volume group replicas, so a {@code volumeGroupReplicaId} matches nothing. As the
     * operation's contract has it (list_block_volume_replicas_request_response.go), {@code displayName}
     * matches exactly, {@code lifecycleState} in any case, and the DISPLAYNAME sort is case-sensitive.
     */
    public synchronized List<StoredBlockVolumeReplica> listBlockVolumeReplicas(String compartmentId,
                                                                               String availabilityDomain,
                                                                               String volumeGroupReplicaId,
                                                                               String displayName,
                                                                               String lifecycleState,
                                                                               String sortBy, String sortOrder) {
        requireReplicaListCompartment(compartmentId, availabilityDomain, volumeGroupReplicaId);
        Comparator<StoredBlockVolumeReplica> order = order(sortBy, sortOrder, StoredBlockVolumeReplica::displayName,
                StoredBlockVolumeReplica::timeCreated, Comparator.naturalOrder());
        String region = ociContext.region();
        return replicas.scan(k -> true).stream()
                .filter(r -> region.equals(r.region()) && compartmentId.equals(r.compartmentId()))
                .filter(r -> availabilityDomain == null || availabilityDomain.equalsIgnoreCase(r.availabilityDomain()))
                .filter(r -> volumeGroupReplicaId == null)
                .filter(r -> displayName == null || displayName.equals(r.displayName()))
                .filter(r -> lifecycleState == null || lifecycleState.equalsIgnoreCase(r.lifecycleState()))
                .sorted(order)
                .toList();
    }

    static void requireReplicaListCompartment(String compartmentId, String availabilityDomain,
                                              String volumeGroupReplicaId) {
        if (compartmentId == null || compartmentId.isBlank()) {
            throw OciException.missingParameter(availabilityDomain != null || volumeGroupReplicaId != null
                    ? "Missing compartmentId" : "Missing Parameter");
        }
    }

    /** The volume an attachment or a backup names: 400 when it is unknown or TERMINATED, 409 in any other state. */
    synchronized StoredVolume availableVolume(String id) {
        StoredVolume volume = volumes.get(id)
                .filter(v -> !"TERMINATED".equals(v.getLifecycleState()))
                .orElseThrow(() -> OciException.relatedResourceNotAuthorizedOrNotFound(
                        "Authorization failed or requested resource not found: volume " + id));
        if (!"AVAILABLE".equals(volume.getLifecycleState())) {
            throw OciException.incorrectState("Volume " + id + " is " + volume.getLifecycleState());
        }
        return volume;
    }

    public synchronized StoredVolume getVolume(String id) {
        return volumes.get(id).orElseThrow(() -> OciException.notAuthorizedOrNotFound(
                "Authorization failed or requested resource not found: volume " + id));
    }

    /** The lifecycle state of the volume or boot volume the OCID names, empty when there is none. */
    synchronized Optional<String> volumeState(String id) {
        return volumes.get(id).map(StoredVolume::getLifecycleState)
                .or(() -> bootVolumes.get(id).map(StoredBootVolume::lifecycleState));
    }

    /** ListVolumes; every filter is optional (list_volumes_request_response.go). */
    public synchronized List<StoredVolume> listVolumes(String compartmentId, String availabilityDomain,
                                                       String displayName, String lifecycleState, String sortBy,
                                                       String sortOrder) {
        Comparator<StoredVolume> order = order(sortBy, sortOrder, StoredVolume::getDisplayName,
                StoredVolume::getTimeCreated);
        return volumes.scan(k -> true).stream()
                .filter(v -> compartmentId == null || compartmentId.equals(v.getCompartmentId()))
                .filter(v -> availabilityDomain == null || availabilityDomain.equalsIgnoreCase(v.getAvailabilityDomain()))
                .filter(v -> displayName == null || displayName.equals(v.getDisplayName()))
                .filter(v -> lifecycleState == null || lifecycleState.equals(v.getLifecycleState()))
                .sorted(order)
                .toList();
    }

    /**
     * UpdateVolumeDetails: the name, the tags, the size (it only grows), the performance and the
     * replica. {@code blockVolumeReplicas} adds or removes the replica: an empty list removes it
     * (TERMINATED at once), a replica in the domain the current one is in is no change (OCI renames
     * none), and a member left out keeps it. As OCI answers a change to the replica, the answer is then
     * the volume as it was before the update, with its old {@code etag}; the next read shows the change.
     * An update whose only member is an unchanged replica is 400, as on OCI. Also as on OCI, a replica
     * cannot be replaced in one update (409, checked first), and one added by an update cannot be in the
     * volume's own domain (400) although a create accepts it there. An update that cannot be stored,
     * the volume's or its replica's, leaves the volume and its replica as they were.
     */
    public synchronized VolumeAnswer updateVolume(String id, Map<String, Object> details, String ifMatch) {
        StoredVolume volume = getVolume(id);
        Etags.checkIfMatch(ifMatch, volume.getEtag());
        if (!"AVAILABLE".equals(volume.getLifecycleState())) {
            throw OciException.incorrectState("Volume " + id + " is " + volume.getLifecycleState());
        }
        Map<String, Object> d = details != null ? details : Map.of();
        String displayName = ComputeRequests.string(d, "displayName");
        Map<String, String> freeformTags = ComputeRequests.stringMap(d, "freeformTags");
        Map<String, Map<String, Object>> definedTags = ComputeRequests.definedTags(d, "definedTags");
        Long size = ComputeRequests.longValue(d, "sizeInGBs");
        if (size != null) {
            requireVolumeSize(size, "sizeInGBs");
            if (size < volume.getSizeInGBs()) {
                throw OciException.invalidParameter("A volume cannot shrink: sizeInGBs " + size + " is below "
                        + volume.getSizeInGBs());
            }
        }
        Long vpus = ComputeRequests.longValue(d, "vpusPerGB");
        if (vpus != null) {
            requireVpus(vpus);
        }
        Object autoTune = d.get("isAutoTuneEnabled");
        List<ReplicaRequest> requestedReplicas = replicaRequests(d);
        List<StoredBlockVolumeReplica> current = replicasOf(id);
        boolean replicasChange = requestedReplicas != null && !sameDomains(requestedReplicas, current);
        if (replicasChange && !requestedReplicas.isEmpty()) {
            if (!current.isEmpty()) {
                throw OciException.conflict(String.format(REPLICA_EXISTS, current.get(0).id(), id));
            }
            // OCI's message names the domain; the probe sent it spelled as the volume's, so which of the
            // two OCI echoes is not known.
            String domain = requestedReplicas.get(0).availabilityDomain();
            if (domain.equalsIgnoreCase(volume.getAvailabilityDomain())) {
                throw OciException.invalidParameter(String.format(REPLICA_IN_OWN_DOMAIN, domain));
            }
        }
        if (requestedReplicas != null && !replicasChange && d.keySet().stream().allMatch("blockVolumeReplicas"::equals)) {
            throw OciException.invalidParameter(NOTHING_TO_UPDATE);
        }
        // The stored volume is left untouched until the copy is saved, so a failed save changes nothing.
        StoredVolume before = volume;
        StoredVolume updated = volume.copy();
        if (displayName != null) {
            updated.setDisplayName(displayName);
        }
        if (freeformTags != null) {
            updated.setFreeformTags(freeformTags);
        }
        if (definedTags != null) {
            updated.setDefinedTags(definedTags);
        }
        if (size != null) {
            updated.setSizeInGBs(size);
        }
        if (vpus != null) {
            updated.setVpusPerGB(vpus);
        }
        if (autoTune instanceof Boolean enabled) {
            updated.setAutoTuneEnabled(enabled);
        }
        updated.setEtag(Etags.newEtag());
        volumes.put(id, updated);
        if (!replicasChange) {
            volumeEvents.updated(updated);
            return new VolumeAnswer(updated, current);
        }
        // A replica cannot be replaced in one update, so this is one write, a removal or an addition:
        // when it fails, putting the volume back leaves the store as the client last saw it.
        try {
            for (StoredBlockVolumeReplica replica : current) {
                TenancyAwareStorageBackend.putIn(replicas, replicaPartition(replica), replica.id(),
                        replica.withLifecycleState("TERMINATED"));
            }
            Instant now = clock.instant();
            for (ReplicaRequest requested : requestedReplicas) {
                addReplica(updated, requested, now);
            }
        } catch (RuntimeException e) {
            throw undoing(e, () -> volumes.put(id, before));
        }
        volumeEvents.updated(updated);
        return new VolumeAnswer(before, current);
    }

    /**
     * {@code failure}, after {@code undo} has run: the write that failed is the one a client hears of,
     * so a failed undo is kept as suppressed.
     */
    static RuntimeException undoing(RuntimeException failure, Runnable undo) {
        try {
            undo.run();
        } catch (RuntimeException e) {
            failure.addSuppressed(e);
        }
        return failure;
    }

    private static RuntimeException undoAll(RuntimeException failure, List<Runnable> undos) {
        for (int i = undos.size() - 1; i >= 0; i--) {
            failure = undoing(failure, undos.get(i));
        }
        return failure;
    }

    private static boolean sameDomains(List<ReplicaRequest> requested, List<StoredBlockVolumeReplica> current) {
        if (requested.size() != current.size()) {
            return false;
        }
        for (int i = 0; i < requested.size(); i++) {
            if (!requested.get(i).availabilityDomain().equalsIgnoreCase(current.get(i).availabilityDomain())) {
                return false;
            }
        }
        return true;
    }

    /**
     * DeleteVolume: TERMINATED at once. In real mode its Docker volume is removed as soon as no
     * instance container mounts it: a volume detached from a STOPPED instance stays mounted in that
     * container until its next START creates it again, or until it is terminated. A volume that is
     * still attached, PROVISIONING or being backed up is 409 IncorrectState, one with a replica 409
     * Conflict as on OCI; deleting a TERMINATED one changes nothing.
     */
    public synchronized void deleteVolume(String id, String ifMatch) {
        StoredVolume volume = getVolume(id);
        Etags.checkIfMatch(ifMatch, volume.getEtag());
        if ("TERMINATED".equals(volume.getLifecycleState())) {
            return;
        }
        Optional<StoredVolumeAttachment> attached = volumeAttachments.scan(k -> true).stream()
                .filter(va -> id.equals(va.volumeId()) && va.isLive())
                .findFirst();
        if (attached.isPresent()) {
            throw OciException.incorrectState("Volume " + id + " is attached to instance " + attached.get().instanceId());
        }
        if (!replicasOf(id).isEmpty()) {
            throw OciException.conflict(String.format(REPLICATION_ENABLED, id));
        }
        if ("PROVISIONING".equals(volume.getLifecycleState())) {
            throw OciException.incorrectState("Volume " + id + " is PROVISIONING");
        }
        if (beingBackedUp.containsKey(id)) {
            throw OciException.incorrectState("A backup of volume " + id + " is being created");
        }
        volume.setLifecycleState("TERMINATED");
        volume.setEtag(Etags.newEtag());
        volumes.put(id, volume);
        volumeEvents.deleted(volume);
        reapVolumes();
    }

    /**
     * Removes the Docker volume of every TERMINATED volume that no instance container mounts. It runs
     * after a delete and whenever a container is created again or removed, so a removal Docker
     * refused is tried again then.
     */
    private void reapVolumes() {
        if (!realMode()) {
            return;
        }
        String tenancyId = ociContext.tenancyId();
        String region = ociContext.region();
        for (String id : unmountedTerminatedVolumes()) {
            lifecycle.execute(id, () -> partitions.runAs(tenancyId, region, () -> removeBacking(id)));
        }
    }

    private synchronized List<String> unmountedTerminatedVolumes() {
        Set<String> mounted = new HashSet<>();
        for (StoredInstance instance : instances.scan(k -> true)) {
            if (!"TERMINATED".equals(instance.getLifecycleState()) && instance.getMountedAttachmentIds() != null) {
                for (String attachmentId : instance.getMountedAttachmentIds()) {
                    volumeAttachments.get(attachmentId).ifPresent(va -> mounted.add(va.volumeId()));
                }
            }
        }
        return volumes.scan(k -> true).stream()
                .filter(v -> "TERMINATED".equals(v.getLifecycleState()) && !v.isBackingRemoved())
                .map(StoredVolume::getId)
                .filter(id -> !mounted.contains(id))
                .toList();
    }

    private void removeBacking(String id) {
        synchronized (this) {
            if (volumes.get(id).map(StoredVolume::isBackingRemoved).orElse(false)) {
                return;
            }
        }
        try {
            manager.removeVolume(id);
        } catch (RuntimeException e) {
            LOG.warnv("Could not remove the Docker volume of volume {0}, tried again when a container changes: {1}",
                    id, e.getMessage());
            return;
        }
        volumeLocks.remove(id);
        synchronized (this) {
            volumes.get(id).ifPresent(volume -> {
                volume.setBackingRemoved(true);
                volumes.put(id, volume);
            });
        }
    }

    static void requireVolumeSize(long size, String field) {
        if (size < MIN_VOLUME_GBS || size > MAX_VOLUME_GBS) {
            throw OciException.invalidParameter(field + " must give a size between " + MIN_VOLUME_GBS + " and "
                    + MAX_VOLUME_GBS + " GB: " + size);
        }
    }

    static void requireVpus(long vpus) {
        if (vpus < 0 || vpus > MAX_VPUS_PER_GB || vpus % 10 != 0) {
            throw OciException.invalidParameter("vpusPerGB must be a multiple of 10 from 0 to " + MAX_VPUS_PER_GB
                    + ": " + vpus);
        }
    }

    // ── Volume attachments ─────────────────────────────────────────────────────

    /** What AttachVolume and DetachVolume return: the attachment and its work request. */
    public record AttachmentChange(StoredVolumeAttachment attachment, String workRequestId) {
    }

    /**
     * AttachVolume. The attachment is ATTACHED at once in mock mode and for a STOPPED instance, whose
     * next START mounts the volume. For a RUNNING instance in real mode it is ATTACHING while the
     * container is created again from its committed filesystem with the volume mounted, which
     * restarts its processes: Docker cannot add a mount to a running container.
     */
    public synchronized AttachmentChange attachVolume(Map<String, Object> details) {
        Map<String, Object> d = details != null ? details : Map.of();
        String type = ComputeRequests.requireString(d, "type");
        String attachmentType = LaunchVolumes.attachmentType(type);
        String instanceId = ComputeRequests.requireString(d, "instanceId");
        String volumeId = ComputeRequests.requireString(d, "volumeId");
        purgeExpired();
        StoredInstance instance = instances.get(instanceId)
                .orElseThrow(() -> OciException.relatedResourceNotAuthorizedOrNotFound(
                        "Authorization failed or requested resource not found: instance " + instanceId));
        if (!Set.of("RUNNING", "STOPPED").contains(instance.getLifecycleState())) {
            throw incorrectState(instance);
        }
        StoredVolume volume = availableVolume(volumeId);
        if (!volume.getAvailabilityDomain().equalsIgnoreCase(instance.getAvailabilityDomain())) {
            throw OciException.invalidParameter("Volume " + volumeId + " is in " + volume.getAvailabilityDomain()
                    + " and instance " + instanceId + " in " + instance.getAvailabilityDomain());
        }
        boolean shareable = Boolean.TRUE.equals(d.get("isShareable"));
        boolean readOnly = Boolean.TRUE.equals(d.get("isReadOnly"));
        for (StoredVolumeAttachment existing : volumeAttachments.scan(k -> true)) {
            if (existing.isLive() && volumeId.equals(existing.volumeId())
                    && (instanceId.equals(existing.instanceId()) || !shareable || !existing.shareable())) {
                throw OciException.conflict("Volume " + volumeId + " is already attached to instance "
                        + existing.instanceId());
            }
        }
        List<StoredVolumeAttachment> onInstance = attachmentsOf(instanceId).stream()
                .filter(StoredVolumeAttachment::isLive).toList();
        String device = ComputeRequests.string(d, "device");
        if (device != null) {
            LaunchVolumes.requireValidDevice(device);
            for (StoredVolumeAttachment existing : onInstance) {
                if (device.equals(existing.device())) {
                    throw OciException.conflict("Device " + device + " is in use on instance " + instanceId);
                }
            }
        } else {
            device = nextDevice(onInstance);
        }
        boolean pending = realMode() && "RUNNING".equals(instance.getLifecycleState());
        String id = Ocids.generate("volumeattachment", ociContext.realm(), ociContext.regionCode());
        List<StoredWorkRequest.Resource> resources = List.of(attachmentResource("CREATED", id));
        String workRequestId = pending
                ? workRequests.inProgress(WR_SERVICE, "AttachVolume", instance.getCompartmentId(), resources)
                : workRequests.succeeded(WR_SERVICE, "AttachVolume", instance.getCompartmentId(), resources);
        StoredVolumeAttachment attachment = new StoredVolumeAttachment(id, instanceId, volumeId,
                instance.getCompartmentId(), instance.getAvailabilityDomain(), attachmentType, device,
                ComputeRequests.string(d, "displayName"), readOnly, shareable,
                Boolean.TRUE.equals(d.get("isPvEncryptionInTransitEnabled")),
                MOUNT_ROOT + device.substring(device.lastIndexOf('/') + 1), pending ? "ATTACHING" : "ATTACHED",
                clock.instant().toString(), pending ? workRequestId : null, false);
        volumeAttachments.put(id, attachment);
        LOG.infov("attachVolume {0} to {1} at {2}", volumeId, instanceId, attachment.mountPath());
        events.volumeBegin(ComputeInstanceEvents.ATTACH_VOLUME, instance);
        if (pending) {
            // The container is created again, which ends a user_data script still running in it.
            cancelUserData(instanceId);
            submit(instance, () -> runRemount(instanceId));
        } else {
            events.volumeEnd(ComputeInstanceEvents.ATTACH_VOLUME, instance);
        }
        return new AttachmentChange(attachment, workRequestId);
    }

    public synchronized StoredVolumeAttachment getVolumeAttachment(String id) {
        return volumeAttachments.get(id).orElseThrow(() -> OciException.notAuthorizedOrNotFound(
                "Authorization failed or requested resource not found: volume attachment " + id));
    }

    /** ListVolumeAttachments: {@code compartmentId} is mandatory, the other filters optional. */
    public synchronized List<StoredVolumeAttachment> listVolumeAttachments(String compartmentId,
                                                                           String availabilityDomain,
                                                                           String instanceId, String volumeId) {
        requireCompartment(compartmentId);
        purgeExpired();
        return volumeAttachments.scan(k -> true).stream()
                .filter(va -> compartmentId.equals(va.compartmentId()))
                .filter(va -> availabilityDomain == null || availabilityDomain.equalsIgnoreCase(va.availabilityDomain()))
                .filter(va -> instanceId == null || instanceId.equals(va.instanceId()))
                .filter(va -> volumeId == null || volumeId.equals(va.volumeId()))
                .sorted(Timestamps.byTime(StoredVolumeAttachment::timeCreated).thenComparing(StoredVolumeAttachment::id))
                .toList();
    }

    /**
     * DetachVolume: DETACHED at once in mock mode and for a STOPPED instance; for a RUNNING instance
     * in real mode DETACHING while its container is created again without the volume. Detaching a
     * DETACHED attachment changes nothing; one still ATTACHING or DETACHING is 409 IncorrectState.
     */
    public synchronized String detachVolume(String id, String ifMatch) {
        StoredVolumeAttachment attachment = getVolumeAttachment(id);
        Etags.checkIfMatch(ifMatch, etagOf(attachment));
        List<StoredWorkRequest.Resource> resources = List.of(attachmentResource("DELETED", id));
        if ("DETACHED".equals(attachment.lifecycleState())) {
            return workRequests.succeeded(WR_SERVICE, "DetachVolume", attachment.compartmentId(), resources);
        }
        if (!"ATTACHED".equals(attachment.lifecycleState())) {
            throw OciException.incorrectState("Volume attachment " + id + " is " + attachment.lifecycleState());
        }
        StoredInstance instance = instances.get(attachment.instanceId()).orElse(null);
        boolean pending = realMode() && instance != null && "RUNNING".equals(instance.getLifecycleState());
        String workRequestId = pending
                ? workRequests.inProgress(WR_SERVICE, "DetachVolume", attachment.compartmentId(), resources)
                : workRequests.succeeded(WR_SERVICE, "DetachVolume", attachment.compartmentId(), resources);
        volumeAttachments.put(id, attachment.withState(pending ? "DETACHING" : "DETACHED",
                pending ? workRequestId : null));
        LOG.infov("detachVolume {0} from {1}", attachment.volumeId(), attachment.instanceId());
        if (instance != null) {
            events.volumeBegin(ComputeInstanceEvents.DETACH_VOLUME, instance);
        }
        if (pending) {
            cancelUserData(instance.getId());
            submit(instance, () -> runRemount(instance.getId()));
        } else if (instance != null) {
            events.volumeEnd(ComputeInstanceEvents.DETACH_VOLUME, instance);
        }
        return workRequestId;
    }

    /**
     * Creates the RUNNING instance's container again with the volumes its attachments now name, from
     * a commit of its filesystem, then settles its ATTACHING and DETACHING attachments. When that
     * fails they go back to where they were, and a container that is gone is created again as it
     * was. When a stop, reset or terminate came first, that step takes the changes over.
     */
    private void runRemount(String id) {
        StoredInstance current = snapshot(id);
        if (current == null || !"RUNNING".equals(current.getLifecycleState())) {
            return;
        }
        MountPlan plan = mountPlan(id);
        try {
            manager.commitBootVolume(current);
            startContainer(current, plan);
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not change the volumes of compute instance {0}", id);
            settleAttachments(id, false, plan.pending());
            if (unfrozen(mountedVolumes(current), () -> manager.resume(current)).isEmpty()) {
                try {
                    startContainer(current);
                } catch (RuntimeException again) {
                    LOG.warnv("Could not start compute instance {0} again: {1}", id, again.getMessage());
                }
            }
            return;
        }
        settleAttachments(id, true, plan.pending());
    }

    /**
     * The volumes a new container of the instance mounts, and the attachment changes (ATTACHING and
     * DETACHING) that container carries out, read together so a change made while the container is
     * created is left for its own remount.
     */
    private record MountPlan(List<StoredVolumeAttachment> mounted, Set<String> pending) {
    }

    private synchronized MountPlan mountPlan(String instanceId) {
        Set<String> pending = new HashSet<>();
        for (StoredVolumeAttachment attachment : attachmentsOf(instanceId)) {
            if ("ATTACHING".equals(attachment.lifecycleState()) || "DETACHING".equals(attachment.lifecycleState())) {
                pending.add(attachment.id());
            }
        }
        return new MountPlan(mountedAttachments(instanceId), pending);
    }

    /**
     * Ends the instance's pending attachment changes: ATTACHING becomes ATTACHED and DETACHING
     * DETACHED when {@code succeeded}, and the other way round when not. Only the changes in
     * {@code carriedOut}: one made meanwhile waits for its own remount.
     */
    private synchronized void settleAttachments(String instanceId, boolean succeeded, Set<String> carriedOut) {
        for (StoredVolumeAttachment attachment : attachmentsOf(instanceId)) {
            if (!carriedOut.contains(attachment.id())) {
                continue;
            }
            String settled = switch (attachment.lifecycleState()) {
                case "ATTACHING" -> succeeded ? "ATTACHED" : "DETACHED";
                case "DETACHING" -> succeeded ? "DETACHED" : "ATTACHED";
                default -> null;
            };
            if (settled != null) {
                closeAttachmentWorkRequest(attachment, succeeded,
                        "The volumes of the instance container could not be changed");
                volumeAttachments.put(attachment.id(), attachment.withState(settled, null));
                if (succeeded && attachment.workRequestId() != null) {
                    String operation = "ATTACHED".equals(settled) ? ComputeInstanceEvents.ATTACH_VOLUME
                            : ComputeInstanceEvents.DETACH_VOLUME;
                    instances.get(instanceId).ifPresent(instance -> events.volumeEnd(operation, instance));
                }
            }
        }
    }

    private void closeAttachmentWorkRequest(StoredVolumeAttachment attachment, boolean succeeded, String reason) {
        if (attachment.workRequestId() == null) {
            return;
        }
        StoredInstance instance = instances.get(attachment.instanceId()).orElse(null);
        String tenancyId = instance != null ? instance.getTenancyId() : ociContext.tenancyId();
        String region = instance != null ? instance.getRegion() : ociContext.region();
        if (succeeded) {
            workRequests.finish(tenancyId, region, attachment.workRequestId(), "SUCCEEDED");
        } else {
            workRequests.finish(tenancyId, region, attachment.workRequestId(), "FAILED",
                    List.of(new StoredWorkRequest.ErrorEntry("InternalServerError", reason)));
        }
    }

    private List<StoredVolumeAttachment> attachmentsOf(String instanceId) {
        return volumeAttachments.scan(k -> true).stream()
                .filter(va -> instanceId.equals(va.instanceId()))
                .toList();
    }

    /** The attachments whose volumes the instance's next container mounts: ATTACHING and ATTACHED. */
    private List<StoredVolumeAttachment> mountedAttachments(String instanceId) {
        return attachmentsOf(instanceId).stream()
                .filter(va -> "ATTACHING".equals(va.lifecycleState()) || "ATTACHED".equals(va.lifecycleState()))
                .sorted(Comparator.comparing(StoredVolumeAttachment::mountPath))
                .toList();
    }

    private synchronized boolean mountsChanged(StoredInstance instance) {
        Set<String> wanted = new HashSet<>();
        for (StoredVolumeAttachment attachment : mountedAttachments(instance.getId())) {
            wanted.add(attachment.id());
        }
        List<String> mounted = instance.getMountedAttachmentIds();
        return !wanted.equals(new HashSet<>(mounted != null ? mounted : List.of()));
    }

    /** The first of {@code /dev/oracleoci/oraclevdb} to {@code oraclevdz} no live attachment uses (inferred). */
    private static String nextDevice(List<StoredVolumeAttachment> onInstance) {
        Set<String> used = new HashSet<>();
        for (StoredVolumeAttachment attachment : onInstance) {
            used.add(attachment.device());
        }
        return LaunchVolumes.nextDevice(used);
    }

    /**
     * The etag of a boot volume or a volume attachment, derived from its whole state, so it changes
     * with every change of the record without storing one.
     */
    static String etagOf(Record record) {
        return Integer.toHexString(record.hashCode());
    }

    private static StoredWorkRequest.Resource attachmentResource(String actionType, String id) {
        return WorkRequestService.resource("volumeattachment", actionType, id, API_PREFIX + "/volumeAttachments/" + id);
    }

    // ── Metadata service ───────────────────────────────────────────────────────

    /**
     * The RUNNING instance whose container has {@code address} now, in any tenancy and region. Docker
     * hands a stopped container's address to the next one it starts, so only a running container's
     * current address counts, and an address two records claim answers nothing rather than a guess.
     */
    public synchronized Optional<StoredInstance> instanceAt(String address) {
        if (address == null || address.isBlank()) {
            return Optional.empty();
        }
        List<StoredInstance> matches = TenancyAwareStorageBackend.scanAll(instances).stream()
                .filter(i -> "RUNNING".equals(i.getLifecycleState()))
                .filter(i -> address.equals(i.getContainerIp()))
                .toList();
        if (matches.size() > 1) {
            LOG.warnv("{0} compute instances claim the address {1}; the metadata service answers none of them",
                    String.valueOf(matches.size()), address);
            return Optional.empty();
        }
        return matches.stream().findFirst();
    }

    /**
     * The instance {@code instanceId} of {@code tenancyId} when it is not TERMINATING or TERMINATED,
     * in any region: the caller an instance principal certificate names.
     */
    public synchronized Optional<StoredInstance> liveInstance(String tenancyId, String instanceId) {
        return TenancyAwareStorageBackend.scanAll(instances).stream()
                .filter(i -> instanceId.equals(i.getId()) && tenancyId.equals(i.getTenancyId()))
                .filter(i -> !GONE.contains(i.getLifecycleState()))
                .findFirst();
    }

    /** The same, for the instance whose primary VNIC is {@code vnicId}. */
    public synchronized Optional<StoredInstance> liveInstanceOfVnic(String tenancyId, String vnicId) {
        return TenancyAwareStorageBackend.scanAll(instances).stream()
                .filter(i -> vnicId.equals(i.getVnicId()) && tenancyId.equals(i.getTenancyId()))
                .filter(i -> !GONE.contains(i.getLifecycleState()))
                .findFirst();
    }

    // ── Background work ────────────────────────────────────────────────────────

    /**
     * Starts the container, provisions SSH and the metadata relay and marks the instance RUNNING,
     * then hands its user_data to {@link #startUserData}. A failure terminates the instance with the error in
     * {@code lifecycleDetails} (OCI has no FAILED instance state; the mapping is inferred).
     */
    private void runLaunch(String id, String workRequestId) {
        StoredInstance current = snapshot(id);
        if (current == null || !workRequestId.equals(current.getWorkRequestId())) {
            return;
        }
        MountPlan plan = mountPlan(id);
        try {
            if (isCustomImage(current.getImageId()) && !launchedFromBootVolume(current)) {
                manager.seedBootVolume(current.getBootVolumeId(), current.getImageId());
            }
            startContainer(current, plan);
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not start compute instance {0}", id);
            synchronized (this) {
                StoredInstance instance = instances.get(id).orElse(null);
                if (instance == null || !workRequestId.equals(instance.getWorkRequestId())) {
                    cleanUp(current);
                    return;
                }
                instance.setLifecycleDetails(Objects.toString(e.getMessage(), e.getClass().getSimpleName()));
                instance.setWorkRequestId(null);
                workRequests.finish(instance.getTenancyId(), instance.getRegion(), workRequestId, "FAILED",
                        List.of(new StoredWorkRequest.ErrorEntry("InternalServerError", instance.getLifecycleDetails())));
                markTerminated(instance, launchedFromBootVolume(instance), true);
            }
            cleanUp(current);
            return;
        }
        boolean stillWanted;
        synchronized (this) {
            StoredInstance instance = instances.get(id).orElse(null);
            stillWanted = instance != null && workRequestId.equals(instance.getWorkRequestId());
            if (stillWanted) {
                instance.setWorkRequestId(null);
                instance.setLifecycleDetails(null);
                settleAttachments(id, true, plan.pending());
                transition(instance, "RUNNING");
                workRequests.finish(instance.getTenancyId(), instance.getRegion(), workRequestId, "SUCCEEDED");
                events.end(ComputeInstanceEvents.LAUNCH, instance);
                startUserData(current);
            }
        }
        if (!stillWanted) {
            cleanUp(current);
        }
    }

    /**
     * Runs the user_data of a RUNNING instance outside its lifecycle queue, so a long script never
     * holds back a later STOP, RESET or TERMINATE. Those cancel it with {@link #cancelUserData}.
     */
    private void startUserData(StoredInstance instance) {
        String id = instance.getId();
        String tenancyId = instance.getTenancyId();
        String region = instance.getRegion();
        FutureTask<Void> run = new FutureTask<>(
                () -> partitions.runAs(tenancyId, region, () -> runUserData(id)), null);
        FutureTask<Void> previous = userDataRuns.put(id, run);
        if (previous != null) {
            previous.cancel(true);
        }
        try {
            userDataRunner.execute(() -> {
                try {
                    run.run();
                } finally {
                    userDataRuns.remove(id, run);
                }
            });
        } catch (RejectedExecutionException e) {
            userDataRuns.remove(id, run);
            LOG.warnv("Compute instance {0}: its user_data was not run: {1}", id, e.getMessage());
        }
    }

    /**
     * After START or a reset brought {@code id} up again: its user_data runs, which on a boot after
     * the first is only what cloud-init runs on every boot ({@link #runUserData}). The state check and
     * the registration {@link #cancelUserData} sees happen under the service lock, so a STOP or reset
     * asked meanwhile either finds the run to cancel or leaves the instance not RUNNING here.
     */
    private synchronized void startUserDataAgain(String id) {
        StoredInstance current = instances.get(id).orElse(null);
        if (current != null && "RUNNING".equals(current.getLifecycleState())) {
            startUserData(current);
        }
    }

    /**
     * Stops waiting for the user_data of {@code id}. The script itself ends with its container,
     * which the STOP, RESET or TERMINATE queued after this stops, restarts or removes.
     */
    private void cancelUserData(String id) {
        FutureTask<Void> run = userDataRuns.remove(id);
        if (run != null && run.cancel(true)) {
            LOG.infov("Compute instance {0}: its user_data is stopped with the instance", id);
        }
    }

    private void cancelAllUserData() {
        for (String id : List.copyOf(userDataRuns.keySet())) {
            cancelUserData(id);
        }
    }

    /**
     * Creates and provisions the container of {@code instance}, with the volumes of its ATTACHING and
     * ATTACHED volume attachments mounted, and records its address, port and mounts.
     */
    private void startContainer(StoredInstance instance) {
        startContainer(instance, mountPlan(instance.getId()));
    }

    private void startContainer(StoredInstance instance, MountPlan plan) {
        ComputeCatalog.Image image = platformImageOf(instance.getImageId())
                .orElseThrow(() -> new IllegalStateException("Unknown image " + instance.getImageId()));
        List<StoredVolumeAttachment> mounted = plan.mounted();
        List<ComputeInstanceManager.VolumeMount> mounts = mounted.stream()
                .map(va -> new ComputeInstanceManager.VolumeMount(va.volumeId(), va.mountPath(), va.readOnly()))
                .toList();
        ComputeInstanceManager.Started started = unfrozen(
                mounts.stream().map(ComputeInstanceManager.VolumeMount::volumeId).toList(),
                () -> manager.start(instance, image,
                        ComputeRequests.map(instance.getAttributes(), "shapeConfig"), mounts));
        List<String> mountedIds = mounted.stream().map(StoredVolumeAttachment::id).toList();
        synchronized (this) {
            instances.get(instance.getId()).ifPresent(stored -> {
                stored.setDockerName(manager.containerName(stored));
                stored.setSshHostPort(started.sshHostPort());
                stored.setMountedAttachmentIds(new ArrayList<>(mountedIds));
                instances.put(stored.getId(), stored);
            });
            for (ComputeInstanceManager.VolumeMount mount : mounts) {
                volumes.get(mount.volumeId()).filter(volume -> !volume.isBackingCreated()).ifPresent(volume -> {
                    volume.setBackingCreated(true);
                    volumes.put(volume.getId(), volume);
                });
            }
            instance.setSshHostPort(started.sshHostPort());
            instance.setMountedAttachmentIds(new ArrayList<>(mountedIds));
        }
        if (started.privateIp() != null) {
            recordIp(instance.getId(), started.privateIp());
        }
        manager.provision(instance, image.defaultUser(), instance.getMetadata().get("ssh_authorized_keys"));
        reapVolumes();
    }

    /**
     * Runs {@code metadata.user_data}. It is base64 (LaunchInstanceDetails), and may be gzip
     * compressed; a {@code #!} script runs as root byte for byte, {@code #cloud-config} through
     * {@link ComputeCloudConfig}, and a MIME multipart message (or a body of another cloud-init type)
     * through {@link ComputeUserData}. The whole of it runs on the first boot only; a later boot runs
     * what cloud-init's documentation says runs on every boot: boothooks, {@code bootcmd} and
     * {@code text/x-shellscript-per-boot} parts.
     */
    private void runUserData(String id) {
        StoredInstance instance;
        boolean firstBoot;
        synchronized (this) {
            instance = instances.get(id).orElse(null);
            if (instance == null || !"RUNNING".equals(instance.getLifecycleState())
                    || instance.getMetadata().get("user_data") == null) {
                return;
            }
            firstBoot = !instance.isUserDataRan();
            if (firstBoot) {
                instance.setUserDataRan(true);
                instances.put(id, instance);
            }
        }
        byte[] payload;
        ComputeUserData.Message message;
        try {
            payload = ComputeUserData.payload(instance.getMetadata().get("user_data"));
            message = ComputeUserData.isMime(payload) ? ComputeUserData.read(payload) : null;
        } catch (IllegalArgumentException e) {
            LOG.warnv("Compute instance {0}: {1}; user_data was not run", id, e.getMessage());
            return;
        }
        if (message == null) {
            String script = new String(payload, StandardCharsets.UTF_8);
            if (script.startsWith("#!")) {
                if (firstBoot) {
                    manager.runUserData(instance, payload);
                }
                return;
            }
            if (script.startsWith(ComputeCloudConfig.HEADER) && !script.startsWith("#cloud-config-archive")) {
                runCloudConfig(instance, script, firstBoot);
                return;
            }
            message = new ComputeUserData.Message(List.of(
                    new ComputeUserData.Part(ComputeUserData.sniff(payload), "part-001", payload)), List.of());
        }
        runMessage(instance, message, firstBoot);
    }

    /**
     * Applies a MIME multipart message (or one body of another cloud-init type) as one root script:
     * boothooks, the merged cloud-config, then the shell parts in part order. Part types floci-oci
     * does not run are named in a warning. A later boot runs only the message's every-boot script.
     */
    private void runMessage(StoredInstance instance, ComputeUserData.Message message, boolean firstBoot) {
        String defaultUser = platformImageOf(instance.getImageId()).map(ComputeCatalog.Image::defaultUser).orElse(null);
        ComputeUserData.Applied applied;
        try {
            applied = ComputeUserData.apply(message, defaultUser);
        } catch (IllegalArgumentException e) {
            LOG.warnv("Compute instance {0}: {1}; user_data was not applied", instance.getId(), e.getMessage());
            return;
        }
        if (!firstBoot) {
            if (applied.everyBoot() != null) {
                manager.runUserData(instance, applied.everyBoot().text().getBytes(StandardCharsets.UTF_8));
            }
            return;
        }
        if (!applied.skipped().isEmpty()) {
            LOG.warnv("Compute instance {0}: user_data parts floci-oci does not run: {1}", instance.getId(),
                    String.join(", ", applied.skipped()));
        }
        for (String note : applied.notes()) {
            LOG.warnv("Compute instance {0}: user_data {1}", instance.getId(), note);
        }
        if (applied.script() == null) {
            LOG.warnv("Compute instance {0}: user_data has no part floci-oci runs; it was not run", instance.getId());
            return;
        }
        if (!applied.script().ignored().isEmpty()) {
            LOG.warnv("Compute instance {0}: #cloud-config keys floci-oci does not apply: {1}", instance.getId(),
                    String.join(", ", applied.script().ignored()));
        }
        manager.runUserData(instance, applied.script().text().getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Applies {@code #cloud-config} user data with {@link ComputeCloudConfig}: floci-oci turns the
     * modules it honours into one root script, run like a {@code #!} script, since no cloud-init runs
     * in the guest (there is no init system to start it). A later boot runs only its {@code bootcmd}.
     */
    private void runCloudConfig(StoredInstance instance, String userData, boolean firstBoot) {
        String defaultUser = platformImageOf(instance.getImageId()).map(ComputeCatalog.Image::defaultUser).orElse(null);
        ComputeCloudConfig.Script script;
        try {
            script = firstBoot ? ComputeCloudConfig.toScript(userData, defaultUser)
                    : ComputeCloudConfig.everyBoot(ComputeCloudConfig.parse(userData), List.of(), List.of());
        } catch (IllegalArgumentException e) {
            LOG.warnv("Compute instance {0}: {1}; it was not applied", instance.getId(), e.getMessage());
            return;
        }
        if (script == null) {
            return;
        }
        if (!script.ignored().isEmpty()) {
            LOG.warnv("Compute instance {0}: #cloud-config keys floci-oci does not apply: {1}", instance.getId(),
                    String.join(", ", script.ignored()));
        }
        manager.runUserData(instance, script.text().getBytes(StandardCharsets.UTF_8));
    }

    /**
     * One power transition: {@code work} runs on the container, then the instance takes {@code done}. The end event
     * follows only when an InstanceAction asked for it: a restart of floci-oci also starts containers again.
     */
    private void runPower(String id, String pending, String done, PowerStep work) {
        StoredInstance current = snapshot(id);
        if (current == null || !pending.equals(current.getLifecycleState())) {
            return;
        }
        RuntimeException failure = null;
        try {
            work.run(current);
        } catch (RuntimeException e) {
            LOG.warnv(e, "Compute instance {0}: {1} failed", id, pending);
            failure = e;
        }
        synchronized (this) {
            StoredInstance instance = instances.get(id).orElse(null);
            if (instance != null && pending.equals(instance.getLifecycleState())) {
                Object action = instance.getAttributes().remove(PENDING_ACTION);
                if (failure == null) {
                    instance.setLifecycleDetails(null);
                    transition(instance, done);
                    if (action != null) {
                        events.actionEnd(action.toString(), instance);
                    }
                } else {
                    // A refused stop leaves the container running, so the instance is RUNNING again and
                    // the next STOP retries; a failed start leaves it STOPPED.
                    instance.setLifecycleDetails(Objects.toString(failure.getMessage(), failure.getClass().getSimpleName()));
                    transition(instance, "STOPPING".equals(pending) ? "RUNNING" : "STOPPED");
                }
                return;
            }
            if (instance != null) {
                return;
            }
        }
        // A reset forgot the instance while this step ran: remove what the step may have started.
        cleanUp(current);
    }

    /**
     * START and the restart of a RUNNING instance: the stopped container is started again, unless
     * its mounts no longer match the instance's volume attachments, or it is gone; then it is
     * created again from its committed boot volume.
     */
    private void startOrResume(StoredInstance current) {
        if (mountsChanged(current)) {
            MountPlan plan = mountPlan(current.getId());
            manager.commitBootVolume(current);
            startContainer(current, plan);
            settleAttachments(current.getId(), true, plan.pending());
            return;
        }
        Optional<String> ip = unfrozen(mountedVolumes(current), () -> manager.resume(current));
        if (ip.isEmpty()) {
            startContainer(current);
        } else {
            recordIp(current.getId(), ip.get());
        }
        // A restart of floci-oci between a remount's container start and its settle leaves changes
        // pending whose mounts are already in place: finish them now.
        settleAttachments(current.getId(), true, changesInPlace(current.getId()));
    }

    /** Stops the container. The volumes of a remount that had not run yet are mounted by the next START. */
    private void stopContainer(StoredInstance current) {
        withPendingChanges(current, () -> manager.stop(current));
    }

    /** Restarts the container, or creates it again when a remount that had not run yet changes its mounts. */
    private void resetContainer(StoredInstance current) {
        withPendingChanges(current, () -> {
            if (mountsChanged(current)) {
                manager.commitBootVolume(current);
                startContainer(current);
                return;
            }
            String ip = unfrozen(mountedVolumes(current), () -> manager.restart(current));
            if (ip != null) {
                recordIp(current.getId(), ip);
            }
        });
    }

    /** Runs {@code step} in place of a remount it overtook, and settles that remount's attachment changes. */
    private void withPendingChanges(StoredInstance current, Runnable step) {
        Set<String> pending = mountPlan(current.getId()).pending();
        try {
            step.run();
        } catch (RuntimeException e) {
            settleAttachments(current.getId(), false, pending);
            throw e;
        }
        settleAttachments(current.getId(), true, pending);
    }

    /**
     * The instance's pending attachment changes that its container already reflects: ATTACHING ones
     * it mounts and DETACHING ones it does not.
     */
    private synchronized Set<String> changesInPlace(String instanceId) {
        StoredInstance instance = instances.get(instanceId).orElse(null);
        Set<String> mounted = new HashSet<>(instance != null && instance.getMountedAttachmentIds() != null
                ? instance.getMountedAttachmentIds() : List.of());
        Set<String> done = new HashSet<>();
        for (StoredVolumeAttachment attachment : attachmentsOf(instanceId)) {
            boolean attached = "ATTACHING".equals(attachment.lifecycleState()) && mounted.contains(attachment.id());
            boolean detached = "DETACHING".equals(attachment.lifecycleState()) && !mounted.contains(attachment.id());
            if (attached || detached) {
                done.add(attachment.id());
            }
        }
        return done;
    }

    @FunctionalInterface
    private interface PowerStep {
        void run(StoredInstance instance);
    }

    private void runTerminate(String id, String workRequestId) {
        StoredInstance current = snapshot(id);
        if (current == null) {
            return;
        }
        boolean preserve = Boolean.TRUE.equals(current.getAttributes().get("preserveBootVolume"));
        RuntimeException failure = null;
        String failed = null;
        if (preserve) {
            // The container is the only copy of the boot volume until the commit succeeds, so a failed
            // commit fails the terminate and keeps the container for a retry.
            try {
                manager.commitBootVolume(current);
            } catch (RuntimeException e) {
                LOG.warnv("Could not keep the filesystem of compute instance {0} on its preserved boot volume: {1}",
                        id, e.getMessage());
                failure = e;
                failed = "The boot volume could not be preserved: ";
            }
        }
        if (failure == null) {
            try {
                manager.remove(current);
            } catch (RuntimeException e) {
                LOG.warnv("Could not remove the container of compute instance {0}: {1}", id, e.getMessage());
                failure = e;
                failed = "The instance container could not be removed: ";
            }
        }
        if (failure == null && !preserve) {
            removeBootImage(current.getBootVolumeId());
        }
        synchronized (this) {
            StoredInstance instance = instances.get(id).orElse(null);
            if (instance == null || !workRequestId.equals(instance.getWorkRequestId())) {
                return;
            }
            instance.setWorkRequestId(null);
            if (failure != null) {
                // The container, its VNIC, its SSH port and its boot volume stay; TerminateInstance can be
                // sent again.
                String message = failed + Objects.toString(failure.getMessage(), failure.getClass().getSimpleName());
                instance.setLifecycleDetails(message);
                touch(instance);
                workRequests.finish(instance.getTenancyId(), instance.getRegion(), workRequestId, "FAILED",
                        List.of(new StoredWorkRequest.ErrorEntry("InternalServerError", message)));
                return;
            }
            instance.setLifecycleDetails(null);
            boolean preserveBoot = Boolean.TRUE.equals(instance.getAttributes().remove("preserveBootVolume"));
            boolean preserveData = !Boolean.FALSE.equals(
                    instance.getAttributes().remove("preserveDataVolumesCreatedAtLaunch"));
            markTerminated(instance, preserveBoot, preserveData);
            workRequests.finish(instance.getTenancyId(), instance.getRegion(), workRequestId, "SUCCEEDED");
            events.end(ComputeInstanceEvents.TERMINATE, instance);
        }
        reapVolumes();
    }

    /**
     * Whether the instance was launched from an existing boot volume. A launch that fails, or that a
     * restart of floci-oci abandons, leaves such a volume AVAILABLE: it existed before the launch and
     * the instance never ran on it.
     */
    private static boolean launchedFromBootVolume(StoredInstance instance) {
        Map<String, Object> source = ComputeRequests.map(instance.getAttributes(), "sourceDetails");
        return source != null && "bootVolume".equals(source.get("sourceType"));
    }

    /**
     * TERMINATED: the VNICs deleted, the attachments DETACHED, the boot volume TERMINATED unless preserved,
     * and data volumes created during launch deleted when {@code preserveDataVolumes} is false.
     */
    private void markTerminated(StoredInstance instance, boolean preserveBootVolume, boolean preserveDataVolumes) {
        String now = clock.instant().toString();
        networkReferences.detachVnic(instance.getVnicId());
        for (StoredVnicAttachment attachment : vnicAttachmentsOf(instance.getId())) {
            if (attachment.isLive()) {
                if (!attachment.vnicId().equals(instance.getVnicId())) {
                    networkReferences.detachVnic(attachment.vnicId());
                }
                vnicAttachments.put(attachment.id(), attachment.withLifecycleState("DETACHED"));
            }
        }
        bootVolumeAttachments.get(instance.getBootVolumeAttachmentId())
                .ifPresent(ba -> bootVolumeAttachments.put(ba.id(), ba.withLifecycleState("DETACHED", now)));
        List<String> createdVolumesToDelete = new ArrayList<>();
        for (StoredVolumeAttachment attachment : attachmentsOf(instance.getId())) {
            if (attachment.isLive()) {
                closeAttachmentWorkRequest(attachment, false, "The instance was terminated");
                volumeAttachments.put(attachment.id(), attachment.withState("DETACHED", null));
                if (!preserveDataVolumes && attachment.volumeCreatedDuringLaunch()) {
                    createdVolumesToDelete.add(attachment.volumeId());
                }
            }
        }
        instance.setMountedAttachmentIds(new ArrayList<>());
        if (!preserveBootVolume) {
            bootVolumes.get(instance.getBootVolumeId())
                    .ifPresent(bv -> bootVolumes.put(bv.id(), bv.withLifecycleState("TERMINATED")));
        }
        instance.setTimeTerminated(now);
        transition(instance, "TERMINATED");
        for (String volumeId : createdVolumesToDelete) {
            try {
                deleteVolume(volumeId, null);
            } catch (OciException e) {
                LOG.infov("Keeping launch volume {0} when terminating instance {1}: {2}",
                        volumeId, instance.getId(), e.getMessage());
            }
        }
    }

    private void cleanUp(StoredInstance forgotten) {
        try {
            manager.remove(forgotten);
        } catch (RuntimeException e) {
            LOG.warnv("Could not remove the container of compute instance {0}: {1}", forgotten.getId(), e.getMessage());
        }
    }

    private synchronized void recordIp(String id, String ip) {
        instances.get(id).ifPresent(instance -> {
            instance.setContainerIp(ip);
            if (instance.isVnicAddressFromWorkload()) {
                networkReferences.setVnicPrivateIp(instance.getVnicId(), ip);
                instance.setPrivateIp(ip);
            } else if (instance.getPrivateIp() == null) {
                instance.setPrivateIp(ip);
            }
            instances.put(id, instance);
        });
    }

    /** Closes a work request the instance still has open as FAILED. */
    private void finishPending(StoredInstance instance, String reason) {
        if (instance.getWorkRequestId() != null) {
            workRequests.finish(instance.getTenancyId(), instance.getRegion(), instance.getWorkRequestId(), "FAILED",
                    List.of(new StoredWorkRequest.ErrorEntry("InternalServerError", reason)));
            instance.setWorkRequestId(null);
        }
    }

    /**
     * After a restart of floci-oci, the SSH port of every instance that is not TERMINATED is
     * reserved first; then per instance: a launch that was running failed; a pending
     * terminate finishes; a RUNNING, STARTING or STOPPING instance has its container started or
     * stopped again.
     */
    void restartPersisted() {
        List<StoredInstance> retained = TenancyAwareStorageBackend.scanAll(instances);
        // A STOPPED instance keeps its SSH port for its next start, so no launch may take it.
        for (StoredInstance instance : retained) {
            if (!"TERMINATED".equals(instance.getLifecycleState()) && instance.getSshHostPort() > 0) {
                manager.reservePort(instance.getSshHostPort(), instance.getId());
            }
        }
        for (StoredInstance instance : retained) {
            if (instance.getTenancyId() != null) {
                partitions.runAs(instance.getTenancyId(), instance.getRegion(), () -> resume(instance.getId()));
            }
        }
        for (StoredImage image : TenancyAwareStorageBackend.scanAll(images)) {
            if ("PROVISIONING".equals(image.getLifecycleState()) && image.getTenancyId() != null) {
                partitions.runAs(image.getTenancyId(), image.getRegion(), () -> abandonImage(image.getId()));
            }
        }
    }

    /** An image whose commit a restart of floci-oci interrupted: DELETED, its work request FAILED (inferred). */
    private synchronized void abandonImage(String id) {
        images.get(id).filter(i -> "PROVISIONING".equals(i.getLifecycleState())).ifPresent(image -> {
            if (image.getWorkRequestId() != null) {
                workRequests.finish(image.getTenancyId(), image.getRegion(), image.getWorkRequestId(), "FAILED",
                        List.of(new StoredWorkRequest.ErrorEntry("InternalServerError", INTERRUPTED)));
                image.setWorkRequestId(null);
            }
            image.setLifecycleState("DELETED");
            image.setTimeDeleted(clock.instant().toString());
            image.setEtag(Etags.newEtag());
            images.put(id, image);
            removeCustomImageLater(id);
        });
    }

    private synchronized void resume(String id) {
        StoredInstance stored = instances.get(id).orElse(null);
        if (stored == null) {
            return;
        }
        // Shape changes finished before the restart settle first, so a container recovered below
        // is created with the limits the API reports, not with a size Docker refused.
        settleFinishedResizes(stored);
        StoredInstance instance = instances.get(id).orElse(stored);
        switch (instance.getLifecycleState()) {
            case "PROVISIONING" -> {
                instance.setLifecycleDetails(INTERRUPTED);
                finishPending(instance, INTERRUPTED);
                markTerminated(instance, launchedFromBootVolume(instance), true);
                StoredInstance stale = instance;
                submit(instance, () -> cleanUp(stale));
            }
            case "TERMINATING" -> {
                String workRequestId = instance.getWorkRequestId() != null ? instance.getWorkRequestId()
                        : workRequests.inProgress(WR_SERVICE, "TerminateInstance", instance.getCompartmentId(),
                        List.of(resource("DELETED", id)));
                instance.setWorkRequestId(workRequestId);
                instances.put(id, instance);
                submit(instance, () -> runTerminate(id, workRequestId));
            }
            case "RUNNING", "STARTING" -> {
                // STARTING is a START or reset the restart interrupted: finishing it is a boot, so its
                // every-boot user data runs. A RUNNING instance carries on and runs nothing.
                boolean booting = "STARTING".equals(instance.getLifecycleState());
                transition(instance, "STARTING");
                submit(instance, () -> {
                    runPower(id, "STARTING", "RUNNING", this::startOrResume);
                    if (booting) {
                        startUserDataAgain(id);
                    }
                });
            }
            case "STOPPING" -> submit(instance, () -> runPower(id, "STOPPING", "STOPPED", this::stopContainer));
            default -> {
                // STOPPED and TERMINATED instances have nothing running
            }
        }
        // Shape changes whose resize the restart interrupted run again, after the work above, in
        // the order they were asked for; one on an instance that is gone fails its work request.
        pendingResizes(instance).stream()
                .mapToLong(ComputeService::generationOf)
                .sorted()
                .forEach(generation -> submit(instance, () -> runResize(id, generation)));
    }

    /** Settles, in the order they were asked for, the pending shape changes whose work request is finished. */
    private void settleFinishedResizes(StoredInstance instance) {
        List<Map<String, Object>> queued = pendingResizes(instance).stream()
                .sorted(Comparator.comparingLong(ComputeService::generationOf))
                .toList();
        for (Map<String, Object> pending : queued) {
            String recorded = finishedStatus(String.valueOf(pending.get("workRequestId")));
            if (recorded != null) {
                settleResize(instance, generationOf(pending), pending, "SUCCEEDED".equals(recorded));
            }
        }
    }

    private void submit(StoredInstance instance, Runnable task) {
        String tenancyId = instance.getTenancyId();
        String region = instance.getRegion();
        lifecycle.execute(instance.getId(), () -> {
            try {
                partitions.runAs(tenancyId, region, task);
            } catch (RuntimeException e) {
                LOG.warnv(e, "Compute instance {0}: background work failed", instance.getId());
            }
        });
    }

    private synchronized StoredInstance snapshot(String id) {
        return instances.get(id).orElse(null);
    }

    // ── Helpers ────────────────────────────────────────────────────────────────

    /** Forgets TERMINATED instances, and their attachments, older than the retention. */
    private void purgeExpired() {
        Instant cutoff = clock.instant().minus(Duration.ofSeconds(config.services().compute().terminatedRetentionSeconds()));
        for (StoredInstance instance : instances.scan(k -> true)) {
            if ("TERMINATED".equals(instance.getLifecycleState()) && instance.getTimeTerminated() != null
                    && Instant.parse(instance.getTimeTerminated()).isBefore(cutoff)) {
                instances.delete(instance.getId());
                for (StoredVolumeAttachment attachment : attachmentsOf(instance.getId())) {
                    volumeAttachments.delete(attachment.id());
                }
                for (StoredVnicAttachment attachment : vnicAttachmentsOf(instance.getId())) {
                    vnicAttachments.delete(attachment.id());
                }
                bootVolumeAttachments.delete(instance.getBootVolumeAttachmentId());
                bootVolumes.get(instance.getBootVolumeId())
                        .filter(bv -> "TERMINATED".equals(bv.lifecycleState()))
                        .ifPresent(bv -> bootVolumes.delete(bv.id()));
            }
        }
    }

    private StoredInstance transition(StoredInstance instance, String state) {
        instance.setLifecycleState(state);
        if (NO_CONTAINER_ADDRESS.contains(state)) {
            instance.setContainerIp(null);
        }
        touch(instance);
        return instance;
    }

    private void requireState(StoredInstance instance, String state) {
        if (!state.equals(instance.getLifecycleState())) {
            throw incorrectState(instance);
        }
    }

    static OciException incorrectState(StoredInstance instance) {
        return OciException.incorrectState("Instance " + instance.getId() + " is " + instance.getLifecycleState());
    }

    private static void requireCompartment(String compartmentId) {
        if (compartmentId == null || compartmentId.isBlank()) {
            throw OciException.missingParameter("Missing required parameter: compartmentId");
        }
    }

    /** TIMECREATED sorts descending and DISPLAYNAME ascending unless sortOrder says otherwise. */
    static <T> Comparator<T> order(String sortBy, String sortOrder, Function<T, String> name,
                                   Function<T, String> created) {
        return order(sortBy, sortOrder, name, created, String.CASE_INSENSITIVE_ORDER);
    }

    /** {@link #order}, with names compared by {@code names}. */
    private static <T> Comparator<T> order(String sortBy, String sortOrder, Function<T, String> name,
                                           Function<T, String> created, Comparator<String> names) {
        ComputeRequests.requireEnum(sortBy, Set.of("TIMECREATED", "DISPLAYNAME"), "sortBy");
        ComputeRequests.requireEnum(sortOrder, Set.of("ASC", "DESC"), "sortOrder");
        boolean byName = "DISPLAYNAME".equals(sortBy);
        Comparator<T> order = byName
                ? Comparator.comparing(t -> Objects.toString(name.apply(t), ""), names)
                : Timestamps.byTime(created);
        boolean descending = sortOrder == null ? !byName : "DESC".equals(sortOrder);
        return descending ? order.reversed() : order;
    }

    private void touch(StoredInstance instance) {
        instance.setTimeUpdated(clock.instant().toString());
        instance.setEtag(Etags.newEtag());
        instances.put(instance.getId(), instance);
    }

    private static StoredWorkRequest.Resource resource(String actionType, String id) {
        return WorkRequestService.resource(ENTITY_TYPE, actionType, id, API_PREFIX + "/instances/" + id);
    }

    private static ThreadFactory daemon() {
        return runnable -> {
            Thread thread = new Thread(runnable, "compute-lifecycle");
            thread.setDaemon(true);
            return thread;
        };
    }
}
