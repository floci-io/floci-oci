package io.floci.oci.services.compute;

import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageException;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.NetworkReferences;
import io.floci.oci.core.common.OciContext;
import io.floci.oci.core.common.OciEvents;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.common.docker.ContainerBuilder;
import io.floci.oci.core.common.docker.ContainerLifecycleManager;
import io.floci.oci.core.common.docker.ContainerLifecycleManager.ExecResult;
import io.floci.oci.core.common.docker.ImageCacheService;
import io.floci.oci.core.workrequest.WorkRequestService;
import io.floci.oci.services.compute.model.StoredInstance;
import io.floci.oci.services.compute.model.StoredVolume;
import io.floci.oci.services.compute.model.StoredVolumeAttachment;
import io.floci.oci.services.compute.model.StoredVolumeBackup;
import io.floci.oci.testing.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class VolumeBackupServiceTest {

    private static final String TENANCY = "ocid1.tenancy.oc1..unittesttenancy";
    private static final String COMPARTMENT = "ocid1.compartment.oc1..unittestcompartment";
    private static final String OTHER_COMPARTMENT = "ocid1.compartment.oc1..unittestother";
    private static final String AD = "Floc:US-ASHBURN-AD-1";
    private static final String AD2 = "Floc:US-ASHBURN-AD-2";
    private static final String IMAGE = ComputeCatalog.IMAGES.get(0).id("oc1", "iad");
    private static final long COPIED_BYTES = 5L * 1024 * 1024;

    private final List<OciEvents.Event> events = new ArrayList<>();
    private final Deque<Runnable> waiting = new ArrayDeque<>();
    private final InMemoryStorage<String, StoredInstance> instances = new InMemoryStorage<>();
    private final InMemoryStorage<String, StoredVolume> volumes = new InMemoryStorage<>();
    private final InMemoryStorage<String, StoredVolumeAttachment> attachments = new InMemoryStorage<>();
    private final HookedStorage backups = new HookedStorage();
    private EmulatorConfig config;
    private ComputeInstanceManager manager;
    private VolumeBackupCopier copier;
    private ComputeService compute;
    private VolumeBackupService service;
    private boolean queued;
    private boolean rejecting;

    @BeforeEach
    void setUp() {
        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        lenient().when(config.defaultTenancyId()).thenReturn(TENANCY);
        lenient().when(config.defaultRealm()).thenReturn("oc1");
        lenient().when(config.defaultRegion()).thenReturn("us-ashburn-1");
        lenient().when(config.hostname()).thenReturn(Optional.empty());
        lenient().when(config.services().compute().mock()).thenReturn(false);
        lenient().when(config.services().compute().enabled()).thenReturn(true);
        lenient().when(config.services().compute().terminatedRetentionSeconds()).thenReturn(3600L);
        manager = mock(ComputeInstanceManager.class);
        lenient().when(manager.start(any(), any(), anyMap(), anyList()))
                .thenReturn(new ComputeInstanceManager.Started("172.18.0.9", 12200));
        lenient().when(manager.containerName(any())).thenReturn("floci-oci-compute-x");
        lenient().when(manager.freeze(any())).thenReturn(true);
        copier = mock(VolumeBackupCopier.class);
        lenient().when(copier.backUp(anyString(), anyBoolean(), anyString(), any())).thenAnswer(call -> {
            Consumer<Runnable> whileFrozen = call.getArgument(3);
            whileFrozen.accept(() -> { });
            return COPIED_BYTES;
        });
        useManager(manager);
    }

    /** Services on the same storage: a null manager is mock mode, and a second call a restart. */
    private void useManager(ComputeInstanceManager withManager) {
        NetworkReferences network = mock(NetworkReferences.class);
        lenient().when(network.attachVnic(any())).thenReturn("ocid1.vnic.oc1.iad.unittestvnic");
        compute = new ComputeService(instances, new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), volumes, attachments, new InMemoryStorage<>(), config, null,
                new WorkRequestService(new InMemoryStorage<>(), config), withManager, OciContext.fromConfig(config),
                network, vnicId -> "10.0.1.2", ad -> AD.equalsIgnoreCase(ad) || AD2.equalsIgnoreCase(ad),
                new InMemoryStorage<>(), ad -> Optional.of("us-ashburn-1"),
                (tenancy, region, task) -> task.run(), new MutableClock(), this::execute, events::add);
        service = new VolumeBackupService(backups, compute, copier, config, OciContext.fromConfig(config),
                new MutableClock(), events::add);
    }

    private void execute(Runnable task) {
        if (rejecting) {
            throw new RejectedExecutionException("shut down");
        }
        if (queued) {
            waiting.add(task);
        } else {
            task.run();
        }
    }

    private void runQueued() {
        while (!waiting.isEmpty()) {
            waiting.poll().run();
        }
    }

    private static Map<String, Object> volumeDetails() {
        Map<String, Object> details = new HashMap<>();
        details.put("compartmentId", COMPARTMENT);
        details.put("availabilityDomain", AD);
        details.put("displayName", "data");
        details.put("sizeInGBs", 100);
        return details;
    }

    private static Map<String, Object> restoreDetails(String backupId) {
        Map<String, Object> details = volumeDetails();
        details.remove("sizeInGBs");
        details.put("sourceDetails", Map.of("type", "volumeBackup", "id", backupId));
        return details;
    }

    private String volume() {
        return compute.createVolume(volumeDetails()).getId();
    }

    private String launch() {
        return compute.launch(Map.of("compartmentId", COMPARTMENT, "availabilityDomain", AD,
                "shape", "VM.Standard.E4.Flex", "sourceDetails", Map.of("sourceType", "image", "imageId", IMAGE),
                "createVnicDetails", Map.of("subnetId", "ocid1.subnet.oc1.iad.unittestsubnet"))).instance().getId();
    }

    private void attach(String instanceId, String volumeId, boolean readOnly) {
        compute.attachVolume(Map.of("type", "paravirtualized", "instanceId", instanceId, "volumeId", volumeId,
                "isReadOnly", readOnly));
    }

    private String backUp(String volumeId) {
        return service.create(Map.of("volumeId", volumeId, "displayName", "nightly")).id();
    }

    private String state(String backupId) {
        return service.get(backupId).lifecycleState();
    }

    private String volumeState(String volumeId) {
        return compute.getVolume(volumeId).getLifecycleState();
    }

    private static StoredInstance instance(String id) {
        return argThat(instance -> instance != null && id.equals(instance.getId()));
    }

    private static void refused(int status, String code, Runnable call) {
        OciException e = assertThrows(OciException.class, call::run);
        assertEquals(status, e.getHttpStatus());
        assertEquals(code, e.getCode());
    }

    private List<String> emitted() {
        return events.stream().map(event -> event.eventType().replace("com.oraclecloud.blockvolumes.", "")).toList();
    }

    @Test
    void aBackupIsCreatingUntilItsFilesAreCopied() {
        String volume = volume();
        queued = true;
        events.clear();

        String id = backUp(volume);
        assertTrue(id.startsWith("ocid1.volumebackup.oc1.iad."));
        assertEquals("CREATING", state(id));
        assertEquals(List.of("createvolumebackup.begin"), emitted());
        refused(409, "IncorrectState", () -> service.delete(id, null));
        refused(409, "IncorrectState", () -> service.update(id, Map.of("displayName", "x"), null));
        refused(409, "IncorrectState", () -> service.createVolume(restoreDetails(id)));
        refused(409, "IncorrectState", () -> compute.deleteVolume(volume, null));
        String creatingEtag = service.get(id).etag();

        runQueued();
        StoredVolumeBackup backup = service.get(id);
        assertEquals("AVAILABLE", backup.lifecycleState());
        assertEquals(COPIED_BYTES, backup.usedBytes());
        assertEquals(100L, backup.sizeInGBs());
        assertEquals("INCREMENTAL", backup.type());
        assertEquals(COMPARTMENT, backup.compartmentId());
        assertNotEquals(creatingEtag, backup.etag());
        assertEquals(List.of("createvolumebackup.begin", "createvolumebackup.end"), emitted());
        compute.deleteVolume(volume, null);
        assertEquals("AVAILABLE", state(id), "a backup outlives its volume");
    }

    @Test
    void theInstanceThatWritesToTheVolumeIsPausedDuringTheCopy() {
        String instance = launch();
        String volume = volume();
        attach(instance, volume, false);

        String id = backUp(volume);

        InOrder order = inOrder(manager, copier);
        order.verify(copier).backUp(eq(volume), eq(true), eq(id), any());
        order.verify(manager).freeze(instance(instance));
        order.verify(manager).unfreeze(instance(instance));
        assertEquals("AVAILABLE", state(id));
    }

    @Test
    void anInstanceThatOnlyReadsTheVolumeKeepsRunning() {
        String instance = launch();
        String volume = volume();
        attach(instance, volume, true);

        assertEquals("AVAILABLE", state(backUp(volume)));
        verify(manager, never()).freeze(any());
    }

    @Test
    void aFailedCopyLeavesAFaultyBackupAndNoPausedInstance() {
        String instance = launch();
        String volume = volume();
        attach(instance, volume, false);
        doAnswer(call -> {
            Consumer<Runnable> whileFrozen = call.getArgument(3);
            whileFrozen.accept(() -> {
                throw new IllegalStateException("no space left on device");
            });
            return 0L;
        }).when(copier).backUp(anyString(), anyBoolean(), anyString(), any());
        events.clear();

        String id = backUp(volume);

        assertEquals("FAULTY", state(id));
        verify(manager).unfreeze(instance(instance));
        assertEquals(List.of("createvolumebackup.begin"), emitted());
        refused(409, "IncorrectState", () -> service.createVolume(restoreDetails(id)));
        service.delete(id, null);
        assertEquals("TERMINATED", state(id));
        verify(copier).remove(id);
        compute.detachVolume(attachments.scan(k -> true).getFirst().id(), null);
        compute.deleteVolume(volume, null);
    }

    @Test
    void aStoppedContainerWithTheVolumeStartsAgainOnlyAfterTheCopy() throws Exception {
        String instance = launch();
        String volume = volume();
        attach(instance, volume, false);
        compute.action(instance, "STOP", null);
        clearInvocations(manager);
        when(manager.resume(any())).thenReturn(Optional.of("172.18.0.9"));

        startsOnlyAfterTheCopy(instance, volume);
        verify(manager).resume(any());
    }

    @Test
    void aNewContainerWithTheVolumeStartsOnlyAfterTheCopy() throws Exception {
        String instance = launch();
        String volume = volume();
        compute.action(instance, "STOP", null);
        attach(instance, volume, false);
        clearInvocations(manager);

        startsOnlyAfterTheCopy(instance, volume);
        verify(manager).start(any(), any(), anyMap(), anyList());
    }

    private void startsOnlyAfterTheCopy(String instance, String volume) throws Exception {
        CountDownLatch copying = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        Thread copy = Thread.ofPlatform().start(() -> compute.whileFrozen(volume, () -> {
            copying.countDown();
            await(finish);
        }));
        assertTrue(copying.await(10, TimeUnit.SECONDS));

        Thread start = Thread.ofPlatform().start(() -> compute.action(instance, "START", null));
        start.join(500);
        verify(manager, never()).resume(any());
        verify(manager, never()).start(any(), any(), anyMap(), anyList());

        finish.countDown();
        copy.join(10_000);
        start.join(10_000);
        assertFalse(start.isAlive());
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void aVolumeMadeFromABackupIsProvisioningUntilTheFilesAreInIt() {
        String id = backUp(volume());
        String instance = launch();
        queued = true;
        events.clear();

        StoredVolume restored = service.createVolume(restoreDetails(id));
        assertEquals("PROVISIONING", restored.getLifecycleState());
        assertEquals(100L, restored.getSizeInGBs());
        assertEquals(Map.of("type", "volumeBackup", "id", id), restored.getSourceDetails());
        assertEquals(List.of("createvolume.begin"), emitted());
        refused(409, "IncorrectState", () -> attach(instance, restored.getId(), false));
        refused(409, "IncorrectState", () -> compute.deleteVolume(restored.getId(), null));
        refused(409, "IncorrectState", () -> backUp(restored.getId()));

        runQueued();
        verify(copier).restore(id, restored.getId());
        assertEquals("AVAILABLE", volumeState(restored.getId()));
        assertNotEquals(restored.getEtag(), compute.getVolume(restored.getId()).getEtag());
        assertEquals(List.of("createvolume.begin", "createvolume.end"), emitted());
        attach(instance, restored.getId(), false);
    }

    @Test
    void aRestoredVolumeCanBeLargerAndInAnotherDomainButNotSmaller() {
        String id = backUp(volume());
        Map<String, Object> details = restoreDetails(id);
        details.put("sizeInGBs", 99);
        refused(400, "InvalidParameter", () -> service.createVolume(details));
        details.put("sizeInGBs", 200);
        details.put("availabilityDomain", AD2);

        StoredVolume restored = service.createVolume(details);
        assertEquals(200L, restored.getSizeInGBs());
        assertEquals(AD2, restored.getAvailabilityDomain());
    }

    @Test
    void theDeprecatedVolumeBackupIdNamesTheSourceToo() {
        String id = backUp(volume());
        Map<String, Object> details = volumeDetails();
        details.put("volumeBackupId", id);

        StoredVolume restored = service.createVolume(details);
        verify(copier).restore(id, restored.getId());
        assertEquals(Map.of("type", "volumeBackup", "id", id), restored.getSourceDetails());
    }

    @Test
    void aRestoreThatFailsLeavesAFaultyVolumeThatCanBeDeleted() {
        String id = backUp(volume());
        doThrow(new IllegalStateException("gone")).when(copier).restore(anyString(), anyString());

        String restored = service.createVolume(restoreDetails(id)).getId();
        assertEquals("FAULTY", volumeState(restored));
        compute.deleteVolume(restored, null);
        assertEquals("TERMINATED", volumeState(restored));
    }

    @Test
    void aBackupDeletedRightAfterARestoreWasAskedForIsRemovedAfterIt() {
        String id = backUp(volume());
        queued = true;
        String restored = service.createVolume(restoreDetails(id)).getId();
        service.delete(id, null);
        assertEquals("TERMINATED", state(id));
        refused(400, "RelatedResourceNotAuthorizedOrNotFound", () -> service.createVolume(restoreDetails(id)));

        runQueued();
        InOrder order = inOrder(copier);
        order.verify(copier).restore(id, restored);
        order.verify(copier).remove(id);
        assertEquals("AVAILABLE", volumeState(restored));
    }

    @Test
    void aRestartMakesInterruptedCopiesFaulty() {
        String kept = backUp(volume());
        queued = true;
        String interrupted = backUp(volume());
        String restored = service.createVolume(restoreDetails(kept)).getId();
        waiting.clear();
        queued = false;

        useManager(manager);
        service.onStart(null);

        assertEquals("FAULTY", state(interrupted));
        assertEquals("FAULTY", volumeState(restored));
        assertEquals("AVAILABLE", state(kept));
        verify(copier).remove(interrupted);
        verify(copier).abandonRestore(restored);
        verify(copier, never()).remove(kept);
    }

    @Test
    void aResetForgetsABackupThatWaitsAndRemovesNothingTwice() {
        String deleted = backUp(volume());
        service.delete(deleted, null);
        queued = true;
        String id = backUp(volume());
        clearInvocations(copier);

        service.clear();
        verify(copier).remove(id);
        verify(copier, never()).remove(deleted);
        runQueued();

        verify(copier, times(1)).remove(id);
        verify(copier, never()).backUp(anyString(), anyBoolean(), eq(id), any());
        refused(404, "NotAuthorizedOrNotFound", () -> service.get(id));
    }

    @Test
    void mockModeCopiesNothingAndIsDoneAtOnce() {
        useManager(null);
        String id = backUp(volume());
        assertEquals("AVAILABLE", state(id));
        StoredVolume restored = service.createVolume(restoreDetails(id));
        assertEquals("AVAILABLE", restored.getLifecycleState());
        service.delete(id, null);
        service.clear();
        verifyNoInteractions(copier);
    }

    @Test
    void createRefusesAnUnknownVolumeABadTypeAndRetention() {
        refused(400, "MissingParameter", () -> service.create(Map.of()));
        refused(400, "RelatedResourceNotAuthorizedOrNotFound",
                () -> service.create(Map.of("volumeId", "ocid1.volume.oc1.iad.gone")));
        String volume = volume();
        refused(400, "InvalidParameter", () -> service.create(Map.of("volumeId", volume, "type", "WEEKLY")));
        refused(501, "MethodNotImplemented",
                () -> service.create(Map.of("volumeId", volume, "isPreventDeletionEnabled", true)));
        refused(501, "MethodNotImplemented", () -> service.create(Map.of("volumeId", volume, "retentionPeriod",
                Map.of("retentionTimeAmount", 1, "retentionTimeUnit", "DAYS"))));
        assertTrue(backups.scan(k -> true).isEmpty());
        assertEquals("AVAILABLE", state(service.create(Map.of("volumeId", volume, "type", "FULL",
                "isPreventDeletionEnabled", false, "isRetentionLockEnabled", false)).id()));
    }

    @Test
    void updateMoveAndDeleteKeepTheBackupReadable() {
        String id = backUp(volume());
        String etag = service.get(id).etag();
        events.clear();

        StoredVolumeBackup renamed = service.update(id, Map.of("displayName", "kept",
                "freeformTags", Map.of("env", "prod"), "isRetentionLockEnabled", false), etag);
        assertEquals("kept", renamed.displayName());
        assertEquals(Map.of("env", "prod"), renamed.freeformTags());
        refused(412, "NoEtagMatch", () -> service.update(id, Map.of("displayName", "late"), etag));
        refused(412, "NoEtagMatch", () -> service.delete(id, etag));

        assertEquals(List.of("volume backup " + id), service.resourcesIn(TENANCY, COMPARTMENT));
        service.changeCompartment(id, OTHER_COMPARTMENT);
        assertTrue(service.resourcesIn(TENANCY, COMPARTMENT).isEmpty());
        assertEquals(List.of("volume backup " + id), service.resourcesIn(TENANCY, OTHER_COMPARTMENT));

        service.delete(id, null);
        service.delete(id, null);
        assertEquals("TERMINATED", state(id));
        assertTrue(service.resourcesIn(TENANCY, OTHER_COMPARTMENT).isEmpty());
        assertEquals(List.of("updatevolumebackup", "changevolumebackupcompartment", "deletevolumebackup.begin",
                "deletevolumebackup.end"), emitted());
        verify(copier, times(1)).remove(id);
    }

    @Test
    void listFiltersByVolumeNameAndState() {
        String first = volume();
        String a = backUp(first);
        String b = backUp(volume());
        service.update(b, Map.of("displayName", "weekly"), null);
        service.delete(a, null);

        assertEquals(List.of(a), ids(first, null, null, null));
        assertEquals(List.of(b), ids(null, "weekly", null, null));
        assertEquals(List.of(b), ids(null, null, null, "AVAILABLE"));
        assertEquals(List.of(), ids(null, null, "ocid1.volumebackup.oc1.phx.copied", null));
        assertEquals(List.of(), service.list(OTHER_COMPARTMENT, null, null, null, null, null, null));
    }

    private List<String> ids(String volumeId, String name, String source, String state) {
        return service.list(COMPARTMENT, volumeId, name, source, state, null, null).stream()
                .map(StoredVolumeBackup::id).toList();
    }

    @Test
    void aVolumeCannotBeDeletedBetweenTheChecksAndTheCopyOfItsBackup() {
        String volume = volume();
        List<Integer> answers = new ArrayList<>();
        backups.beforePut = () -> {
            backups.beforePut = () -> { };
            answers.add(assertThrows(OciException.class, () -> compute.deleteVolume(volume, null)).getHttpStatus());
        };

        assertEquals("AVAILABLE", state(backUp(volume)));
        assertEquals(List.of(409), answers);
        compute.deleteVolume(volume, null);
    }

    @Test
    void aBackupThatCannotBeSavedOrStartedLeavesTheVolumeFree() {
        String unsaved = volume();
        backups.beforePut = () -> {
            throw new StorageException("Simulated failed save");
        };
        assertThrows(StorageException.class, () -> backUp(unsaved));
        backups.beforePut = () -> { };
        compute.deleteVolume(unsaved, null);

        String unstarted = volume();
        rejecting = true;
        assertThrows(IllegalStateException.class, () -> backUp(unstarted));
        rejecting = false;
        assertTrue(backups.scan(k -> true).isEmpty());
        compute.deleteVolume(unstarted, null);
    }

    @ParameterizedTest
    @ValueSource(strings = {"delete", "backup", "restart", "reset"})
    void filesDockerDidNotRemoveAreRemovedLater(String occasion) {
        String id = backUp(volume());
        String other = backUp(volume());
        doThrow(new IllegalStateException("volume is in use")).doNothing().when(copier).remove(id);
        service.delete(id, null);
        assertFalse(service.get(id).filesRemoved());

        switch (occasion) {
            case "delete" -> service.delete(other, null);
            case "backup" -> backUp(volume());
            case "restart" -> {
                useManager(manager);
                service.onStart(null);
            }
            default -> service.clear();
        }

        verify(copier, times(2)).remove(id);
        if (!"reset".equals(occasion)) {
            assertTrue(service.get(id).filesRemoved());
            backUp(volume());
            verify(copier, times(2)).remove(id);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aResetLeavesNoDockerVolumeOfABackupThatWaits(boolean computeFirst) {
        FakeDocker docker = useDocker();
        String volume = volume();
        attach(launch(), volume, false);
        queued = true;
        backUp(volume);

        reset(computeFirst, () -> { });
        runQueued();

        assertEquals(Set.of(), docker.volumes);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aBackupThatRunsHalfwayThroughAResetLeavesNoDockerVolume(boolean computeFirst) {
        FakeDocker docker = useDocker();
        String volume = volume();
        attach(launch(), volume, false);
        queued = true;
        backUp(volume);

        reset(computeFirst, this::runQueued);

        assertEquals(Set.of(), docker.volumes);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aResetDuringTheCopyOfABackupLeavesNoDockerVolume(boolean computeFirst) {
        FakeDocker docker = useDocker();
        String volume = volume();
        attach(launch(), volume, false);
        docker.duringCopy = () -> reset(computeFirst, () -> { });

        backUp(volume);

        assertTrue(backups.scan(k -> true).isEmpty());
        assertEquals(Set.of(), docker.volumes);
        assertEquals(Map.of(), docker.mounts);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aResetDuringARestoreLeavesNoDockerVolume(boolean computeFirst) {
        FakeDocker docker = useDocker();
        String volume = volume();
        attach(launch(), volume, false);
        String id = backUp(volume);
        docker.duringCopy = () -> reset(computeFirst, () -> { });

        service.createVolume(restoreDetails(id));

        assertTrue(volumes.scan(k -> true).isEmpty());
        assertEquals(Set.of(), docker.volumes);
        assertEquals(Map.of(), docker.mounts);
    }

    @Test
    void aVolumeThatWasNeverAttachedHasAnEmptyBackup() {
        FakeDocker docker = useDocker();
        String id = backUp(volume());

        assertEquals("AVAILABLE", state(id));
        assertEquals(0, service.get(id).usedBytes());
        assertEquals(Set.of(copier.backupName(id)), docker.volumes, "the volume itself still has no Docker volume");
        assertEquals("AVAILABLE", volumeState(service.createVolume(restoreDetails(id)).getId()));
    }

    @Test
    void aVolumeWhoseFilesAreGoneHasAFaultyBackup() {
        FakeDocker docker = useDocker();
        String attached = volume();
        attach(launch(), attached, false);
        String restored = service.createVolume(restoreDetails(backUp(attached))).getId();
        docker.volumes.clear();

        assertEquals("FAULTY", state(backUp(attached)));
        assertEquals("FAULTY", state(backUp(restored)));
        assertEquals(Set.of(), docker.volumes, "neither volume came back empty");
    }

    private void reset(boolean computeFirst, Runnable between) {
        if (computeFirst) {
            compute.clear();
            between.run();
            service.clear();
        } else {
            service.clear();
            between.run();
            compute.clear();
        }
    }

    /** Runs the services with the real copier on a fake Docker. */
    private FakeDocker useDocker() {
        FakeDocker docker = new FakeDocker();
        when(manager.volumeName(anyString())).thenAnswer(call -> "volume-" + call.getArgument(0));
        doAnswer(call -> {
            docker.remove("volume-" + call.getArgument(0));
            return null;
        }).when(manager).removeVolume(anyString());
        when(manager.start(any(), any(), anyMap(), anyList())).thenAnswer(call -> {
            List<ComputeInstanceManager.VolumeMount> mounts = call.getArgument(3);
            mounts.forEach(mount -> docker.volumes.add("volume-" + mount.volumeId()));
            return new ComputeInstanceManager.Started("172.18.0.9", 12200);
        });
        copier = new VolumeBackupCopier(config, docker.builder(), docker.lifecycle(), mock(ImageCacheService.class),
                manager);
        useManager(manager);
        return docker;
    }

    /** Like Docker, it creates a missing volume a container mounts and removes none that is mounted. */
    private static final class FakeDocker {

        final Set<String> volumes = new TreeSet<>();
        final Map<String, List<String>> mounts = new HashMap<>();
        Runnable duringCopy = () -> { };
        private String name;
        private List<String> mounted;

        void remove(String volume) {
            if (mounts.values().stream().anyMatch(names -> names.contains(volume))) {
                throw new IllegalStateException(volume + " is in use");
            }
            volumes.remove(volume);
        }

        ContainerBuilder builder() {
            ContainerBuilder builder = mock(ContainerBuilder.class);
            ContainerBuilder.Builder spec = mock(ContainerBuilder.Builder.class, call -> {
                if ("withName".equals(call.getMethod().getName())) {
                    name = call.getArgument(0);
                } else if ("withNamedVolume".equals(call.getMethod().getName())) {
                    mounted.add(call.getArgument(0));
                }
                return call.getMethod().getReturnType() == ContainerBuilder.Builder.class ? call.getMock() : null;
            });
            when(builder.newContainer(any())).thenAnswer(call -> {
                mounted = new ArrayList<>();
                return spec;
            });
            return builder;
        }

        ContainerLifecycleManager lifecycle() {
            return mock(ContainerLifecycleManager.class, call -> {
                switch (call.getMethod().getName()) {
                    case "ensureVolume" -> volumes.add(call.getArgument(0));
                    case "deleteVolume" -> remove(call.getArgument(0));
                    case "removeIfExists" -> mounts.remove(call.<String>getArgument(0));
                    case "createAndStart" -> {
                        volumes.addAll(mounted);
                        mounts.put(name, mounted);
                    }
                    case "volumeConfirmedAbsent" -> {
                        return !volumes.contains(call.<String>getArgument(0));
                    }
                    case "exec" -> {
                        duringCopy.run();
                        return mounts.containsKey(call.<String>getArgument(0)) ? new ExecResult(0, "4", "")
                                : new ExecResult(137, "", "killed");
                    }
                    default -> { }
                }
                return null;
            });
        }
    }

    private static final class HookedStorage extends InMemoryStorage<String, StoredVolumeBackup> {

        Runnable beforePut = () -> { };

        @Override
        public synchronized void put(String key, StoredVolumeBackup value) {
            beforePut.run();
            super.put(key, value);
        }
    }
}
