package io.floci.oci.services.compute;

import io.floci.core.json.CoreJackson;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageException;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.NetworkReferences;
import io.floci.oci.core.common.OciContext;
import io.floci.oci.core.common.OciEvents;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.workrequest.WorkRequestService;
import io.floci.oci.services.compute.model.StoredBlockVolumeReplica;
import io.floci.oci.services.compute.model.StoredBootVolume;
import io.floci.oci.services.compute.model.StoredBootVolumeAttachment;
import io.floci.oci.services.compute.model.StoredInstance;
import io.floci.oci.services.compute.model.StoredVnicAttachment;
import io.floci.oci.services.compute.model.StoredVolume;
import io.floci.oci.services.compute.model.StoredVolumeAttachment;
import io.floci.oci.testing.MutableClock;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.*;

class ComputeVolumeServiceTest {

    private static final String TENANCY = "ocid1.tenancy.oc1..unittesttenancy";
    private static final String COMPARTMENT = "ocid1.compartment.oc1..unittestcompartment";
    private static final String AD = "Floc:US-ASHBURN-AD-1";
    private static final String AD2 = "Floc:US-ASHBURN-AD-2";
    private static final String AD3 = "Floc:US-ASHBURN-AD-3";
    private static final String PHX_AD = "Floc:PHX-AD-1";
    private static final String SUBNET = "ocid1.subnet.oc1.iad.unittestsubnet";
    private static final String IMAGE = ComputeCatalog.IMAGES.get(0).id("oc1", "iad");

    private final List<OciEvents.Event> events = new ArrayList<>();
    private EmulatorConfig config;
    private WorkRequestService workRequests;
    private NetworkReferences network;
    private ComputeInstanceManager manager;
    private ComputeService mock;
    private ComputeService real;
    private final FailingSaves<StoredInstance> instances = new FailingSaves<>();
    private final InMemoryStorage<String, StoredVnicAttachment> vnicAttachments = new InMemoryStorage<>();
    private final InMemoryStorage<String, StoredBootVolume> bootVolumes = new InMemoryStorage<>();
    private final InMemoryStorage<String, StoredBootVolumeAttachment> bootVolumeAttachments = new InMemoryStorage<>();
    private final FailingSaves<StoredVolume> volumes = new FailingSaves<>();
    private final FailingSaves<StoredVolumeAttachment> volumeAttachments = new FailingSaves<>();
    private final FailingSaves<StoredBlockVolumeReplica> replicas = new FailingSaves<>();
    // The region requests address; a test switches it to read a replica where it lives.
    private String region = "us-ashburn-1";

    @BeforeEach
    void setUp() {
        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        lenient().when(config.defaultTenancyId()).thenReturn(TENANCY);
        lenient().when(config.defaultRealm()).thenReturn("oc1");
        lenient().when(config.defaultRegion()).thenAnswer(call -> region);
        lenient().when(config.hostname()).thenReturn(Optional.empty());
        lenient().when(config.services().compute().mock()).thenReturn(false);
        lenient().when(config.services().compute().terminatedRetentionSeconds()).thenReturn(3600L);
        workRequests = new WorkRequestService(new InMemoryStorage<>(), config);
        network = mock(NetworkReferences.class);
        lenient().when(network.attachVnic(any())).thenReturn("ocid1.vnic.oc1.iad.unittestvnic");
        manager = mock(ComputeInstanceManager.class);
        lenient().when(manager.start(any(), any(), anyMap(), anyList()))
                .thenReturn(new ComputeInstanceManager.Started("172.18.0.9", 12200));
        lenient().when(manager.containerName(any())).thenReturn("floci-oci-compute-x");
        mock = service(null, network);
        real = service(manager, network);
    }

    private ComputeService service(ComputeInstanceManager withManager, NetworkReferences network) {
        return new ComputeService(instances, vnicAttachments, bootVolumes, bootVolumeAttachments, volumes,
                volumeAttachments, new InMemoryStorage<>(), config, null, workRequests,
                withManager, OciContext.fromConfig(config), network, vnicId -> "10.0.1.2",
                ad -> regionOf(ad).filter(r -> r.equals(region)).isPresent(), replicas,
                ad -> resolver.apply(ad), (tenancy, region, task) -> task.run(),
                new MutableClock(), Runnable::run, events::add);
    }

    /** How the service finds a replica's region: Identity's lookup unless a test swaps it. */
    private Function<String, Optional<String>> resolver = ComputeVolumeServiceTest::regionOf;

    /** The region of one of the caller's availability domains, as Identity answers it. */
    private static Optional<String> regionOf(String ad) {
        if (ad.equalsIgnoreCase(AD) || ad.equalsIgnoreCase(AD2) || ad.equalsIgnoreCase(AD3)) {
            return Optional.of("us-ashburn-1");
        }
        return ad.equalsIgnoreCase(PHX_AD) ? Optional.of("us-phoenix-1") : Optional.empty();
    }

    private static Map<String, Object> launchDetails() {
        Map<String, Object> details = new HashMap<>();
        details.put("compartmentId", COMPARTMENT);
        details.put("availabilityDomain", AD);
        details.put("shape", "VM.Standard.E4.Flex");
        details.put("sourceDetails", Map.of("sourceType", "image", "imageId", IMAGE));
        details.put("createVnicDetails", Map.of("subnetId", SUBNET));
        return details;
    }

    private static Map<String, Object> volumeDetails() {
        Map<String, Object> details = new HashMap<>();
        details.put("compartmentId", COMPARTMENT);
        details.put("availabilityDomain", AD);
        details.put("displayName", "data");
        return details;
    }

    private static Map<String, Object> attach(String instanceId, String volumeId) {
        Map<String, Object> details = new HashMap<>();
        details.put("type", "paravirtualized");
        details.put("instanceId", instanceId);
        details.put("volumeId", volumeId);
        return details;
    }

    private static OciException refused(int status, String code, Runnable call) {
        OciException e = assertThrows(OciException.class, call::run);
        assertEquals(status, e.getHttpStatus());
        assertEquals(code, e.getCode());
        return e;
    }

    private List<String> emitted() {
        return events.stream().map(event -> event.eventType().replace("com.oraclecloud.", "")).toList();
    }

    @Test
    void aVolumeEmitsItsEvents() {
        String id = mock.createVolume(volumeDetails()).getId();
        mock.updateVolume(id, Map.of("displayName", "logs"), null);
        assertThrows(OciException.class, () -> mock.updateVolume(id, Map.of("sizeInGBs", 1), null));
        mock.deleteVolume(id, null);
        mock.deleteVolume(id, null);

        assertEquals(List.of("blockvolumes.createvolume.begin", "blockvolumes.createvolume.end",
                "blockvolumes.updatevolume.begin", "blockvolumes.updatevolume.end",
                "blockvolumes.deletevolume.begin", "blockvolumes.deletevolume.end"), emitted());
        assertEquals(new OciEvents.Event("com.oraclecloud.blockvolumes.updatevolume.end", "BlockVolumes", COMPARTMENT,
                "logs", id, AD, null, null, null), events.get(3));
    }

    @Test
    void aPreservedBootVolumeEmitsItsEvents() {
        StoredInstance instance = mock.launch(launchDetails()).instance();
        mock.terminate(instance.getId(), null, true);
        events.clear();

        mock.updateBootVolume(instance.getBootVolumeId(), Map.of("displayName", "kept"), null);
        mock.deleteBootVolume(instance.getBootVolumeId(), null);

        assertEquals(List.of("blockvolumes.updatebootvolume.begin", "blockvolumes.updatebootvolume.end",
                "blockvolumes.deletebootvolume.begin", "blockvolumes.deletebootvolume.end"), emitted());
        assertEquals("kept", events.getLast().resourceName());
    }

    @Test
    void anAttachmentEmitsItsEventsOnTheInstanceWithoutDetails() {
        StoredInstance instance = mock.launch(launchDetails()).instance();
        String volume = mock.createVolume(volumeDetails()).getId();
        events.clear();

        String attachment = mock.attachVolume(attach(instance.getId(), volume)).attachment().id();
        mock.detachVolume(attachment, null);

        assertEquals(List.of("computeapi.attachvolume.begin", "computeapi.attachvolume.end",
                "computeapi.detachvolume.begin", "computeapi.detachvolume.end"), emitted());
        assertEquals(instance.getId(), events.getFirst().resourceId());
        assertNull(events.getFirst().additionalDetails());
    }

    @Test
    void anAttachmentTheContainerRefusesHasNoEndEvent() {
        StoredInstance instance = real.launch(launchDetails()).instance();
        String volume = real.createVolume(volumeDetails()).getId();
        events.clear();

        String attached = real.attachVolume(attach(instance.getId(), volume)).attachment().id();
        assertEquals(List.of("computeapi.attachvolume.begin", "computeapi.attachvolume.end"), emitted());

        doThrow(new IllegalStateException("refused")).when(manager).commitBootVolume(any());
        events.clear();
        real.detachVolume(attached, null);
        assertEquals("ATTACHED", real.getVolumeAttachment(attached).lifecycleState());
        assertEquals(List.of("computeapi.detachvolume.begin"), emitted());
    }

    @Test
    void createVolumeDefaultsTheSizeAndPerformance() {
        StoredVolume volume = mock.createVolume(volumeDetails());

        assertTrue(volume.getId().startsWith("ocid1.volume.oc1.iad."));
        assertEquals("AVAILABLE", volume.getLifecycleState());
        assertEquals(ComputeService.DEFAULT_VOLUME_GBS, volume.getSizeInGBs());
        assertEquals(10L, volume.getVpusPerGB());
        assertEquals(List.of("volume " + volume.getId()), mock.resourcesIn(TENANCY, COMPARTMENT));
        assertEquals(List.of(volume), mock.listVolumes(COMPARTMENT, AD, "data", "AVAILABLE", null, null));
    }

    @Test
    void createVolumeTakesTheSizeInMegabytes() {
        Map<String, Object> details = volumeDetails();
        details.put("sizeInMBs", 51_300);
        assertEquals(51L, mock.createVolume(details).getSizeInGBs());
    }

    @Test
    void createVolumeRefusesABadSizeAnUnknownDomainAndACloneSource() {
        Map<String, Object> small = volumeDetails();
        small.put("sizeInGBs", 10);
        refused(400, "InvalidParameter", () -> mock.createVolume(small));
        Map<String, Object> vpus = volumeDetails();
        vpus.put("vpusPerGB", 15);
        refused(400, "InvalidParameter", () -> mock.createVolume(vpus));
        Map<String, Object> domain = volumeDetails();
        domain.put("availabilityDomain", "Floc:NOWHERE-AD-9");
        refused(400, "InvalidParameter", () -> mock.createVolume(domain));
        Map<String, Object> clone = volumeDetails();
        clone.put("sourceDetails", Map.of("type", "volume", "id", "ocid1.volume.oc1.iad.other"));
        refused(501, "MethodNotImplemented", () -> mock.createVolume(clone));
    }

    @Test
    void updateVolumeGrowsItAndRefusesToShrinkIt() {
        StoredVolume volume = mock.createVolume(volumeDetails());
        String etag = volume.getEtag();

        StoredVolume updated = mock.updateVolume(volume.getId(), Map.of("sizeInGBs", 2048, "displayName", "big",
                "vpusPerGB", 20), etag).volume();
        assertEquals(2048L, updated.getSizeInGBs());
        assertEquals("big", updated.getDisplayName());
        assertEquals(20L, updated.getVpusPerGB());
        assertNotEquals(etag, updated.getEtag());
        refused(412, "NoEtagMatch", () -> mock.updateVolume(volume.getId(), Map.of(), etag));
        refused(400, "InvalidParameter", () -> mock.updateVolume(volume.getId(), Map.of("sizeInGBs", 100), null));
    }

    @Test
    void mockAttachIsAttachedAtOnceWithTheNextFreeDevice() {
        StoredInstance instance = mock.launch(launchDetails()).instance();
        String first = mock.createVolume(volumeDetails()).getId();
        String second = mock.createVolume(volumeDetails()).getId();

        ComputeService.AttachmentChange a = mock.attachVolume(attach(instance.getId(), first));
        ComputeService.AttachmentChange b = mock.attachVolume(attach(instance.getId(), second));

        assertEquals("ATTACHED", a.attachment().lifecycleState());
        assertEquals("/dev/oracleoci/oraclevdb", a.attachment().device());
        assertEquals("/mnt/oraclevdb", a.attachment().mountPath());
        assertEquals("/dev/oracleoci/oraclevdc", b.attachment().device());
        assertEquals(COMPARTMENT, a.attachment().compartmentId());
        assertEquals("SUCCEEDED", workRequests.get(ComputeService.WR_SERVICE, a.workRequestId()).getStatus());
        assertEquals(List.of(a.attachment(), b.attachment()),
                mock.listVolumeAttachments(COMPARTMENT, AD, instance.getId(), null));
        assertEquals(List.of(b.attachment()), mock.listVolumeAttachments(COMPARTMENT, null, null, second));
    }

    @Test
    void attachRefusesAnAttachedVolumeAUsedDeviceAndAnotherDomain() {
        String one = mock.launch(launchDetails()).instance().getId();
        String two = mock.launch(launchDetails()).instance().getId();
        String volume = mock.createVolume(volumeDetails()).getId();
        mock.attachVolume(attach(one, volume));

        refused(409, "Conflict", () -> mock.attachVolume(attach(two, volume)));
        Map<String, Object> device = attach(one, mock.createVolume(volumeDetails()).getId());
        device.put("device", "/dev/oracleoci/oraclevdb");
        refused(409, "Conflict", () -> mock.attachVolume(device));
        Map<String, Object> badDevice = attach(one, mock.createVolume(volumeDetails()).getId());
        badDevice.put("device", "/dev/sdb");
        refused(400, "InvalidParameter", () -> mock.attachVolume(badDevice));
        Map<String, Object> elsewhere = volumeDetails();
        elsewhere.put("availabilityDomain", AD2);
        String far = mock.createVolume(elsewhere).getId();
        refused(400, "InvalidParameter", () -> mock.attachVolume(attach(one, far)));
        Map<String, Object> nvme = attach(one, far);
        nvme.put("type", "nvme");
        refused(501, "MethodNotImplemented", () -> mock.attachVolume(nvme));
        refused(400, "RelatedResourceNotAuthorizedOrNotFound",
                () -> mock.attachVolume(attach("ocid1.instance.oc1.iad.missing", volume)));
    }

    @Test
    void shareableAttachmentsShareAVolume() {
        String one = mock.launch(launchDetails()).instance().getId();
        String two = mock.launch(launchDetails()).instance().getId();
        String volume = mock.createVolume(volumeDetails()).getId();
        Map<String, Object> first = attach(one, volume);
        first.put("isShareable", true);
        Map<String, Object> second = attach(two, volume);
        second.put("isShareable", true);
        second.put("isReadOnly", true);

        mock.attachVolume(first);
        StoredVolumeAttachment shared = mock.attachVolume(second).attachment();
        assertTrue(shared.shareable());
        assertTrue(shared.readOnly());
    }

    @Test
    void anAttachedVolumeCannotBeDeletedUntilDetached() {
        String instance = mock.launch(launchDetails()).instance().getId();
        String volume = mock.createVolume(volumeDetails()).getId();
        String attachment = mock.attachVolume(attach(instance, volume)).attachment().id();

        refused(409, "IncorrectState", () -> mock.deleteVolume(volume, null));
        mock.detachVolume(attachment, null);
        assertEquals("DETACHED", mock.getVolumeAttachment(attachment).lifecycleState());
        mock.deleteVolume(volume, null);
        assertEquals("TERMINATED", mock.getVolume(volume).getLifecycleState());
        assertFalse(mock.resourcesIn(TENANCY, COMPARTMENT).contains("volume " + volume));
    }

    @Test
    void terminatingAnInstanceDetachesItsVolumes() {
        String instance = mock.launch(launchDetails()).instance().getId();
        String volume = mock.createVolume(volumeDetails()).getId();
        String attachment = mock.attachVolume(attach(instance, volume)).attachment().id();

        mock.terminate(instance, null, false);

        assertEquals("DETACHED", mock.getVolumeAttachment(attachment).lifecycleState());
        mock.deleteVolume(volume, null);
    }

    @Test
    void realAttachToARunningInstanceRecreatesTheContainerWithTheVolumeMounted() {
        String instance = real.launch(launchDetails()).instance().getId();
        String volume = real.createVolume(volumeDetails()).getId();

        ComputeService.AttachmentChange attached = real.attachVolume(attach(instance, volume));

        assertEquals("ATTACHING", attached.attachment().lifecycleState());
        assertEquals("ATTACHED", real.getVolumeAttachment(attached.attachment().id()).lifecycleState());
        assertEquals("SUCCEEDED", workRequests.get(ComputeService.WR_SERVICE, attached.workRequestId()).getStatus());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ComputeInstanceManager.VolumeMount>> mounts = ArgumentCaptor.forClass(List.class);
        InOrder order = inOrder(manager);
        order.verify(manager).commitBootVolume(any());
        order.verify(manager).start(any(), any(), anyMap(), mounts.capture());
        assertEquals(List.of(new ComputeInstanceManager.VolumeMount(volume, "/mnt/oraclevdb", false)),
                mounts.getValue());
        assertEquals(List.of(attached.attachment().id()), real.get(instance).getMountedAttachmentIds());

        String detachWorkRequest = real.detachVolume(attached.attachment().id(), null);
        assertEquals("DETACHED", real.getVolumeAttachment(attached.attachment().id()).lifecycleState());
        assertEquals("SUCCEEDED", workRequests.get(ComputeService.WR_SERVICE, detachWorkRequest).getStatus());
        verify(manager, times(3)).start(any(), any(), anyMap(), mounts.capture());
        assertEquals(List.of(), mounts.getValue());
    }

    @Test
    void aDetachMadeWhileTheContainerIsCreatedWaitsForItsOwnRemount() {
        String instance = real.launch(launchDetails()).instance().getId();
        String first = real.createVolume(volumeDetails()).getId();
        String second = real.createVolume(volumeDetails()).getId();
        String early = real.attachVolume(attach(instance, first)).attachment().id();
        List<String> earlyStateAtItsRemount = new ArrayList<>();
        int[] starts = {0};
        when(manager.start(any(), any(), anyMap(), anyList())).thenAnswer(call -> {
            starts[0]++;
            if (starts[0] == 1) {
                real.detachVolume(early, null);
            } else if (starts[0] == 2) {
                earlyStateAtItsRemount.add(real.getVolumeAttachment(early).lifecycleState());
            }
            return new ComputeInstanceManager.Started("172.18.0.9", 12200);
        });

        real.attachVolume(attach(instance, second));

        assertEquals(List.of("DETACHING"), earlyStateAtItsRemount,
                "the remount that started before the detach does not report it done");
        assertEquals("DETACHED", real.getVolumeAttachment(early).lifecycleState());
    }

    /**
     * Attaches a volume, and while its remount creates the container attaches another one and asks for
     * {@code action}, so that action is accepted before the second remount runs.
     */
    private String attachOvertakenBy(String instance, String action) {
        String first = real.createVolume(volumeDetails()).getId();
        String second = real.createVolume(volumeDetails()).getId();
        List<String> overtaken = new ArrayList<>();
        when(manager.start(any(), any(), anyMap(), anyList())).thenAnswer(call -> {
            if (overtaken.isEmpty()) {
                overtaken.add(real.attachVolume(attach(instance, second)).attachment().id());
                real.action(instance, action, null);
                events.clear();
            }
            return new ComputeInstanceManager.Started("172.18.0.9", 12200);
        });
        real.attachVolume(attach(instance, first));
        return overtaken.getFirst();
    }

    @Test
    void aResetAcceptedBeforeTheRemountMountsTheVolumeItself() {
        String instance = real.launch(launchDetails()).instance().getId();

        String attachment = attachOvertakenBy(instance, "RESET");

        assertEquals("RUNNING", real.get(instance).getLifecycleState());
        assertEquals("ATTACHED", real.getVolumeAttachment(attachment).lifecycleState());
        assertTrue(real.get(instance).getMountedAttachmentIds().contains(attachment));
        verify(manager, never()).restart(any());
        assertEquals(List.of("computeapi.attachvolume.end", "computeapi.attachvolume.end",
                "computeapi.instanceaction.end"), emitted());
    }

    @Test
    void aFailedResetThatOvertookTheRemountHasNoAttachEndEvent() {
        String instance = real.launch(launchDetails()).instance().getId();
        doNothing().doThrow(new IllegalStateException("commit refused")).when(manager).commitBootVolume(any());

        String attachment = attachOvertakenBy(instance, "RESET");

        assertEquals("STOPPED", real.get(instance).getLifecycleState());
        assertEquals("DETACHED", real.getVolumeAttachment(attachment).lifecycleState());
        assertEquals(List.of("computeapi.attachvolume.end"), emitted(), "only the first volume was mounted");
    }

    @Test
    void aStopDockerRefusesDoesNotReportTheVolumeAttached() {
        String instance = real.launch(launchDetails()).instance().getId();
        doThrow(new IllegalStateException("stop refused")).when(manager).stop(any());

        String attachment = attachOvertakenBy(instance, "STOP");

        assertEquals("RUNNING", real.get(instance).getLifecycleState());
        assertEquals("DETACHED", real.getVolumeAttachment(attachment).lifecycleState());
        assertEquals(List.of("computeapi.attachvolume.end"), emitted(), "only the first volume was mounted");
    }

    @Test
    void aRestartAfterTheRemountsContainerStartedFinishesItsPendingChanges() {
        StoredInstance instance = real.launch(launchDetails()).instance();
        String attaching = real.createVolume(volumeDetails()).getId();
        String detaching = real.createVolume(volumeDetails()).getId();
        String attachWorkRequest = workRequests.inProgress(ComputeService.WR_SERVICE, "AttachVolume", COMPARTMENT,
                List.of());
        String detachWorkRequest = workRequests.inProgress(ComputeService.WR_SERVICE, "DetachVolume", COMPARTMENT,
                List.of());
        // floci-oci stopped after the new container started (mounts recorded) and before the settle.
        volumeAttachments.put("va-attaching", new StoredVolumeAttachment("va-attaching", instance.getId(), attaching,
                COMPARTMENT, AD, "paravirtualized", "/dev/oracleoci/oraclevdb", null, false, false, false,
                "/mnt/oraclevdb", "ATTACHING", "2026-12-01T10:00:00Z", attachWorkRequest, false));
        volumeAttachments.put("va-detaching", new StoredVolumeAttachment("va-detaching", instance.getId(), detaching,
                COMPARTMENT, AD, "paravirtualized", "/dev/oracleoci/oraclevdc", null, false, false, false,
                "/mnt/oraclevdc", "DETACHING", "2026-12-01T10:00:00Z", detachWorkRequest, false));
        StoredInstance stored = real.get(instance.getId());
        stored.setMountedAttachmentIds(new ArrayList<>(List.of("va-attaching")));
        instances.put(stored.getId(), stored);
        when(manager.resume(any())).thenReturn(Optional.of("172.18.0.9"));

        real.restartPersisted();

        assertEquals("RUNNING", real.get(instance.getId()).getLifecycleState());
        assertEquals("ATTACHED", real.getVolumeAttachment("va-attaching").lifecycleState());
        assertEquals("DETACHED", real.getVolumeAttachment("va-detaching").lifecycleState());
        assertEquals("SUCCEEDED", workRequests.get(ComputeService.WR_SERVICE, attachWorkRequest).getStatus());
        assertEquals("SUCCEEDED", workRequests.get(ComputeService.WR_SERVICE, detachWorkRequest).getStatus());
        verify(manager, never()).commitBootVolume(any());
        real.detachVolume("va-attaching", null);
    }

    @Test
    void aFailedRemountDetachesTheVolumeAndFailsTheWorkRequest() {
        String instance = real.launch(launchDetails()).instance().getId();
        String volume = real.createVolume(volumeDetails()).getId();
        doThrow(new IllegalStateException("commit refused")).when(manager).commitBootVolume(any());
        when(manager.resume(any())).thenReturn(Optional.of("172.18.0.9"));

        ComputeService.AttachmentChange attached = real.attachVolume(attach(instance, volume));

        assertEquals("DETACHED", real.getVolumeAttachment(attached.attachment().id()).lifecycleState());
        assertEquals("FAILED", workRequests.get(ComputeService.WR_SERVICE, attached.workRequestId()).getStatus());
        assertEquals("RUNNING", real.get(instance).getLifecycleState());
    }

    @Test
    void aVolumeAttachedToAStoppedInstanceIsMountedOnItsNextStart() {
        String instance = real.launch(launchDetails()).instance().getId();
        real.action(instance, "STOP", null);
        String volume = real.createVolume(volumeDetails()).getId();

        StoredVolumeAttachment attachment = real.attachVolume(attach(instance, volume)).attachment();
        assertEquals("ATTACHED", attachment.lifecycleState());
        verify(manager, never()).commitBootVolume(any());

        real.action(instance, "START", null);
        assertEquals("RUNNING", real.get(instance).getLifecycleState());
        verify(manager).commitBootVolume(any());
        verify(manager, never()).resume(any());
        assertEquals(List.of(attachment.id()), real.get(instance).getMountedAttachmentIds());
    }

    @Test
    void aVolumeDetachedFromAStoppedInstanceIsRemovedOnceItsContainerLetsGo() {
        String instance = real.launch(launchDetails()).instance().getId();
        String volume = real.createVolume(volumeDetails()).getId();
        String attachment = real.attachVolume(attach(instance, volume)).attachment().id();
        real.action(instance, "STOP", null);
        real.detachVolume(attachment, null);

        real.deleteVolume(volume, null);

        assertEquals("TERMINATED", real.getVolume(volume).getLifecycleState());
        verify(manager, never()).removeVolume(volume);

        real.action(instance, "START", null);
        verify(manager).removeVolume(volume);
        assertTrue(real.getVolume(volume).isBackingRemoved());
    }

    @Test
    void aRefusedVolumeRemovalIsTriedAgainWhenAContainerChanges() {
        String instance = real.launch(launchDetails()).instance().getId();
        String volume = real.createVolume(volumeDetails()).getId();
        doThrow(new IllegalStateException("volume is in use")).doNothing().when(manager).removeVolume(volume);

        real.deleteVolume(volume, null);
        assertFalse(real.getVolume(volume).isBackingRemoved());

        real.terminate(instance, null, false);
        verify(manager, times(2)).removeVolume(volume);
        assertTrue(real.getVolume(volume).isBackingRemoved());
    }

    @Test
    void aPreservedBootVolumeRelaunchesAnotherInstance() {
        StoredInstance first = mock.launch(launchDetails()).instance();
        String bootVolume = first.getBootVolumeId();
        Map<String, Object> relaunch = launchDetails();
        relaunch.put("sourceDetails", Map.of("sourceType", "bootVolume", "bootVolumeId", bootVolume));
        refused(409, "Conflict", () -> mock.launch(relaunch));
        mock.terminate(first.getId(), null, true);

        StoredInstance second = mock.launch(relaunch).instance();

        assertEquals(bootVolume, second.getBootVolumeId());
        assertEquals(IMAGE, second.getImageId());
        assertEquals("bootVolume", ((Map<?, ?>) second.getAttributes().get("sourceDetails")).get("sourceType"));
        assertEquals(second.getId(), mock.listBootVolumeAttachments(AD, COMPARTMENT, null, bootVolume).stream()
                .filter(ba -> "ATTACHED".equals(ba.lifecycleState())).findFirst().orElseThrow().instanceId());
        Map<String, Object> elsewhere = launchDetails();
        elsewhere.put("availabilityDomain", AD2);
        elsewhere.put("sourceDetails", Map.of("sourceType", "bootVolume", "bootVolumeId", bootVolume));
        refused(400, "InvalidParameter", () -> mock.launch(elsewhere));
    }

    @Test
    void aFailedLaunchFromAPreservedBootVolumeLeavesItAvailable() {
        StoredInstance first = real.launch(launchDetails()).instance();
        real.terminate(first.getId(), null, true);
        Map<String, Object> relaunch = launchDetails();
        relaunch.put("sourceDetails", Map.of("sourceType", "bootVolume", "bootVolumeId", first.getBootVolumeId()));
        when(manager.start(any(), any(), anyMap(), anyList())).thenThrow(new IllegalStateException("start failed"));

        StoredInstance failed = real.launch(relaunch).instance();

        assertEquals("TERMINATED", real.get(failed.getId()).getLifecycleState());
        assertEquals("AVAILABLE", real.getBootVolume(first.getBootVolumeId()).lifecycleState());
        verify(manager, never()).removeBootVolume(first.getBootVolumeId());
        reset(manager);
        when(manager.start(any(), any(), anyMap(), anyList()))
                .thenReturn(new ComputeInstanceManager.Started("172.18.0.9", 12200));
        assertEquals("RUNNING", real.get(real.launch(relaunch).instance().getId()).getLifecycleState(),
                "the boot volume can be launched from again");
    }

    @Test
    void anAbandonedLaunchFromAPreservedBootVolumeLeavesItAvailable() {
        StoredInstance first = mock.launch(launchDetails()).instance();
        mock.terminate(first.getId(), null, true);
        Map<String, Object> relaunch = launchDetails();
        relaunch.put("sourceDetails", Map.of("sourceType", "bootVolume", "bootVolumeId", first.getBootVolumeId()));
        StoredInstance second = mock.launch(relaunch).instance();
        second.setLifecycleState("PROVISIONING");

        real.restartPersisted();

        assertEquals("TERMINATED", real.get(second.getId()).getLifecycleState());
        assertEquals("AVAILABLE", real.getBootVolume(first.getBootVolumeId()).lifecycleState());
    }

    @Test
    void realTerminateCommitsAPreservedBootVolumeAndRemovesAnother() {
        StoredInstance kept = real.launch(launchDetails()).instance();
        StoredInstance dropped = real.launch(launchDetails()).instance();

        real.terminate(kept.getId(), null, true);
        real.terminate(dropped.getId(), null, false);

        verify(manager).commitBootVolume(argThatId(kept.getId()));
        verify(manager).removeBootVolume(dropped.getBootVolumeId());
        verify(manager, never()).removeBootVolume(kept.getBootVolumeId());
    }

    @Test
    void aFailedBootVolumeCommitKeepsThePreservingTerminateRetryable() {
        StoredInstance instance = real.launch(launchDetails()).instance();
        doThrow(new IllegalStateException("disk full")).doNothing().when(manager).commitBootVolume(any());

        String failed = real.terminate(instance.getId(), null, true);

        StoredInstance stuck = real.get(instance.getId());
        assertEquals("TERMINATING", stuck.getLifecycleState());
        assertTrue(stuck.getLifecycleDetails().contains("The boot volume could not be preserved: disk full"));
        assertEquals("FAILED", workRequests.get(ComputeService.WR_SERVICE, failed).getStatus());
        verify(manager, never()).remove(any());

        String retried = real.terminate(instance.getId(), null, true);
        assertEquals("TERMINATED", real.get(instance.getId()).getLifecycleState());
        assertEquals("SUCCEEDED", workRequests.get(ComputeService.WR_SERVICE, retried).getStatus());
        assertEquals("AVAILABLE", real.getBootVolume(instance.getBootVolumeId()).lifecycleState());
        verify(manager).remove(any());
    }

    @Test
    void bootVolumesUpdateAndDeleteOnlyWhenDetached() {
        StoredInstance instance = mock.launch(launchDetails()).instance();
        String id = instance.getBootVolumeId();
        StoredBootVolume before = mock.getBootVolume(id);

        StoredBootVolume grown = mock.updateBootVolume(id, Map.of("sizeInGBs", 100, "displayName", "root"),
                ComputeService.etagOf(before));
        assertEquals(100L, grown.sizeInGBs());
        assertEquals("root", grown.displayName());
        refused(412, "NoEtagMatch", () -> mock.updateBootVolume(id, Map.of(), ComputeService.etagOf(before)));
        refused(400, "InvalidParameter", () -> mock.updateBootVolume(id, Map.of("sizeInGBs", 60), null));
        refused(409, "IncorrectState", () -> mock.deleteBootVolume(id, null));
        assertEquals(List.of(grown), mock.listBootVolumes(AD, COMPARTMENT));

        mock.terminate(instance.getId(), null, true);
        mock.deleteBootVolume(id, null);
        assertEquals("TERMINATED", mock.getBootVolume(id).lifecycleState());
        assertEquals(List.of(), mock.resourcesIn(TENANCY, COMPARTMENT));
    }

    private static StoredInstance argThatId(String id) {
        return argThat(instance -> instance != null && id.equals(instance.getId()));
    }

    // ── Block volume replicas ──────────────────────────────────────────────────

    private static Map<String, Object> replicated(String replicaDomain) {
        Map<String, Object> details = volumeDetails();
        details.put("freeformTags", Map.of("team", "dr"));
        details.put("blockVolumeReplicas", List.of(Map.of("availabilityDomain", replicaDomain)));
        return details;
    }

    @Test
    void aReplicaInAnotherRegionLivesThereAndTakesTheVolumesNameCompartmentAndTags() {
        StoredVolume volume = mock.createVolume(replicated(PHX_AD));

        List<StoredBlockVolumeReplica> listed = mock.replicasOf(volume.getId());
        assertEquals(1, listed.size());
        StoredBlockVolumeReplica replica = listed.get(0);
        assertTrue(replica.id().startsWith("ocid1.blockvolumereplica.oc1.phx."), replica.id());
        assertEquals("us-phoenix-1", replica.region());
        assertEquals(PHX_AD, replica.availabilityDomain());
        assertEquals("AVAILABLE", replica.lifecycleState());
        assertEquals("data", replica.displayName());
        assertEquals(COMPARTMENT, replica.compartmentId());
        assertEquals(Map.of("team", "dr"), replica.freeformTags());
        assertEquals(volume.getId(), replica.blockVolumeId());
        assertEquals(volume.getSizeInGBs(), replica.sizeInGBs());
        assertEquals(replica.timeCreated(), replica.timeLastSynced());

        refused(404, "NotAuthorizedOrNotFound", () -> mock.getBlockVolumeReplica(replica.id()));
        assertEquals(List.of(), mock.listBlockVolumeReplicas(COMPARTMENT, null, null, null, null, null, null));
        region = "us-phoenix-1";
        assertEquals(replica, mock.getBlockVolumeReplica(replica.id()));
        assertEquals(List.of(replica), mock.listBlockVolumeReplicas(COMPARTMENT, PHX_AD, null, "data", "AVAILABLE",
                null, null));
        assertEquals(List.of(), mock.listBlockVolumeReplicas(COMPARTMENT, PHX_AD, null, "other", null, null, null));
        assertEquals(List.of(), mock.listBlockVolumeReplicas(COMPARTMENT, null, "ocid1.volumegroupreplica.x", null,
                null, null, null));
        assertEquals(List.of(), mock.listBlockVolumeReplicas("ocid1.compartment.oc1..other", null, null, null, null,
                null, null));
    }

    @Test
    void aReplicaInAnotherDomainOfTheSameRegionKeepsTheNameItWasGiven() {
        Map<String, Object> details = volumeDetails();
        details.put("blockVolumeReplicas", List.of(Map.of("availabilityDomain", AD3, "displayName", "standby")));
        StoredVolume volume = mock.createVolume(details);

        StoredBlockVolumeReplica replica = mock.replicasOf(volume.getId()).get(0);
        assertTrue(replica.id().startsWith("ocid1.blockvolumereplica.oc1.iad."), replica.id());
        assertEquals("standby", replica.displayName());
        assertEquals(replica, mock.getBlockVolumeReplica(replica.id()));
    }

    @Test
    void createRefusesTwoReplicasAndABadDomainAsOciWordsIt() {
        Map<String, Object> two = volumeDetails();
        two.put("blockVolumeReplicas", List.of(Map.of("availabilityDomain", PHX_AD),
                Map.of("availabilityDomain", PHX_AD, "displayName", "second")));
        assertEquals(ComputeService.TOO_MANY_REPLICAS, refused(400, "InvalidParameter",
                () -> mock.createVolume(two)).getMessage());
        for (Object entry : List.of(Map.of("availabilityDomain", "Xxxx:NOWHERE-AD-1"), Map.of("displayName", "x"),
                Map.of("availabilityDomain", " "), "not-a-replica")) {
            Map<String, Object> bad = volumeDetails();
            bad.put("blockVolumeReplicas", List.of(entry));
            assertEquals(ComputeService.BAD_REPLICA_DOMAIN, refused(400, "InvalidParameter",
                    () -> mock.createVolume(bad)).getMessage(), String.valueOf(entry));
        }
        assertEquals(List.of(), mock.listVolumes(COMPARTMENT, null, null, null, null, null));
        assertEquals(List.of(), replicas.scan(k -> true));
    }

    @Test
    void withIdentityDisabledAReplicaOfAnyNamedDomainLivesInTheRequestsRegionButABlankOneIsRefused() {
        resolver = ad -> Optional.of(region);

        StoredVolume volume = mock.createVolume(replicated("Xxxx:NOWHERE-AD-1"));

        assertEquals(region, mock.replicasOf(volume.getId()).get(0).region());
        Map<String, Object> blank = volumeDetails();
        blank.put("blockVolumeReplicas", List.of(Map.of("availabilityDomain", " ")));
        assertEquals(ComputeService.BAD_REPLICA_DOMAIN, refused(400, "InvalidParameter",
                () -> mock.createVolume(blank)).getMessage());
    }

    @Test
    void removingAReplicaTerminatesItAndAnswersTheVolumeAsItWasBefore() {
        StoredVolume volume = mock.createVolume(replicated(PHX_AD));
        StoredBlockVolumeReplica replica = mock.replicasOf(volume.getId()).get(0);
        String etag = mock.getVolume(volume.getId()).getEtag();

        ComputeService.VolumeAnswer removed = mock.updateVolume(volume.getId(), Map.of("blockVolumeReplicas", List.of()),
                etag);

        assertEquals(List.of(replica), removed.replicas());
        assertEquals(etag, removed.volume().getEtag());
        assertEquals(List.of(), mock.replicasOf(volume.getId()));
        assertNotEquals(etag, mock.getVolume(volume.getId()).getEtag());
        region = "us-phoenix-1";
        assertEquals("TERMINATED", mock.getBlockVolumeReplica(replica.id()).lifecycleState());
        assertEquals(List.of(), mock.listBlockVolumeReplicas(COMPARTMENT, null, null, null, "AVAILABLE", null, null));
    }

    @Test
    void addingAReplicaAnswersTheVolumeAsItWasBeforeAndTheNextReadShowsIt() {
        StoredVolume volume = mock.createVolume(volumeDetails());
        String etag = volume.getEtag();

        ComputeService.VolumeAnswer added = mock.updateVolume(volume.getId(), Map.of("blockVolumeReplicas",
                List.of(Map.of("availabilityDomain", PHX_AD, "displayName", "again")), "displayName", "renamed"), null);

        assertEquals(List.of(), added.replicas());
        assertEquals("data", added.volume().getDisplayName());
        assertEquals(etag, added.volume().getEtag());
        assertEquals("renamed", mock.getVolume(volume.getId()).getDisplayName());
        assertEquals("again", mock.replicasOf(volume.getId()).get(0).displayName());
    }

    @Test
    void anUnchangedReplicaIsNoChangeAndAloneIsRefused() {
        StoredVolume volume = mock.createVolume(replicated(PHX_AD));
        StoredBlockVolumeReplica replica = mock.replicasOf(volume.getId()).get(0);
        List<Map<String, Object>> renamed = List.of(Map.of("availabilityDomain", PHX_AD.toLowerCase(),
                "displayName", "renamed"));

        assertEquals(ComputeService.NOTHING_TO_UPDATE, refused(400, "InvalidParameter",
                () -> mock.updateVolume(volume.getId(), Map.of("blockVolumeReplicas", renamed), null)).getMessage());
        ComputeService.VolumeAnswer kept = mock.updateVolume(volume.getId(), Map.of("blockVolumeReplicas", renamed,
                "displayName", "data2"), null);

        assertEquals("data2", kept.volume().getDisplayName());
        assertEquals(List.of(replica), kept.replicas());
        assertEquals(List.of(replica), mock.replicasOf(volume.getId()));
        mock.updateVolume(volume.getId(), Map.of("displayName", "data3"), null);
        assertEquals(List.of(replica), mock.replicasOf(volume.getId()));
    }

    @Test
    void aReplicaCannotBeReplacedInOneUpdateEvenByOneInTheVolumesOwnDomain() {
        StoredVolume volume = mock.createVolume(replicated(PHX_AD));
        StoredBlockVolumeReplica replica = mock.replicasOf(volume.getId()).get(0);
        String etag = mock.getVolume(volume.getId()).getEtag();
        String exists = "A volume replica " + replica.id() + " already exists for volume " + volume.getId()
                + " in a different Availability Domain.";

        for (String domain : List.of(AD3, AD)) {
            Map<String, Object> replace = Map.of("blockVolumeReplicas", List.of(Map.of("availabilityDomain", domain,
                    "displayName", "second")), "displayName", "renamed");
            assertEquals(exists, refused(409, "Conflict",
                    () -> mock.updateVolume(volume.getId(), replace, null)).getMessage());
        }

        assertEquals(List.of(replica), mock.replicasOf(volume.getId()));
        assertEquals(etag, mock.getVolume(volume.getId()).getEtag());
        assertEquals("data", mock.getVolume(volume.getId()).getDisplayName());
    }

    @Test
    void aReplicaInTheVolumesOwnDomainIsAcceptedByACreateButNotAddedByAnUpdate() {
        StoredVolume created = mock.createVolume(replicated(AD));
        assertEquals(AD, mock.replicasOf(created.getId()).get(0).availabilityDomain());

        StoredVolume plain = mock.createVolume(volumeDetails());
        Map<String, Object> add = Map.of("blockVolumeReplicas", List.of(Map.of("availabilityDomain",
                AD.toLowerCase())));
        assertEquals("Target AD " + AD.toLowerCase() + " cannot be the same as the source volume",
                refused(400, "InvalidParameter", () -> mock.updateVolume(plain.getId(), add, null)).getMessage());
        assertEquals(List.of(), mock.replicasOf(plain.getId()));
        assertEquals(plain.getEtag(), mock.getVolume(plain.getId()).getEtag());
    }

    @Test
    void aReplicaIsReplacedByRemovingItAndThenAddingAnother() {
        StoredVolume volume = mock.createVolume(replicated(PHX_AD));
        StoredBlockVolumeReplica old = mock.replicasOf(volume.getId()).get(0);

        mock.updateVolume(volume.getId(), Map.of("blockVolumeReplicas", List.of()), null);
        mock.updateVolume(volume.getId(), Map.of("blockVolumeReplicas", List.of(Map.of("availabilityDomain", AD3))),
                null);

        StoredBlockVolumeReplica now = mock.replicasOf(volume.getId()).get(0);
        assertEquals(AD3, now.availabilityDomain());
        assertNotEquals(old.id(), now.id());
        assertEquals("TERMINATED", replicas.get(old.id()).orElseThrow().lifecycleState());
    }

    @Test
    void wronglyTypedReplicaFieldsAreRefusedOnACreateAndAnUpdate() {
        Map<String, Object> details = volumeDetails();
        details.put("blockVolumeReplicas", List.of(Map.of("availabilityDomain", PHX_AD, "displayName", 7)));
        assertEquals("displayName must be a string", refused(400, "InvalidParameter",
                () -> mock.createVolume(details)).getMessage());

        StoredVolume volume = mock.createVolume(volumeDetails());
        Map<String, Object> update = Map.of("blockVolumeReplicas", List.of(Map.of("availabilityDomain", PHX_AD,
                "xrrKmsKeyId", Map.of("id", "k"))));
        assertEquals("xrrKmsKeyId must be a string", refused(400, "InvalidParameter",
                () -> mock.updateVolume(volume.getId(), update, null)).getMessage());
        assertEquals(List.of(), mock.replicasOf(volume.getId()));
    }

    @Test
    void aStoredReplicaKeepsNoDerivedLiveField() {
        StoredVolume volume = mock.createVolume(replicated(PHX_AD));
        StoredBlockVolumeReplica replica = mock.replicasOf(volume.getId()).get(0);

        String json = CoreJackson.jsonMapper().writeValueAsString(replica);

        assertFalse(json.contains("\"live\""), json);
        assertTrue(json.contains("\"lifecycleState\""), json);
    }

    @Test
    void replicasByVolumeGroupsTheLiveReplicasOfEveryVolume() {
        StoredVolume first = mock.createVolume(replicated(PHX_AD));
        StoredVolume second = mock.createVolume(replicated(AD3));
        StoredVolume gone = mock.createVolume(replicated(AD2));
        mock.updateVolume(gone.getId(), Map.of("blockVolumeReplicas", List.of()), null);

        Map<String, List<StoredBlockVolumeReplica>> byVolume = mock.replicasByVolume();

        assertEquals(Map.of(first.getId(), mock.replicasOf(first.getId()), second.getId(),
                mock.replicasOf(second.getId())), byVolume);
        assertEquals(PHX_AD, byVolume.get(first.getId()).get(0).availabilityDomain());
    }

    @Test
    void aReplicatedVolumeCannotBeDeletedUntilItsReplicaIsRemoved() {
        StoredVolume volume = mock.createVolume(replicated(PHX_AD));

        OciException e = refused(409, "Conflict", () -> mock.deleteVolume(volume.getId(), null));
        assertEquals("Volume " + volume.getId() + " cannot be deleted while volume replication is enabled. Disable"
                + " volume replication before deleting the volume.", e.getMessage());
        assertEquals("AVAILABLE", mock.getVolume(volume.getId()).getLifecycleState());

        mock.updateVolume(volume.getId(), Map.of("blockVolumeReplicas", List.of()), null);
        mock.deleteVolume(volume.getId(), null);
        assertEquals("TERMINATED", mock.getVolume(volume.getId()).getLifecycleState());
    }

    @Test
    void activatingAReplicaMakesAVolumeOfItsSizeAndKeepsTheReplica() {
        Map<String, Object> details = replicated(PHX_AD);
        details.put("sizeInGBs", 60);
        StoredVolume source = mock.createVolume(details);
        StoredBlockVolumeReplica replica = mock.replicasOf(source.getId()).get(0);
        Map<String, Object> activate = new HashMap<>();
        activate.put("compartmentId", COMPARTMENT);
        activate.put("availabilityDomain", PHX_AD);
        activate.put("sourceDetails", Map.of("type", "blockVolumeReplica", "id", replica.id()));

        refused(404, "NotAuthorizedOrNotFound", () -> mock.createVolume(activate));
        region = "us-phoenix-1";
        StoredVolume activated = mock.createVolume(activate);

        assertTrue(activated.getId().startsWith("ocid1.volume.oc1.phx."), activated.getId());
        assertEquals(60L, activated.getSizeInGBs());
        assertEquals(Map.of("type", "blockVolumeReplica", "id", replica.id()), activated.getSourceDetails());
        assertEquals("AVAILABLE", mock.getBlockVolumeReplica(replica.id()).lifecycleState());
    }

    @Test
    void activationRefusesAnotherDomainASmallerSizeAGoneReplicaAndOtherSources() {
        StoredVolume source = mock.createVolume(replicated(AD3));
        StoredBlockVolumeReplica replica = mock.replicasOf(source.getId()).get(0);
        Map<String, Object> activate = new HashMap<>();
        activate.put("compartmentId", COMPARTMENT);
        activate.put("availabilityDomain", AD);
        activate.put("sourceDetails", Map.of("type", "blockVolumeReplica", "id", replica.id()));
        refused(400, "InvalidParameter", () -> mock.createVolume(activate));

        activate.put("availabilityDomain", AD3.toUpperCase());
        activate.put("sizeInGBs", 100);
        refused(400, "InvalidParameter", () -> mock.createVolume(activate));
        activate.remove("sizeInGBs");
        activate.put("sourceDetails", Map.of("type", "blockVolumeReplica"));
        refused(400, "MissingParameter", () -> mock.createVolume(activate));
        activate.put("sourceDetails", Map.of("type", "volumeBackup", "id", "ocid1.volumebackup.oc1.iad.x"));
        refused(501, "MethodNotImplemented", () -> mock.createVolume(activate));
        Map<String, Object> backup = volumeDetails();
        backup.put("volumeBackupId", "ocid1.volumebackup.oc1.iad.x");
        refused(501, "MethodNotImplemented", () -> mock.createVolume(backup));

        mock.updateVolume(source.getId(), Map.of("blockVolumeReplicas", List.of()), null);
        activate.put("sourceDetails", Map.of("type", "blockVolumeReplica", "id", replica.id()));
        refused(409, "IncorrectState", () -> mock.createVolume(activate));
    }

    @Test
    void listingReplicasNeedsACompartmentWordedAsOciWordsIt() {
        assertEquals("Missing compartmentId", refused(400, "MissingParameter",
                () -> mock.listBlockVolumeReplicas(null, PHX_AD, null, null, null, null, null)).getMessage());
        assertEquals("Missing Parameter", refused(400, "MissingParameter",
                () -> mock.listBlockVolumeReplicas(null, null, null, null, null, null, null)).getMessage());
    }

    @Test
    void aLiveReplicaKeepsItsCompartmentInUseAndAResetForgetsIt() {
        StoredVolume volume = mock.createVolume(replicated(PHX_AD));
        StoredBlockVolumeReplica replica = mock.replicasOf(volume.getId()).get(0);

        assertEquals(List.of("volume " + volume.getId(), "block volume replica " + replica.id()),
                mock.resourcesIn(TENANCY, COMPARTMENT));
        mock.updateVolume(volume.getId(), Map.of("blockVolumeReplicas", List.of()), null);
        assertEquals(List.of("volume " + volume.getId()), mock.resourcesIn(TENANCY, COMPARTMENT));

        mock.clear();
        assertEquals(List.of(), replicas.scan(k -> true));
    }

    @Test
    void aCreateWhoseReplicaCannotBeStoredKeepsNoVolume() {
        replicas.failing = true;
        assertThrows(StorageException.class, () -> mock.createVolume(replicated(PHX_AD)));
        replicas.failing = false;

        assertEquals(List.of(), volumes.scan(k -> true));
        assertEquals(List.of(), replicas.scan(k -> true));
    }

    @Test
    void anUpdateWhoseNewReplicaCannotBeStoredLeavesTheVolumeAsItWas() {
        StoredVolume volume = mock.createVolume(volumeDetails());
        String etag = volume.getEtag();
        long size = volume.getSizeInGBs();

        replicas.failing = true;
        assertThrows(StorageException.class, () -> mock.updateVolume(volume.getId(), Map.of("displayName", "renamed",
                "sizeInGBs", size + 100, "freeformTags", Map.of("k", "v"),
                "blockVolumeReplicas", List.of(Map.of("availabilityDomain", PHX_AD))), etag));
        replicas.failing = false;

        StoredVolume stored = mock.getVolume(volume.getId());
        assertEquals(etag, stored.getEtag());
        assertEquals("data", stored.getDisplayName());
        assertEquals(size, stored.getSizeInGBs());
        assertEquals(Map.of(), stored.getFreeformTags());
        assertEquals(List.of(), replicas.scan(k -> true));
    }

    @Test
    void anUpdateWhoseReplicaRemovalCannotBeStoredKeepsTheVolumeAndItsReplica() {
        StoredVolume volume = mock.createVolume(replicated(PHX_AD));
        StoredBlockVolumeReplica replica = mock.replicasOf(volume.getId()).get(0);
        String etag = mock.getVolume(volume.getId()).getEtag();

        replicas.failing = true;
        assertThrows(StorageException.class, () -> mock.updateVolume(volume.getId(),
                Map.of("displayName", "renamed", "blockVolumeReplicas", List.of()), etag));
        replicas.failing = false;

        StoredVolume stored = mock.getVolume(volume.getId());
        assertEquals(etag, stored.getEtag());
        assertEquals("data", stored.getDisplayName());
        assertEquals(List.of(replica), mock.replicasOf(volume.getId()));
    }

    @Test
    void anUpdateWhoseVolumeCannotBeStoredChangesNothing() {
        StoredVolume volume = mock.createVolume(volumeDetails());
        String etag = volume.getEtag();

        volumes.failing = true;
        assertThrows(StorageException.class, () -> mock.updateVolume(volume.getId(),
                Map.of("displayName", "renamed", "blockVolumeReplicas", List.of(Map.of("availabilityDomain", PHX_AD))),
                etag));
        volumes.failing = false;

        StoredVolume stored = mock.getVolume(volume.getId());
        assertEquals(etag, stored.getEtag());
        assertEquals("data", stored.getDisplayName());
        assertEquals(List.of(), replicas.scan(k -> true));
    }

    @Test
    void listingReplicasMatchesTheNameExactlyAndTheStateInAnyCaseAndSortsNamesCaseSensitively() {
        for (String name : List.of("b-replica", "B-replica", "a-replica")) {
            Map<String, Object> details = replicated(PHX_AD);
            details.put("displayName", name);
            mock.createVolume(details);
        }
        region = "us-phoenix-1";

        assertEquals(List.of("b-replica"), names(mock.listBlockVolumeReplicas(COMPARTMENT, null, null, "b-replica",
                null, null, null)));
        assertEquals(List.of(), names(mock.listBlockVolumeReplicas(COMPARTMENT, null, null, "A-REPLICA",
                null, null, null)));
        assertEquals(3, mock.listBlockVolumeReplicas(COMPARTMENT, null, null, null, "available", null, null).size());
        assertEquals(List.of("B-replica", "a-replica", "b-replica"), names(mock.listBlockVolumeReplicas(COMPARTMENT,
                null, null, null, "Available", "DISPLAYNAME", "ASC")));
        assertEquals(List.of("b-replica", "a-replica", "B-replica"), names(mock.listBlockVolumeReplicas(COMPARTMENT,
                null, null, null, null, "DISPLAYNAME", "DESC")));
    }

    private static List<String> names(List<StoredBlockVolumeReplica> listed) {
        return listed.stream().map(StoredBlockVolumeReplica::displayName).toList();
    }

    private static Map<String, Object> launchCreateEntry(long sizeInGBs) {
        Map<String, Object> create = new HashMap<>();
        create.put("volumeCreationType", "ATTRIBUTES");
        create.put("sizeInGBs", sizeInGBs);
        Map<String, Object> entry = new HashMap<>();
        entry.put("type", "paravirtualized");
        entry.put("launchCreateVolumeDetails", create);
        return entry;
    }

    private static Map<String, Object> launchVolumeEntry(String volumeId) {
        Map<String, Object> entry = new HashMap<>();
        entry.put("type", "paravirtualized");
        entry.put("volumeId", volumeId);
        return entry;
    }

    private ComputeService asyncReal(Executor executor) {
        return new ComputeService(instances, vnicAttachments, bootVolumes, bootVolumeAttachments, volumes,
                volumeAttachments, new InMemoryStorage<>(), config, null, workRequests,
                manager, OciContext.fromConfig(config), network, vnicId -> "10.0.1.2",
                ad -> regionOf(ad).filter(r -> r.equals(region)).isPresent(), replicas,
                ad -> resolver.apply(ad), (tenancy, r, task) -> task.run(),
                new MutableClock(), executor, events::add);
    }

    @Test
    void launchCreatesAndAttachesExistingVolumesTogether() {
        String otherCompartment = "ocid1.compartment.oc1..other";
        StoredVolume existing = mock.createVolume(volumeDetails());
        events.clear();

        Map<String, Object> createDetails = new HashMap<>();
        createDetails.put("volumeCreationType", "ATTRIBUTES");
        createDetails.put("sizeInGBs", 80);
        createDetails.put("compartmentId", otherCompartment);
        createDetails.put("displayName", "created-at-launch");
        createDetails.put("kmsKeyId", "ocid1.key.oc1.iad.k1");
        createDetails.put("vpusPerGB", 20);
        Map<String, Object> createdEntry = new HashMap<>();
        createdEntry.put("type", "service_determined");
        createdEntry.put("displayName", "attach-created");
        createdEntry.put("isReadOnly", false);
        createdEntry.put("isShareable", true);
        createdEntry.put("isPvEncryptionInTransitEnabled", true);
        createdEntry.put("launchCreateVolumeDetails", createDetails);

        Map<String, Object> existingEntry = launchVolumeEntry(existing.getId());
        existingEntry.put("type", "iscsi");
        existingEntry.put("displayName", "attach-existing");
        existingEntry.put("isReadOnly", true);

        Map<String, Object> details = launchDetails();
        details.put("launchVolumeAttachments", List.of(createdEntry, existingEntry));

        StoredInstance instance = mock.launch(details).instance();
        List<StoredVolumeAttachment> attachments = mock.listVolumeAttachments(COMPARTMENT, AD, instance.getId(), null);
        assertEquals(2, attachments.size());

        StoredVolumeAttachment createdAtt = attachments.stream()
                .filter(a -> "attach-created".equals(a.displayName())).findFirst().orElseThrow();
        StoredVolumeAttachment existingAtt = attachments.stream()
                .filter(a -> "attach-existing".equals(a.displayName())).findFirst().orElseThrow();

        assertEquals("paravirtualized", createdAtt.attachmentType());
        assertEquals("ATTACHED", createdAtt.lifecycleState());
        assertNull(createdAtt.workRequestId());
        assertTrue(createdAtt.volumeCreatedDuringLaunch());
        assertTrue(createdAtt.shareable());
        assertFalse(createdAtt.readOnly());
        assertTrue(createdAtt.pvEncryptionInTransitEnabled());
        assertEquals(COMPARTMENT, createdAtt.compartmentId());
        assertEquals(true, ComputeController.volumeAttachmentWire(createdAtt).get("isVolumeCreatedDuringLaunch"));

        StoredVolume createdVolume = mock.getVolume(createdAtt.volumeId());
        assertEquals(otherCompartment, createdVolume.getCompartmentId());
        assertEquals(AD, createdVolume.getAvailabilityDomain());
        assertEquals("created-at-launch", createdVolume.getDisplayName());
        assertEquals(80L, createdVolume.getSizeInGBs());
        assertEquals(20L, createdVolume.getVpusPerGB());
        assertEquals("ocid1.key.oc1.iad.k1", createdVolume.getKmsKeyId());
        assertEquals("AVAILABLE", createdVolume.getLifecycleState());

        assertEquals("iscsi", existingAtt.attachmentType());
        assertEquals(existing.getId(), existingAtt.volumeId());
        assertEquals("ATTACHED", existingAtt.lifecycleState());
        assertNull(existingAtt.workRequestId());
        assertFalse(existingAtt.volumeCreatedDuringLaunch());
        assertTrue(existingAtt.readOnly());
        assertEquals(false, ComputeController.volumeAttachmentWire(existingAtt).get("isVolumeCreatedDuringLaunch"));

        assertEquals(List.of("blockvolumes.createvolume.begin", "blockvolumes.createvolume.end",
                "computeapi.launchinstance.begin", "computeapi.launchinstance.end"), emitted());

        mock.detachVolume(createdAtt.id(), null);
        StoredVolumeAttachment reattached = mock.attachVolume(attach(instance.getId(), createdVolume.getId())).attachment();
        assertFalse(reattached.volumeCreatedDuringLaunch());
        assertEquals(false, ComputeController.volumeAttachmentWire(reattached).get("isVolumeCreatedDuringLaunch"));
    }

    @Test
    void launchCreateVolumeDefaultsCompartmentNameAndVpusFromInstanceAndCreateVolume() {
        Map<String, Object> details = launchDetails();
        details.put("launchVolumeAttachments", List.of(launchCreateEntry(60)));

        StoredInstance instance = mock.launch(details).instance();
        StoredVolumeAttachment attachment = mock.listVolumeAttachments(COMPARTMENT, AD, instance.getId(), null).get(0);
        StoredVolume volume = mock.getVolume(attachment.volumeId());

        assertEquals(COMPARTMENT, volume.getCompartmentId());
        assertEquals(AD, volume.getAvailabilityDomain());
        assertEquals(60L, volume.getSizeInGBs());
        assertEquals(10L, volume.getVpusPerGB());
        assertTrue(volume.getDisplayName().startsWith("volume"));
    }

    @Test
    void launchAssignsAutoDevicesAroundExplicitlyNamedDevices() {
        Map<String, Object> first = launchCreateEntry(50);
        first.put("displayName", "auto-1");
        Map<String, Object> second = launchCreateEntry(50);
        second.put("displayName", "named-b");
        second.put("device", "/dev/oracleoci/oraclevdb");
        Map<String, Object> third = launchCreateEntry(50);
        third.put("displayName", "auto-2");
        Map<String, Object> fourth = launchCreateEntry(50);
        fourth.put("displayName", "named-d");
        fourth.put("device", "/dev/oracleoci/oraclevdd");

        Map<String, Object> details = launchDetails();
        details.put("launchVolumeAttachments", List.of(first, second, third, fourth));

        StoredInstance instance = mock.launch(details).instance();
        Map<String, String> byName = new HashMap<>();
        for (StoredVolumeAttachment att : mock.listVolumeAttachments(COMPARTMENT, AD, instance.getId(), null)) {
            byName.put(att.displayName(), att.device());
        }

        assertEquals("/dev/oracleoci/oraclevdc", byName.get("auto-1"));
        assertEquals("/dev/oracleoci/oraclevdb", byName.get("named-b"));
        assertEquals("/dev/oracleoci/oraclevde", byName.get("auto-2"));
        assertEquals("/dev/oracleoci/oraclevdd", byName.get("named-d"));
    }

    @Test
    void launchRefusalsValidateEverythingBeforeCreatingAnything() {
        StoredVolume existing = mock.createVolume(volumeDetails());
        Map<String, Object> farDetails = volumeDetails();
        farDetails.put("availabilityDomain", AD2);
        StoredVolume otherAd = mock.createVolume(farDetails);
        StoredVolume provisioning = mock.createVolume(volumeDetails());
        provisioning.setLifecycleState("PROVISIONING");
        volumes.put(provisioning.getId(), provisioning);

        StoredInstance holder = mock.launch(launchDetails()).instance();
        StoredVolume busy = mock.createVolume(volumeDetails());
        mock.attachVolume(attach(holder.getId(), busy.getId()));

        int instancesBefore = instances.scan(k -> true).size();
        int vnicsBefore = vnicAttachments.scan(k -> true).size();
        int bootVolumesBefore = bootVolumes.scan(k -> true).size();
        int volumesBefore = volumes.scan(k -> true).size();
        int attachmentsBefore = volumeAttachments.scan(k -> true).size();
        clearInvocations(network);

        Map<String, Object> notAList = launchDetails();
        notAList.put("launchVolumeAttachments", "bad");
        refused(400, "InvalidParameter", () -> mock.launch(notAList));

        Map<String, Object> both = launchCreateEntry(50);
        both.put("volumeId", existing.getId());
        assertLaunchRefused(400, "InvalidParameter", List.of(launchCreateEntry(50), both));

        Map<String, Object> neither = new HashMap<>();
        neither.put("type", "paravirtualized");
        assertLaunchRefused(400, "MissingParameter", List.of(launchCreateEntry(50), neither));

        Map<String, Object> badType = launchCreateEntry(50);
        badType.put("type", "usb");
        assertLaunchRefused(400, "InvalidParameter", List.of(launchCreateEntry(50), badType));

        Map<String, Object> nvme = launchCreateEntry(50);
        nvme.put("type", "nvme");
        assertLaunchRefused(501, "MethodNotImplemented", List.of(launchCreateEntry(50), nvme));

        Map<String, Object> badCreationType = launchCreateEntry(50);
        ((Map<String, Object>) badCreationType.get("launchCreateVolumeDetails")).put("volumeCreationType", "SNAPSHOT");
        assertLaunchRefused(400, "InvalidParameter", List.of(launchCreateEntry(50), badCreationType));

        Map<String, Object> noSize = launchCreateEntry(50);
        ((Map<String, Object>) noSize.get("launchCreateVolumeDetails")).remove("sizeInGBs");
        assertLaunchRefused(400, "MissingParameter", List.of(launchCreateEntry(50), noSize));

        Map<String, Object> tinySize = launchCreateEntry(10);
        assertLaunchRefused(400, "InvalidParameter", List.of(launchCreateEntry(50), tinySize));

        Map<String, Object> badVpus = launchCreateEntry(50);
        ((Map<String, Object>) badVpus.get("launchCreateVolumeDetails")).put("vpusPerGB", 15);
        assertLaunchRefused(400, "InvalidParameter", List.of(launchCreateEntry(50), badVpus));

        assertLaunchRefused(400, "RelatedResourceNotAuthorizedOrNotFound",
                List.of(launchCreateEntry(50), launchVolumeEntry("ocid1.volume.oc1.iad.missing")));

        assertLaunchRefused(400, "InvalidParameter",
                List.of(launchCreateEntry(50), launchVolumeEntry(otherAd.getId())));

        assertLaunchRefused(409, "IncorrectState",
                List.of(launchCreateEntry(50), launchVolumeEntry(provisioning.getId())));

        assertLaunchRefused(409, "Conflict",
                List.of(launchCreateEntry(50), launchVolumeEntry(busy.getId())));

        Map<String, Object> shareableOnBusy = launchVolumeEntry(busy.getId());
        shareableOnBusy.put("isShareable", true);
        assertLaunchRefused(409, "Conflict", List.of(launchCreateEntry(50), shareableOnBusy));

        assertLaunchRefused(409, "Conflict",
                List.of(launchVolumeEntry(existing.getId()), launchVolumeEntry(existing.getId())));

        Map<String, Object> firstShareable = launchVolumeEntry(existing.getId());
        firstShareable.put("isShareable", true);
        assertLaunchRefused(409, "Conflict",
                List.of(firstShareable, launchVolumeEntry(existing.getId())));

        Map<String, Object> badDevice = launchCreateEntry(50);
        badDevice.put("device", "/dev/sdb");
        assertLaunchRefused(400, "InvalidParameter", List.of(launchCreateEntry(50), badDevice));

        Map<String, Object> dup1 = launchCreateEntry(50);
        dup1.put("device", "/dev/oracleoci/oraclevdb");
        Map<String, Object> dup2 = launchCreateEntry(50);
        dup2.put("device", "/dev/oracleoci/oraclevdb");
        assertLaunchRefused(409, "Conflict", List.of(dup1, dup2));

        assertEquals(instancesBefore, instances.scan(k -> true).size());
        assertEquals(vnicsBefore, vnicAttachments.scan(k -> true).size());
        assertEquals(bootVolumesBefore, bootVolumes.scan(k -> true).size());
        assertEquals(volumesBefore, volumes.scan(k -> true).size());
        assertEquals(attachmentsBefore, volumeAttachments.scan(k -> true).size());
        verify(network, never()).attachVnic(any());

        Map<String, Object> secondShareable = launchVolumeEntry(existing.getId());
        secondShareable.put("isShareable", true);
        Map<String, Object> bothShareable = launchDetails();
        bothShareable.put("launchVolumeAttachments", List.of(firstShareable, secondShareable));
        StoredInstance launched = mock.launch(bothShareable).instance();
        assertEquals(2, mock.listVolumeAttachments(COMPARTMENT, AD, launched.getId(), null).size());
    }

    private void assertLaunchRefused(int status, String code, List<Map<String, Object>> attachments) {
        Map<String, Object> details = launchDetails();
        details.put("launchVolumeAttachments", attachments);
        refused(status, code, () -> mock.launch(details));
    }

    @Test
    void launchUndoesEarlierCreationsWhenALaterSaveFails() {
        volumes.failOnCall = 2;
        Map<String, Object> details = launchDetails();
        details.put("launchVolumeAttachments", List.of(launchCreateEntry(50), launchCreateEntry(60)));

        assertThrows(StorageException.class, () -> mock.launch(details));
        volumes.failOnCall = 0;

        verify(network).detachVnic("ocid1.vnic.oc1.iad.unittestvnic");
        assertEquals(List.of(), instances.scan(k -> true));
        assertEquals(List.of(), vnicAttachments.scan(k -> true));
        assertEquals(List.of(), bootVolumes.scan(k -> true));
        assertEquals(List.of(), bootVolumeAttachments.scan(k -> true));
        assertEquals(List.of(), volumes.scan(k -> true));
        assertEquals(List.of(), volumeAttachments.scan(k -> true));

        clearInvocations(network);
        instances.failing = true;
        assertThrows(StorageException.class, () -> mock.launch(details));
        instances.failing = false;

        verify(network).detachVnic("ocid1.vnic.oc1.iad.unittestvnic");
        assertEquals(List.of(), instances.scan(k -> true));
        assertEquals(List.of(), vnicAttachments.scan(k -> true));
        assertEquals(List.of(), bootVolumes.scan(k -> true));
        assertEquals(List.of(), bootVolumeAttachments.scan(k -> true));
        assertEquals(List.of(), volumes.scan(k -> true));
        assertEquals(List.of(), volumeAttachments.scan(k -> true));
    }

    @Test
    void realLaunchMountsLaunchVolumesOnTheFirstContainerOnceAndSettlesAttachingToAttached() throws Exception {
        StoredVolume existing = real.createVolume(volumeDetails());
        events.clear();

        CountDownLatch enteredStart = new CountDownLatch(1);
        CountDownLatch finishStart = new CountDownLatch(1);
        when(manager.start(any(), any(), anyMap(), anyList())).thenAnswer(call -> {
            enteredStart.countDown();
            assertTrue(finishStart.await(5, TimeUnit.SECONDS));
            return new ComputeInstanceManager.Started("172.18.0.9", 12200);
        });

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            ComputeService async = asyncReal(executor);
            Map<String, Object> createdEntry = launchCreateEntry(70);
            createdEntry.put("displayName", "created");
            createdEntry.put("device", "/dev/oracleoci/oraclevdb");
            Map<String, Object> existingEntry = launchVolumeEntry(existing.getId());
            existingEntry.put("displayName", "existing");
            existingEntry.put("device", "/dev/oracleoci/oraclevdc");
            existingEntry.put("isReadOnly", true);

            Map<String, Object> details = launchDetails();
            details.put("launchVolumeAttachments", List.of(createdEntry, existingEntry));

            ComputeService.Changed launched = async.launch(details);
            String instanceId = launched.instance().getId();
            assertEquals("PROVISIONING", launched.instance().getLifecycleState());

            List<StoredVolumeAttachment> immediate = async.listVolumeAttachments(COMPARTMENT, AD, instanceId, null);
            assertEquals(2, immediate.size());
            assertTrue(immediate.stream().allMatch(a -> "ATTACHING".equals(a.lifecycleState())));
            assertTrue(immediate.stream().allMatch(a -> a.workRequestId() == null));

            assertTrue(enteredStart.await(5, TimeUnit.SECONDS));
            finishStart.countDown();

            Awaitility.await().atMost(Duration.ofSeconds(5))
                    .until(() -> "RUNNING".equals(async.get(instanceId).getLifecycleState()));

            List<StoredVolumeAttachment> settled = async.listVolumeAttachments(COMPARTMENT, AD, instanceId, null);
            assertTrue(settled.stream().allMatch(a -> "ATTACHED".equals(a.lifecycleState())));
            StoredVolumeAttachment createdAtt = settled.stream()
                    .filter(a -> "created".equals(a.displayName())).findFirst().orElseThrow();
            assertTrue(createdAtt.volumeCreatedDuringLaunch());

            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<ComputeInstanceManager.VolumeMount>> mounts = ArgumentCaptor.forClass(List.class);
            verify(manager, times(1)).start(any(), any(), anyMap(), mounts.capture());
            verify(manager, never()).commitBootVolume(any());
            assertEquals(List.of(
                    new ComputeInstanceManager.VolumeMount(createdAtt.volumeId(), "/mnt/oraclevdb", false),
                    new ComputeInstanceManager.VolumeMount(existing.getId(), "/mnt/oraclevdc", true)),
                    mounts.getValue());
            assertEquals(2, async.get(instanceId).getMountedAttachmentIds().size());
            assertFalse(emitted().contains("computeapi.attachvolume.end"));
        } finally {
            finishStart.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void aFailedRealLaunchDetachesLaunchVolumesAndLeavesThemFreeToAttachAndDelete() {
        StoredVolume existing = real.createVolume(volumeDetails());
        when(manager.start(any(), any(), anyMap(), anyList())).thenThrow(new IllegalStateException("start failed"));

        Map<String, Object> details = launchDetails();
        details.put("launchVolumeAttachments", List.of(launchCreateEntry(50), launchVolumeEntry(existing.getId())));

        StoredInstance failed = real.launch(details).instance();
        List<StoredVolumeAttachment> attachments = real.listVolumeAttachments(COMPARTMENT, AD, failed.getId(), null);
        assertEquals("TERMINATED", real.get(failed.getId()).getLifecycleState());
        assertEquals(2, attachments.size());
        assertTrue(attachments.stream().allMatch(a -> "DETACHED".equals(a.lifecycleState())));

        String createdVolumeId = attachments.stream()
                .filter(StoredVolumeAttachment::volumeCreatedDuringLaunch).findFirst().orElseThrow().volumeId();
        assertEquals("AVAILABLE", real.getVolume(createdVolumeId).getLifecycleState());
        assertEquals("AVAILABLE", real.getVolume(existing.getId()).getLifecycleState());

        reset(manager);
        when(manager.start(any(), any(), anyMap(), anyList()))
                .thenReturn(new ComputeInstanceManager.Started("172.18.0.9", 12200));
        StoredInstance second = real.launch(launchDetails()).instance();
        real.attachVolume(attach(second.getId(), existing.getId()));
        real.deleteVolume(createdVolumeId, null);
        assertEquals("TERMINATED", real.getVolume(createdVolumeId).getLifecycleState());
    }

    @Test
    void restartWhileLaunchingSettlesLaunchAttachmentsAndFreesTheVolumes() {
        StoredVolume existing = real.createVolume(volumeDetails());
        ComputeService stalled = asyncReal(task -> { });
        Map<String, Object> details = launchDetails();
        details.put("launchVolumeAttachments", List.of(launchCreateEntry(50), launchVolumeEntry(existing.getId())));

        ComputeService.Changed launched = stalled.launch(details);
        String instanceId = launched.instance().getId();
        List<StoredVolumeAttachment> before = stalled.listVolumeAttachments(COMPARTMENT, AD, instanceId, null);
        assertTrue(before.stream().allMatch(a -> "ATTACHING".equals(a.lifecycleState())));

        real.restartPersisted();

        assertEquals("TERMINATED", real.get(instanceId).getLifecycleState());
        assertEquals("FAILED", workRequests.get(ComputeService.WR_SERVICE, launched.workRequestId()).getStatus());
        List<StoredVolumeAttachment> after = real.listVolumeAttachments(COMPARTMENT, AD, instanceId, null);
        assertTrue(after.stream().allMatch(a -> "DETACHED".equals(a.lifecycleState())));

        String createdVolumeId = after.stream()
                .filter(StoredVolumeAttachment::volumeCreatedDuringLaunch).findFirst().orElseThrow().volumeId();
        assertEquals("AVAILABLE", real.getVolume(createdVolumeId).getLifecycleState());
        real.deleteVolume(createdVolumeId, null);
        assertEquals("TERMINATED", real.getVolume(createdVolumeId).getLifecycleState());
    }

    @Test
    void terminatePreservesLaunchCreatedVolumesByDefaultAndWithTrueAndDeletesWithFalse() {
        StoredVolume existing = mock.createVolume(volumeDetails());
        Map<String, Object> launchKeepDefault = launchDetails();
        launchKeepDefault.put("launchVolumeAttachments", List.of(launchCreateEntry(50)));
        StoredInstance instDefault = mock.launch(launchKeepDefault).instance();
        String volDefault = mock.listVolumeAttachments(COMPARTMENT, AD, instDefault.getId(), null).get(0).volumeId();

        mock.terminate(instDefault.getId(), null, false, null);
        assertEquals("AVAILABLE", mock.getVolume(volDefault).getLifecycleState());

        Map<String, Object> launchKeepTrue = launchDetails();
        launchKeepTrue.put("launchVolumeAttachments", List.of(launchCreateEntry(50)));
        StoredInstance instTrue = mock.launch(launchKeepTrue).instance();
        String volTrue = mock.listVolumeAttachments(COMPARTMENT, AD, instTrue.getId(), null).get(0).volumeId();

        mock.terminate(instTrue.getId(), null, false, true);
        assertEquals("AVAILABLE", mock.getVolume(volTrue).getLifecycleState());

        Map<String, Object> launchDelete = launchDetails();
        Map<String, Object> createdKeptDetached = launchCreateEntry(50);
        createdKeptDetached.put("displayName", "detached-first");
        Map<String, Object> createdReattached = launchCreateEntry(50);
        createdReattached.put("displayName", "reattached");
        Map<String, Object> createdDeleted = launchCreateEntry(50);
        createdDeleted.put("displayName", "to-delete");
        launchDelete.put("launchVolumeAttachments", List.of(
                createdDeleted, createdKeptDetached, createdReattached, launchVolumeEntry(existing.getId())));
        StoredInstance instFalse = mock.launch(launchDelete).instance();
        StoredVolume laterAttached = mock.createVolume(volumeDetails());
        mock.attachVolume(attach(instFalse.getId(), laterAttached.getId()));

        List<StoredVolumeAttachment> atts = mock.listVolumeAttachments(COMPARTMENT, AD, instFalse.getId(), null);
        StoredVolumeAttachment toDeleteAtt = atts.stream()
                .filter(a -> "to-delete".equals(a.displayName())).findFirst().orElseThrow();
        StoredVolumeAttachment detachedFirstAtt = atts.stream()
                .filter(a -> "detached-first".equals(a.displayName())).findFirst().orElseThrow();
        StoredVolumeAttachment reattachedAtt = atts.stream()
                .filter(a -> "reattached".equals(a.displayName())).findFirst().orElseThrow();

        mock.detachVolume(detachedFirstAtt.id(), null);
        mock.detachVolume(reattachedAtt.id(), null);
        mock.attachVolume(attach(instFalse.getId(), reattachedAtt.volumeId()));
        events.clear();

        mock.terminate(instFalse.getId(), null, false, false);

        assertEquals("TERMINATED", mock.getVolume(toDeleteAtt.volumeId()).getLifecycleState());
        assertEquals("AVAILABLE", mock.getVolume(detachedFirstAtt.volumeId()).getLifecycleState());
        assertEquals("AVAILABLE", mock.getVolume(reattachedAtt.volumeId()).getLifecycleState());
        assertEquals("AVAILABLE", mock.getVolume(existing.getId()).getLifecycleState());
        assertEquals("AVAILABLE", mock.getVolume(laterAttached.getId()).getLifecycleState());
        assertEquals(List.of("computeapi.terminateinstance.begin", "blockvolumes.deletevolume.begin",
                "blockvolumes.deletevolume.end", "computeapi.terminateinstance.end"), emitted());
    }

    @Test
    void realTerminateDeletesCreatedDataVolumeOnlyAfterRemovingContainerAndSurvivesRestart() {
        StoredVolume existing = real.createVolume(volumeDetails());
        Map<String, Object> details = launchDetails();
        details.put("launchVolumeAttachments", List.of(launchCreateEntry(50), launchVolumeEntry(existing.getId())));
        StoredInstance instance = real.launch(details).instance();
        String createdVol = real.listVolumeAttachments(COMPARTMENT, AD, instance.getId(), null).stream()
                .filter(StoredVolumeAttachment::volumeCreatedDuringLaunch).findFirst().orElseThrow().volumeId();

        real.terminate(instance.getId(), null, false, false);

        assertEquals("TERMINATED", real.getVolume(createdVol).getLifecycleState());
        assertEquals("AVAILABLE", real.getVolume(existing.getId()).getLifecycleState());
        InOrder order = inOrder(manager);
        order.verify(manager).remove(argThatId(instance.getId()));
        order.verify(manager).removeVolume(createdVol);
        verify(manager, never()).removeVolume(existing.getId());

        ComputeService stalled = asyncReal(task -> { });
        Map<String, Object> restartDetails = launchDetails();
        restartDetails.put("launchVolumeAttachments", List.of(launchCreateEntry(50)));
        StoredInstance second = real.launch(restartDetails).instance();
        String secondVol = real.listVolumeAttachments(COMPARTMENT, AD, second.getId(), null).get(0).volumeId();

        stalled.terminate(second.getId(), null, false, false);
        assertEquals("TERMINATING", real.get(second.getId()).getLifecycleState());
        assertEquals("AVAILABLE", real.getVolume(secondVol).getLifecycleState());

        real.restartPersisted();
        assertEquals("TERMINATED", real.get(second.getId()).getLifecycleState());
        assertEquals("TERMINATED", real.getVolume(secondVol).getLifecycleState());
        verify(manager).removeVolume(secondVol);
    }

    @Test
    void terminateWithPreserveFalseKeepsShareableCreatedVolumeStillAttachedToAnotherInstance() {
        Map<String, Object> shareableCreate = launchCreateEntry(50);
        shareableCreate.put("isShareable", true);
        Map<String, Object> details = launchDetails();
        details.put("launchVolumeAttachments", List.of(shareableCreate));

        StoredInstance first = mock.launch(details).instance();
        String sharedVol = mock.listVolumeAttachments(COMPARTMENT, AD, first.getId(), null).get(0).volumeId();

        StoredInstance second = mock.launch(launchDetails()).instance();
        Map<String, Object> secondAttach = attach(second.getId(), sharedVol);
        secondAttach.put("isShareable", true);
        mock.attachVolume(secondAttach);

        mock.terminate(first.getId(), null, false, false);

        assertEquals("TERMINATED", mock.get(first.getId()).getLifecycleState());
        assertEquals("AVAILABLE", mock.getVolume(sharedVol).getLifecycleState());
    }

    /** A store whose puts fail while {@code failing} is set, keeping the previous value as a failed save does. */
    private static final class FailingSaves<V> extends InMemoryStorage<String, V> {

        boolean failing;
        int failOnCall;
        private int puts;

        @Override
        public synchronized void put(String key, V value) {
            puts++;
            if (failing || (failOnCall > 0 && puts == failOnCall)) {
                throw new StorageException("Simulated failed save of " + key);
            }
            super.put(key, value);
        }
    }
}
