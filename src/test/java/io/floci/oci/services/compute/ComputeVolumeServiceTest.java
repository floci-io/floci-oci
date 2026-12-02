package io.floci.oci.services.compute;

import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.NetworkReferences;
import io.floci.oci.core.common.OciContext;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.storage.InMemoryStorage;
import io.floci.oci.core.workrequest.WorkRequestService;
import io.floci.oci.services.compute.model.StoredBootVolume;
import io.floci.oci.services.compute.model.StoredBootVolumeAttachment;
import io.floci.oci.services.compute.model.StoredInstance;
import io.floci.oci.services.compute.model.StoredVnicAttachment;
import io.floci.oci.services.compute.model.StoredVolume;
import io.floci.oci.services.compute.model.StoredVolumeAttachment;
import io.floci.oci.testing.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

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
    private static final String SUBNET = "ocid1.subnet.oc1.iad.unittestsubnet";
    private static final String IMAGE = ComputeCatalog.IMAGES.get(0).id("oc1", "iad");

    private EmulatorConfig config;
    private WorkRequestService workRequests;
    private ComputeInstanceManager manager;
    private ComputeService mock;
    private ComputeService real;
    // Shared by both services, so a test can make state in mock mode and recover it in real mode.
    private final InMemoryStorage<String, StoredInstance> instances = new InMemoryStorage<>();
    private final InMemoryStorage<String, StoredVnicAttachment> vnicAttachments = new InMemoryStorage<>();
    private final InMemoryStorage<String, StoredBootVolume> bootVolumes = new InMemoryStorage<>();
    private final InMemoryStorage<String, StoredBootVolumeAttachment> bootVolumeAttachments = new InMemoryStorage<>();
    private final InMemoryStorage<String, StoredVolume> volumes = new InMemoryStorage<>();
    private final InMemoryStorage<String, StoredVolumeAttachment> volumeAttachments = new InMemoryStorage<>();

    @BeforeEach
    void setUp() {
        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        lenient().when(config.defaultTenancyId()).thenReturn(TENANCY);
        lenient().when(config.defaultRealm()).thenReturn("oc1");
        lenient().when(config.defaultRegion()).thenReturn("us-ashburn-1");
        lenient().when(config.hostname()).thenReturn(Optional.empty());
        lenient().when(config.services().compute().mock()).thenReturn(false);
        lenient().when(config.services().compute().terminatedRetentionSeconds()).thenReturn(3600L);
        workRequests = new WorkRequestService(new InMemoryStorage<>(), config);
        NetworkReferences network = mock(NetworkReferences.class);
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
                ad -> ad.equalsIgnoreCase(AD) || ad.equalsIgnoreCase(AD2), (tenancy, region, task) -> task.run(),
                new MutableClock(), Runnable::run);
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
                "vpusPerGB", 20), etag);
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
                "/mnt/oraclevdb", "ATTACHING", "2026-12-01T10:00:00Z", attachWorkRequest));
        volumeAttachments.put("va-detaching", new StoredVolumeAttachment("va-detaching", instance.getId(), detaching,
                COMPARTMENT, AD, "paravirtualized", "/dev/oracleoci/oraclevdc", null, false, false, false,
                "/mnt/oraclevdc", "DETACHING", "2026-12-01T10:00:00Z", detachWorkRequest));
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
}
