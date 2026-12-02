package io.floci.oci.services.compute;

import com.fasterxml.jackson.core.type.TypeReference;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.CompartmentUsage;
import io.floci.oci.core.common.Etags;
import io.floci.oci.core.common.KeyedSerialExecutor;
import io.floci.oci.core.common.NetworkReferences;
import io.floci.oci.core.common.NetworkUsage;
import io.floci.oci.core.common.OciContext;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.common.Ocids;
import io.floci.oci.core.common.RequestContextPropagation;
import io.floci.oci.core.common.Resettable;
import io.floci.oci.core.common.ServiceDescriptor;
import io.floci.oci.core.common.ServiceRegistry;
import io.floci.oci.core.common.Timestamps;
import io.floci.oci.core.storage.StorageBackend;
import io.floci.oci.core.storage.StorageFactory;
import io.floci.oci.core.storage.TenancyAwareStorageBackend;
import io.floci.oci.core.workrequest.StoredWorkRequest;
import io.floci.oci.core.workrequest.WorkRequestService;
import io.floci.oci.services.compute.model.StoredBootVolume;
import io.floci.oci.services.compute.model.StoredBootVolumeAttachment;
import io.floci.oci.services.compute.model.StoredInstance;
import io.floci.oci.services.compute.model.StoredVnicAttachment;
import io.floci.oci.services.identity.IdentityService;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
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
import java.util.function.Function;
import java.util.function.Predicate;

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
    // STOPPING keeps its address: a refused stop returns the instance to RUNNING with the container
    // still up. The metadata service answers RUNNING instances only, so it is never served meanwhile.
    private static final Set<String> NO_CONTAINER_ADDRESS = Set.of("STOPPED", "TERMINATING", "TERMINATED");
    static final List<String> ECHOED_BLOCKS = List.of("launchOptions", "agentConfig", "availabilityConfig",
            "instanceOptions", "platformConfig", "preemptibleInstanceConfig");
    private static final DateTimeFormatter NAME_STAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmm").withZone(ZoneOffset.UTC);

    /** Runs background work inside a request context for one tenancy and region. */
    @FunctionalInterface
    interface PartitionRunner {
        void runAs(String tenancyId, String region, Runnable task);
    }

    /** What LaunchInstance and UpdateInstance return: the body and the work request. */
    public record Changed(StoredInstance instance, String workRequestId) {
    }

    private final StorageBackend<String, StoredInstance> instances;
    private final StorageBackend<String, StoredVnicAttachment> vnicAttachments;
    private final StorageBackend<String, StoredBootVolume> bootVolumes;
    private final StorageBackend<String, StoredBootVolumeAttachment> bootVolumeAttachments;
    private final EmulatorConfig config;
    private final ServiceRegistry serviceRegistry;
    private final WorkRequestService workRequests;
    private final ComputeInstanceManager manager;
    private final OciContext ociContext;
    private final NetworkReferences networkReferences;
    private final Function<String, String> vnicPrivateIp;
    private final Predicate<String> knownAvailabilityDomain;
    private final PartitionRunner partitions;
    private final Clock clock;
    private final KeyedSerialExecutor lifecycle;
    private final ExecutorService ownedLifecycle;
    private final Executor userDataRunner;
    private final Map<String, FutureTask<Void>> userDataRuns = new ConcurrentHashMap<>();

    @Inject
    public ComputeService(StorageFactory storageFactory, EmulatorConfig config, ServiceRegistry serviceRegistry,
                          WorkRequestService workRequests, ComputeInstanceManager manager, OciContext ociContext,
                          Instance<NetworkReferences> networkReferences, ComputeVnics vnics,
                          IdentityService identity, RequestContextPropagation requestContexts) {
        this(storageFactory.create("compute", "compute-instances.json",
                        new TypeReference<Map<String, StoredInstance>>() {}),
                storageFactory.create("compute", "compute-vnic-attachments.json",
                        new TypeReference<Map<String, StoredVnicAttachment>>() {}),
                storageFactory.create("compute", "compute-boot-volumes.json",
                        new TypeReference<Map<String, StoredBootVolume>>() {}),
                storageFactory.create("compute", "compute-boot-volume-attachments.json",
                        new TypeReference<Map<String, StoredBootVolumeAttachment>>() {}),
                config, serviceRegistry, workRequests, manager, ociContext, NetworkReferences.of(networkReferences),
                vnics::privateIp,
                ad -> !config.services().identity().enabled() || identity.isAvailabilityDomain(ad),
                requestContexts::runAs, Clock.systemUTC(), null);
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
                   EmulatorConfig config, ServiceRegistry serviceRegistry, WorkRequestService workRequests,
                   ComputeInstanceManager manager, OciContext ociContext, NetworkReferences networkReferences,
                   Function<String, String> vnicPrivateIp, Predicate<String> knownAvailabilityDomain,
                   PartitionRunner partitions, Clock clock, Executor lifecycle) {
        this.instances = instances;
        this.vnicAttachments = vnicAttachments;
        this.bootVolumes = bootVolumes;
        this.bootVolumeAttachments = bootVolumeAttachments;
        this.config = config;
        this.serviceRegistry = serviceRegistry;
        this.workRequests = workRequests;
        this.manager = manager;
        this.ociContext = ociContext;
        this.networkReferences = networkReferences;
        this.vnicPrivateIp = vnicPrivateIp;
        this.knownAvailabilityDomain = knownAvailabilityDomain;
        this.partitions = partitions;
        this.clock = clock;
        // No thread starts until the first task is submitted, which only real mode does.
        this.ownedLifecycle = lifecycle != null ? null : Executors.newCachedThreadPool(daemon());
        this.userDataRunner = lifecycle != null ? lifecycle : ownedLifecycle;
        this.lifecycle = new KeyedSerialExecutor(userDataRunner);
    }

    void onStart(@Observes StartupEvent ev) {
        serviceRegistry.register(ServiceDescriptor.builder("compute")
                .enabled(config.services().compute().enabled())
                .storageKey("compute")
                .resourceClasses(ComputeController.class, ComputeMetadataController.class)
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

    /** Removes every instance container, then forgets every instance, attachment and boot volume. */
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
        }
        instances.clear();
        vnicAttachments.clear();
        bootVolumes.clear();
        bootVolumeAttachments.clear();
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
        if (sourceRequest != null) {
            String sourceType = ComputeRequests.requireString(sourceRequest, "sourceType", "sourceDetails.sourceType");
            if ("bootVolume".equals(sourceType)) {
                throw OciException.notImplemented("sourceDetails.sourceType bootVolume is not emulated by floci-oci;"
                        + " launch from a platform image");
            }
            if (!"image".equals(sourceType)) {
                throw OciException.invalidParameter("Invalid sourceDetails.sourceType: " + sourceType);
            }
            imageId = ComputeRequests.requireString(sourceRequest, "imageId", "sourceDetails.imageId");
            bootVolumeSize = ComputeRequests.longValue(sourceRequest, "bootVolumeSizeInGBs");
            bootVolumeVpus = ComputeRequests.longValue(sourceRequest, "bootVolumeVpusPerGB");
            sourceDetails.putAll(sourceRequest);
        } else if (imageId == null) {
            throw OciException.missingParameter("Missing required parameter: sourceDetails");
        } else {
            sourceDetails.put("sourceType", "image");
            sourceDetails.put("imageId", imageId);
        }
        String resolvedImageId = imageId;
        ComputeCatalog.Image image = ComputeCatalog.image(imageId, ociContext.realm(), ociContext.regionCode())
                .orElseThrow(() -> OciException.relatedResourceNotAuthorizedOrNotFound(
                        "Authorization failed or requested resource not found: image " + resolvedImageId));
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
        String vnicId = networkReferences.attachVnic(new NetworkReferences.VnicRequest(instance.getId(), compartmentId,
                availabilityDomain, subnetId, ComputeRequests.string(v, "displayName"), hostnameLabel, nsgIds,
                skipCheck instanceof Boolean skip ? skip : null, requestedIp, !instance.isVnicAddressFromWorkload(),
                Boolean.TRUE.equals(assignPublicIp), ComputeRequests.stringMap(v, "freeformTags"),
                ComputeRequests.definedTags(v, "definedTags")));
        instance.setVnicId(vnicId);
        instance.setPrivateIp(vnicPrivateIp.apply(vnicId));
        StoredVnicAttachment vnicAttachment = new StoredVnicAttachment(
                Ocids.generate("vnicattachment", realm, regionCode), instance.getId(), compartmentId,
                availabilityDomain, subnetId, vnicId, null, 0, "ATTACHED", now.toString());
        instance.setVnicAttachmentId(vnicAttachment.id());

        StoredBootVolume bootVolume = new StoredBootVolume(Ocids.generate("bootvolume", realm, regionCode),
                compartmentId, availabilityDomain, instance.getDisplayName() + " (Boot Volume)", imageId,
                bootVolumeSize != null ? bootVolumeSize : ComputeCatalog.DEFAULT_BOOT_VOLUME_GBS,
                bootVolumeVpus != null ? bootVolumeVpus : 10L, "AVAILABLE", now.toString(),
                new LinkedHashMap<>(), new LinkedHashMap<>());
        StoredBootVolumeAttachment bootAttachment = new StoredBootVolumeAttachment(
                Ocids.generate("bootvolumeattachment", realm, regionCode), instance.getId(), bootVolume.id(),
                compartmentId, availabilityDomain, "Remote boot attachment for instance", "ATTACHED", now.toString(),
                now.toString());
        instance.setBootVolumeId(bootVolume.id());
        instance.setBootVolumeAttachmentId(bootAttachment.id());

        List<StoredWorkRequest.Resource> resources = List.of(resource("CREATED", instance.getId()));
        String workRequestId;
        if (realMode()) {
            instance.setLifecycleState("PROVISIONING");
            workRequestId = workRequests.inProgress(WR_SERVICE, "LaunchInstance", compartmentId, resources);
            instance.setWorkRequestId(workRequestId);
        } else {
            instance.setLifecycleState("RUNNING");
            workRequestId = workRequests.succeeded(WR_SERVICE, "LaunchInstance", compartmentId, resources);
        }
        vnicAttachments.put(vnicAttachment.id(), vnicAttachment);
        bootVolumes.put(bootVolume.id(), bootVolume);
        bootVolumeAttachments.put(bootAttachment.id(), bootAttachment);
        instances.put(instance.getId(), instance);
        LOG.infov("launchInstance {0} ({1}) from {2}", instance.getDisplayName(), instance.getId(), image.displayName());
        if (realMode()) {
            String launchWorkRequest = workRequestId;
            submit(instance, () -> runLaunch(instance.getId(), launchWorkRequest));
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

    public ComputeCatalog.Image getImage(String id) {
        return ComputeCatalog.image(id, ociContext.realm(), ociContext.regionCode())
                .orElseThrow(() -> OciException.notAuthorizedOrNotFound(
                        "Authorization failed or requested resource not found: image " + id));
    }

    /**
     * ListImages over the platform images. An image filter on a shape keeps every image when the
     * shape is one floci-oci offers (each image runs on each of them) and none otherwise.
     */
    public List<ComputeCatalog.Image> listImages(String compartmentId, String displayName, String operatingSystem,
                                                 String operatingSystemVersion, String shape, String lifecycleState,
                                                 String sortBy, String sortOrder) {
        requireCompartment(compartmentId);
        ComputeRequests.requireEnum(sortBy, Set.of("TIMECREATED", "DISPLAYNAME"), "sortBy");
        ComputeRequests.requireEnum(sortOrder, Set.of("ASC", "DESC"), "sortOrder");
        boolean byName = "DISPLAYNAME".equals(sortBy);
        Comparator<ComputeCatalog.Image> comparator = byName
                ? Comparator.comparing(ComputeCatalog.Image::displayName, String.CASE_INSENSITIVE_ORDER)
                : Timestamps.<ComputeCatalog.Image>byTime(ComputeCatalog.Image::timeCreated)
                        .thenComparing(ComputeCatalog.Image::displayName);
        boolean descending = sortOrder == null ? !byName : "DESC".equals(sortOrder);
        return ComputeCatalog.IMAGES.stream()
                .filter(i -> displayName == null || displayName.equals(i.displayName()))
                .filter(i -> operatingSystem == null || operatingSystem.equals(i.operatingSystem()))
                .filter(i -> operatingSystemVersion == null || operatingSystemVersion.equals(i.operatingSystemVersion()))
                .filter(i -> shape == null || ComputeCatalog.shape(shape).isPresent())
                .filter(i -> lifecycleState == null || "AVAILABLE".equals(lifecycleState))
                .sorted(descending ? comparator.reversed() : comparator)
                .toList();
    }

    public List<ComputeCatalog.Shape> listShapes(String compartmentId, String imageId, String shape) {
        requireCompartment(compartmentId);
        if (imageId != null && ComputeCatalog.image(imageId, ociContext.realm(), ociContext.regionCode()).isEmpty()) {
            return List.of();
        }
        return ComputeCatalog.SHAPES.stream().filter(s -> shape == null || shape.equals(s.name())).toList();
    }

    // ── Update ─────────────────────────────────────────────────────────────────

    /**
     * UpdateInstanceDetails: names, tags, metadata, the shape and its config, the fault domain and
     * the echoed option blocks. A shape change is recorded; the container keeps the limits it was
     * started with until it is created again.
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
        String workRequestId = workRequests.succeeded(WR_SERVICE, "UpdateInstance", instance.getCompartmentId(),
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
                    return transition(instance, "RUNNING");
                }
                transition(instance, "STARTING");
                submit(instance, () -> runPower(id, "STARTING", "RUNNING", current -> {
                    Optional<String> ip = manager.resume(current);
                    if (ip.isEmpty()) {
                        startContainer(current);
                        return;
                    }
                    recordIp(id, ip.get());
                }));
            }
            case "STOP", "SOFTSTOP" -> {
                if (Set.of("STOPPED", "STOPPING").contains(state)) {
                    return instance;
                }
                requireState(instance, "RUNNING");
                if (!realMode()) {
                    return transition(instance, "STOPPED");
                }
                transition(instance, "STOPPING");
                cancelUserData(id);
                submit(instance, () -> runPower(id, "STOPPING", "STOPPED", manager::stop));
            }
            case "RESET", "SOFTRESET" -> {
                requireState(instance, "RUNNING");
                if (!realMode()) {
                    touch(instance);
                    return instance;
                }
                transition(instance, "STARTING");
                cancelUserData(id);
                submit(instance, () -> runPower(id, "STARTING", "RUNNING", current -> {
                    String ip = manager.restart(current);
                    if (ip != null) {
                        recordIp(id, ip);
                    }
                }));
            }
            default -> throw OciException.notImplemented("Instance action " + action + " is not emulated by floci-oci");
        }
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
        StoredInstance instance = get(id);
        Etags.checkIfMatch(ifMatch, instance.getEtag());
        List<StoredWorkRequest.Resource> resources = List.of(resource("DELETED", id));
        boolean retry = "TERMINATING".equals(instance.getLifecycleState()) && instance.getWorkRequestId() == null;
        if (GONE.contains(instance.getLifecycleState()) && !retry) {
            return workRequests.succeeded(WR_SERVICE, "TerminateInstance", instance.getCompartmentId(), resources);
        }
        boolean preserve = Boolean.TRUE.equals(preserveBootVolume);
        if (!realMode()) {
            markTerminated(instance, preserve);
            return workRequests.succeeded(WR_SERVICE, "TerminateInstance", instance.getCompartmentId(), resources);
        }
        finishPending(instance, "The instance was terminated");
        String workRequestId = workRequests.inProgress(WR_SERVICE, "TerminateInstance", instance.getCompartmentId(),
                resources);
        instance.setWorkRequestId(workRequestId);
        instance.getAttributes().put("preserveBootVolume", preserve);
        transition(instance, "TERMINATING");
        cancelUserData(id);
        submit(instance, () -> runTerminate(id, workRequestId));
        return workRequestId;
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
        try {
            startContainer(current);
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
                markTerminated(instance, false);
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
                transition(instance, "RUNNING");
                workRequests.finish(instance.getTenancyId(), instance.getRegion(), workRequestId, "SUCCEEDED");
            }
        }
        if (!stillWanted) {
            cleanUp(current);
            return;
        }
        startUserData(current);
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

    /** Creates and provisions the container of {@code instance} and records its address and port. */
    private void startContainer(StoredInstance instance) {
        ComputeCatalog.Image image = ComputeCatalog.IMAGES.stream()
                .filter(i -> i.id(ociContext.realm(), ociContext.regionCode()).equals(instance.getImageId()))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("Unknown image " + instance.getImageId()));
        ComputeInstanceManager.Started started = manager.start(instance,
                image, ComputeRequests.map(instance.getAttributes(), "shapeConfig"));
        synchronized (this) {
            instances.get(instance.getId()).ifPresent(stored -> {
                stored.setDockerName(manager.containerName(stored));
                stored.setSshHostPort(started.sshHostPort());
                instances.put(stored.getId(), stored);
            });
            instance.setSshHostPort(started.sshHostPort());
        }
        if (started.privateIp() != null) {
            recordIp(instance.getId(), started.privateIp());
        }
        manager.provision(instance, image.defaultUser(), instance.getMetadata().get("ssh_authorized_keys"));
    }

    /**
     * Runs {@code metadata.user_data} once per instance. It is base64 (LaunchInstanceDetails); a
     * {@code #!} script runs as root, {@code #cloud-config} only on an image that has cloud-init.
     */
    private void runUserData(String id) {
        StoredInstance instance;
        synchronized (this) {
            instance = instances.get(id).orElse(null);
            if (instance == null || !"RUNNING".equals(instance.getLifecycleState()) || instance.isUserDataRan()
                    || instance.getMetadata().get("user_data") == null) {
                return;
            }
            instance.setUserDataRan(true);
            instances.put(id, instance);
        }
        String script = decodeUserData(instance.getMetadata().get("user_data"));
        if (script.startsWith("#!")) {
            manager.runUserData(instance, script);
        } else if (script.startsWith("#cloud-config")) {
            if (manager.hasCloudInit(instance)) {
                LOG.warnv("Compute instance {0}: #cloud-config user_data is left to the image's cloud-init,"
                        + " which floci-oci does not run", id);
            } else {
                LOG.warnv("Compute instance {0}: #cloud-config user_data needs cloud-init, which the image lacks;"
                        + " it was not applied", id);
            }
        } else {
            LOG.warnv("Compute instance {0}: user_data is neither a #! script nor #cloud-config; it was not run", id);
        }
    }

    static String decodeUserData(String value) {
        try {
            return new String(Base64.getDecoder().decode(value.replaceAll("\\s", "")), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return value;
        }
    }

    /** One power transition: {@code work} runs on the container, then the instance takes {@code done}. */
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
                if (failure == null) {
                    instance.setLifecycleDetails(null);
                    transition(instance, done);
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

    @FunctionalInterface
    private interface PowerStep {
        void run(StoredInstance instance);
    }

    private void runTerminate(String id, String workRequestId) {
        StoredInstance current = snapshot(id);
        if (current == null) {
            return;
        }
        RuntimeException failure = null;
        try {
            manager.remove(current);
        } catch (RuntimeException e) {
            LOG.warnv("Could not remove the container of compute instance {0}: {1}", id, e.getMessage());
            failure = e;
        }
        synchronized (this) {
            StoredInstance instance = instances.get(id).orElse(null);
            if (instance == null || !workRequestId.equals(instance.getWorkRequestId())) {
                return;
            }
            instance.setWorkRequestId(null);
            if (failure != null) {
                // The container, its VNIC and its SSH port stay; TerminateInstance can be sent again.
                String message = "The instance container could not be removed: "
                        + Objects.toString(failure.getMessage(), failure.getClass().getSimpleName());
                instance.setLifecycleDetails(message);
                touch(instance);
                workRequests.finish(instance.getTenancyId(), instance.getRegion(), workRequestId, "FAILED",
                        List.of(new StoredWorkRequest.ErrorEntry("InternalServerError", message)));
                return;
            }
            instance.setLifecycleDetails(null);
            markTerminated(instance, Boolean.TRUE.equals(instance.getAttributes().remove("preserveBootVolume")));
            workRequests.finish(instance.getTenancyId(), instance.getRegion(), workRequestId, "SUCCEEDED");
        }
    }

    /** TERMINATED: the VNIC deleted, the attachments DETACHED, the boot volume TERMINATED unless preserved. */
    private void markTerminated(StoredInstance instance, boolean preserveBootVolume) {
        String now = clock.instant().toString();
        networkReferences.detachVnic(instance.getVnicId());
        vnicAttachments.get(instance.getVnicAttachmentId())
                .ifPresent(va -> vnicAttachments.put(va.id(), va.withLifecycleState("DETACHED")));
        bootVolumeAttachments.get(instance.getBootVolumeAttachmentId())
                .ifPresent(ba -> bootVolumeAttachments.put(ba.id(), ba.withLifecycleState("DETACHED", now)));
        if (!preserveBootVolume) {
            bootVolumes.get(instance.getBootVolumeId())
                    .ifPresent(bv -> bootVolumes.put(bv.id(), bv.withLifecycleState("TERMINATED")));
        }
        instance.setTimeTerminated(now);
        transition(instance, "TERMINATED");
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
    }

    private synchronized void resume(String id) {
        StoredInstance instance = instances.get(id).orElse(null);
        if (instance == null) {
            return;
        }
        switch (instance.getLifecycleState()) {
            case "PROVISIONING" -> {
                instance.setLifecycleDetails(INTERRUPTED);
                finishPending(instance, INTERRUPTED);
                markTerminated(instance, false);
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
                transition(instance, "STARTING");
                submit(instance, () -> runPower(id, "STARTING", "RUNNING", current -> {
                    Optional<String> ip = manager.resume(current);
                    if (ip.isEmpty()) {
                        startContainer(current);
                        return;
                    }
                    recordIp(id, ip.get());
                }));
            }
            case "STOPPING" -> submit(instance, () -> runPower(id, "STOPPING", "STOPPED", manager::stop));
            default -> {
                // STOPPED and TERMINATED instances have nothing running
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
                vnicAttachments.delete(instance.getVnicAttachmentId());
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
    private static <T> Comparator<T> order(String sortBy, String sortOrder, Function<T, String> name,
                                           Function<T, String> created) {
        ComputeRequests.requireEnum(sortBy, Set.of("TIMECREATED", "DISPLAYNAME"), "sortBy");
        ComputeRequests.requireEnum(sortOrder, Set.of("ASC", "DESC"), "sortOrder");
        boolean byName = "DISPLAYNAME".equals(sortBy);
        Comparator<T> order = byName
                ? Comparator.comparing(t -> Objects.toString(name.apply(t), ""), String.CASE_INSENSITIVE_ORDER)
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
