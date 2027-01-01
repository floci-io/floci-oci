package io.floci.oci.services.mysql;

import io.floci.core.storage.InMemoryStorage;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.NetworkReferences;
import io.floci.oci.core.common.OciContext;
import io.floci.oci.core.common.OciEvents;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.oci.core.workrequest.StoredWorkRequest;
import io.floci.oci.core.workrequest.WorkRequestService;
import io.floci.oci.services.mysql.model.StoredMysqlBackup;
import io.floci.oci.services.mysql.model.StoredMysqlDbSystem;
import io.floci.oci.testing.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Backups and restores through the two services that share them: the records, and the DB system's lifecycle. */
class MysqlBackupsServiceTest {

    private static final String TENANCY = "ocid1.tenancy.oc1..mysqlbackupstenancy";
    private static final String COMPARTMENT = "ocid1.compartment.oc1..mysqlbackups";
    private static final String OTHER_COMPARTMENT = "ocid1.compartment.oc1..mysqlbackupsother";
    private static final long GIBIBYTE = 1024L * 1024 * 1024;
    private static final MysqlBackupsService.Filter EVERYTHING = filter(null, null, null);

    /** One emulator: its two services over the shared stores, with the lifecycle worker the test gives it. */
    private record Emulator(MysqlService systems, MysqlBackupsService backups) {
    }

    private EmulatorConfig config;
    private InMemoryStorage<String, StoredMysqlDbSystem> systemStore;
    private InMemoryStorage<String, StoredMysqlBackup> backupStore;
    private WorkRequestService workRequests;
    private MysqlContainerManager containers;
    private MutableClock clock;
    private final List<OciEvents.Event> events = new ArrayList<>();
    private final List<String> partitions = new ArrayList<>();
    private final List<Runnable> queued = new ArrayList<>();
    private Emulator mock;
    private Emulator real;
    private Emulator deferred;

    @BeforeEach
    void setUp() {
        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        lenient().when(config.defaultTenancyId()).thenReturn(TENANCY);
        lenient().when(config.defaultRealm()).thenReturn("oc1");
        lenient().when(config.defaultRegion()).thenReturn("us-ashburn-1");
        lenient().when(config.hostname()).thenReturn(Optional.empty());
        lenient().when(config.services().mysql().readyTimeoutSeconds()).thenReturn(180);
        systemStore = new InMemoryStorage<>();
        backupStore = new InMemoryStorage<>();
        workRequests = new WorkRequestService(new InMemoryStorage<>(), config);
        clock = new MutableClock();
        containers = mock(MysqlContainerManager.class);
        lenient().when(containers.containerName(any())).thenAnswer(call -> "mysql-" + call.getArgument(0));
        lenient().when(containers.volumeName(any())).thenAnswer(call -> "mysql-vol-" + call.getArgument(0));
        lenient().when(containers.backupVolumeName(any())).thenAnswer(call -> "mysql-backup-" + call.getArgument(0));
        lenient().when(containers.clientEndpoint(any())).thenReturn(new EndpointInfo("localhost", 13306));
        lenient().when(containers.isRunning(any())).thenReturn(true);
        lenient().when(containers.probeReady(any())).thenReturn(true);
        lenient().when(containers.backup(any(), any(), anyBoolean())).thenReturn(2 * GIBIBYTE + 1);
        mock = emulator(null, Runnable::run);
        real = emulator(containers, Runnable::run);
        deferred = emulator(containers, queued::add);
    }

    private Emulator emulator(MysqlContainerManager manager, Executor lifecycle) {
        OciContext context = OciContext.fromConfig(config);
        MysqlBackupsService backups = new MysqlBackupsService(backupStore, config, workRequests, manager, context,
                clock, events::add);
        MysqlService systems = new MysqlService(systemStore, config, null, workRequests, manager,
                new MysqlConfigurationsService(new InMemoryStorage<>(), context, clock), backups, context,
                NetworkReferences.NONE, clock, lifecycle, events::add, (tenancy, region, task) -> {
                    partitions.add(tenancy + "/" + region);
                    task.run();
                });
        return new Emulator(systems, backups);
    }

    private static Map<String, Object> systemDetails() {
        Map<String, Object> details = new HashMap<>();
        details.put("compartmentId", COMPARTMENT);
        details.put("shapeName", "MySQL.2");
        details.put("subnetId", "ocid1.subnet.oc1.iad.mysqlbackups");
        details.put("displayName", "orders-db");
        details.put("mysqlVersion", "8.4.3");
        details.put("dataStorageSizeInGBs", 80);
        details.put("adminUsername", "adminUser");
        details.put("adminPassword", "BEstrO0ng_#11");
        details.put("availabilityDomain", "Floc:US-ASHBURN-AD-1");
        return details;
    }

    private static Map<String, Object> restoreDetails(String backupId) {
        return new HashMap<>(Map.of("compartmentId", COMPARTMENT, "shapeName", "MySQL.4",
                "subnetId", "ocid1.subnet.oc1.iad.mysqlbackups",
                "source", Map.of("sourceType", "BACKUP", "backupId", backupId)));
    }

    private static MysqlBackupsService.Filter filter(String lifecycleState, String displayName, String creationType) {
        return new MysqlBackupsService.Filter(null, lifecycleState, null, displayName, null, null, null, creationType);
    }

    private StoredMysqlDbSystem activeSystem() {
        String id = real.systems().createDbSystem(systemDetails()).system().getId();
        real.systems().pollReadiness();
        assertEquals("ACTIVE", state(id));
        events.clear();
        partitions.clear();
        return real.systems().getDbSystem(id);
    }

    private static MysqlBackupsService.Created backUp(Emulator emulator, StoredMysqlDbSystem system, String name) {
        return emulator.systems().createBackup(Map.of("dbSystemId", system.getId(), "displayName", name));
    }

    private String state(String dbSystemId) {
        return real.systems().getDbSystem(dbSystemId).getLifecycleState();
    }

    private StoredMysqlBackup backup(String backupId) {
        return real.backups().getBackup(backupId);
    }

    private StoredWorkRequest workRequest(String id) {
        return workRequests.get(MysqlService.WR_SERVICE, id);
    }

    private static OciException refused(Runnable request) {
        return assertThrows(OciException.class, request::run);
    }

    // ── Create ─────────────────────────────────────────────────────────────────

    @Test
    void aMockBackupIsActiveAtOnceWithTheDocumentedDefaults() {
        StoredMysqlDbSystem system = mock.systems().createDbSystem(systemDetails()).system();

        MysqlBackupsService.Created created = mock.systems().createBackup(Map.of("dbSystemId", system.getId()));

        Map<String, Object> wire = created.backup().toWire();
        assertTrue(((String) wire.get("id")).startsWith("ocid1.mysqlbackup.oc1.iad."));
        assertTrue(((String) wire.get("displayName")).matches("mysqlbackup\\d{14}"), wire.toString());
        assertEquals("ACTIVE", wire.get("lifecycleState"));
        assertEquals("INCREMENTAL", wire.get("backupType"));
        assertEquals("MANUAL", wire.get("creationType"));
        assertEquals("ENABLED", wire.get("softDelete"));
        assertEquals(365, wire.get("retentionInDays"));
        assertEquals(COMPARTMENT, wire.get("compartmentId"));
        assertEquals("8.4.3", wire.get("mysqlVersion"));
        assertEquals("MySQL.2", wire.get("shapeName"));
        assertEquals(80, wire.get("dataStorageSizeInGBs"));
        Map<?, ?> snapshot = (Map<?, ?>) wire.get("dbSystemSnapshot");
        assertEquals("orders-db", snapshot.get("displayName"));
        assertEquals("adminUser", snapshot.get("adminUsername"));
        assertEquals("us-ashburn-1", snapshot.get("region"));
        StoredWorkRequest request = workRequest(created.workRequestId());
        assertEquals("CREATE_BACKUP", request.getOperationType());
        assertEquals("SUCCEEDED", request.getStatus());
        assertEquals("ACTIVE", mock.systems().getDbSystem(system.getId()).getLifecycleState());
    }

    @Test
    void aSystemIsUpdatingWhileItsDataIsCopiedAndTakesNoOtherOperation() {
        StoredMysqlDbSystem system = activeSystem();

        MysqlBackupsService.Created created = backUp(deferred, system, "nightly");
        String backupId = created.backup().getId();

        assertEquals("UPDATING", state(system.getId()));
        assertEquals("CREATING", backup(backupId).getLifecycleState());
        assertEquals("IN_PROGRESS", workRequest(created.workRequestId()).getStatus());
        assertEquals("IncorrectState", refused(() -> backUp(deferred, system, "second")).getCode());
        assertEquals("IncorrectState", refused(() -> deferred.systems().deleteBackup(backupId, null)).getCode());
        assertEquals("RelatedResourceNotAuthorizedOrNotFound",
                refused(() -> deferred.systems().createDbSystem(restoreDetails(backupId))).getCode());

        queued.removeFirst().run();

        verify(containers).backup(any(), eq("mysql-backup-" + backupId), eq(true));
        assertEquals("ACTIVE", state(system.getId()));
        assertEquals("ACTIVE", backup(backupId).getLifecycleState());
        assertEquals(3, backup(backupId).getBackupSizeInGBs(), "rounded up to whole gibibytes");
        assertEquals("SUCCEEDED", workRequest(created.workRequestId()).getStatus());
    }

    @Test
    void aStoppedSystemIsBackedUpFromItsVolumeAndStaysInactive() {
        StoredMysqlDbSystem system = activeSystem();
        real.systems().stopDbSystem(system.getId(), Map.of("shutdownType", "FAST"), null);

        String backupId = backUp(real, system, "stopped").backup().getId();

        verify(containers).backup(any(), any(), eq(false));
        assertEquals("ACTIVE", backup(backupId).getLifecycleState());
        assertEquals("INACTIVE", state(system.getId()));
    }

    @Test
    void aFailedCopyFailsTheBackupAndLeavesTheSystemAsItWas() {
        StoredMysqlDbSystem system = activeSystem();
        when(containers.backup(any(), any(), anyBoolean())).thenThrow(new IllegalStateException("disk full"));

        MysqlBackupsService.Created created = backUp(real, system, "nightly");

        StoredMysqlBackup failed = backup(created.backup().getId());
        assertEquals("FAILED", failed.getLifecycleState());
        assertTrue(failed.getLifecycleDetails().contains("disk full"));
        assertEquals("FAILED", workRequest(created.workRequestId()).getStatus());
        assertEquals("ACTIVE", state(system.getId()));
        verify(containers).removeBackup("mysql-backup-" + failed.getId());
        real.systems().deleteBackup(failed.getId(), null);
        assertEquals("DELETED", backup(failed.getId()).getLifecycleState());
    }

    @Test
    void aServerThatStaysPausedIsRestartedAndItsBackupIsKept() {
        StoredMysqlDbSystem system = activeSystem();
        when(containers.isPaused(any())).thenReturn(true);

        String backupId = backUp(real, system, "nightly").backup().getId();

        assertEquals("ACTIVE", backup(backupId).getLifecycleState());
        assertEquals("UPDATING", state(system.getId()), "clients cannot reach it yet");
        verify(containers, times(2)).start(eq(system), any());
        real.systems().pollReadiness();
        assertEquals("ACTIVE", state(system.getId()));
    }

    @Test
    void createIsRefusedForAnUnknownAFailedOrAnAlwaysFreeSystemAndForInvalidSettings() {
        StoredMysqlDbSystem system = activeSystem();

        assertEquals("MissingParameter", refused(() -> real.systems().createBackup(Map.of())).getCode());
        assertEquals("NotAuthorizedOrNotFound", refused(() -> real.systems().createBackup(
                Map.of("dbSystemId", "ocid1.mysqldbsystem.oc1.iad.missing"))).getCode());
        for (Map<String, Object> invalid : List.<Map<String, Object>>of(Map.of("retentionInDays", 0),
                Map.of("retentionInDays", 366), Map.of("retentionInDays", (1L << 32) + 1), Map.of("backupType", "PARTIAL"), Map.of("softDelete", "YES"))) {
            Map<String, Object> details = new HashMap<>(invalid);
            details.put("dbSystemId", system.getId());
            assertEquals("InvalidParameter", refused(() -> real.systems().createBackup(details)).getCode(),
                    invalid.toString());
        }
        assertEquals("ACTIVE", state(system.getId()), "a refused backup leaves the system alone");

        Map<String, Object> free = systemDetails();
        free.put("shapeName", "MySQL.Free");
        String freeId = mock.systems().createDbSystem(free).system().getId();
        assertEquals("InvalidParameter",
                refused(() -> mock.systems().createBackup(Map.of("dbSystemId", freeId))).getCode());
        system.setLifecycleState("FAILED");
        assertEquals("Conflict", refused(() -> backUp(real, system, "failed")).getCode());
        assertTrue(backupStore.keys().isEmpty());
    }

    // ── A backup and the other operations ──────────────────────────────────────

    @Test
    void deletingTheSystemCancelsTheBackupBeingTakenAndDropsItsData() {
        StoredMysqlDbSystem system = activeSystem();
        MysqlBackupsService.Created created = backUp(deferred, system, "nightly");
        when(containers.backup(any(), any(), anyBoolean())).thenAnswer(call -> {
            deferred.systems().deleteDbSystem(system.getId(), null);
            return 1L;
        });

        queued.removeFirst().run();
        queued.removeFirst().run();

        assertEquals("CANCELED", workRequest(created.workRequestId()).getStatus());
        assertEquals("FAILED", backup(created.backup().getId()).getLifecycleState());
        verify(containers).removeBackup("mysql-backup-" + created.backup().getId());
        assertEquals("DELETED", state(system.getId()));
    }

    @Test
    void aBackupOutlivesItsSystem() {
        StoredMysqlDbSystem system = activeSystem();
        String backupId = backUp(real, system, "kept").backup().getId();

        real.systems().deleteDbSystem(system.getId(), null);

        assertEquals("ACTIVE", backup(backupId).getLifecycleState());
        verify(containers, never()).removeBackup(any());
        assertEquals("ACTIVE", restored(real.systems().createDbSystem(restoreDetails(backupId))).getLifecycleState());
    }

    @Test
    void aResetDuringTheCopyRemovesWhatTheCopyLeftBehind() {
        StoredMysqlDbSystem system = activeSystem();
        String volume = backUp(deferred, system, "nightly").backup().getVolumeName();
        when(containers.backup(any(), any(), anyBoolean())).thenAnswer(call -> {
            deferred.systems().clear();
            return 1L;
        });

        queued.removeFirst().run();

        assertTrue(backupStore.keys().isEmpty());
        assertTrue(systemStore.keys().isEmpty());
        verify(containers, times(2)).removeBackup(volume);
        verify(containers, times(2)).purge(any());
    }

    @Test
    void aRestartFailsTheBackupItInterruptedAndBringsBackOnlyTheSystemThatWasUp() {
        StoredMysqlDbSystem active = activeSystem();
        StoredMysqlDbSystem stopped = activeSystem();
        real.systems().stopDbSystem(stopped.getId(), Map.of("shutdownType", "FAST"), null);
        String deleted = backUp(real, active, "deleted").backup().getId();
        MysqlBackupsService.Created ofActive = backUp(deferred, active, "of-active");
        MysqlBackupsService.Created ofStopped = backUp(deferred, stopped, "of-stopped");
        String delete = deferred.systems().deleteBackup(deleted, null);

        real.systems().restartPersistedSystems();
        real.systems().pollReadiness();

        for (MysqlBackupsService.Created interrupted : List.of(ofActive, ofStopped)) {
            assertEquals("FAILED", backup(interrupted.backup().getId()).getLifecycleState());
            assertEquals(MysqlService.INTERRUPTED,
                    workRequest(interrupted.workRequestId()).getErrors().getFirst().getMessage());
            verify(containers).removeBackup("mysql-backup-" + interrupted.backup().getId());
        }
        assertEquals("ACTIVE", state(active.getId()));
        assertEquals("INACTIVE", state(stopped.getId()));
        assertEquals("DELETED", backup(deleted).getLifecycleState());
        assertEquals("SUCCEEDED", workRequest(delete).getStatus());
    }

    @Test
    void aRestartFinishesTheWorkRequestOfABackupItFindsSettled() {
        MysqlBackupsService.Created created = backUp(deferred, activeSystem(), "nightly");
        created.backup().setLifecycleState("ACTIVE");

        real.systems().restartPersistedSystems();

        assertEquals("SUCCEEDED", workRequest(created.workRequestId()).getStatus());
        assertEquals("ACTIVE", backup(created.backup().getId()).getLifecycleState());
        verify(containers, never()).removeBackup(any());
    }

    @Test
    void aRestartStopsAnInterruptedRestoreBeforeItRemovesTheBackup() {
        String backupId = backUp(real, activeSystem(), "nightly").backup().getId();
        StoredMysqlDbSystem system = deferred.systems().createDbSystem(restoreDetails(backupId)).system();
        deferred.systems().deleteBackup(backupId, null);

        real.systems().restartPersistedSystems();

        InOrder order = inOrder(containers);
        order.verify(containers).stop(system);
        order.verify(containers).removeBackup("mysql-backup-" + backupId);
        assertEquals("FAILED", state(system.getId()));
        assertEquals("DELETED", backup(backupId).getLifecycleState());
    }

    /** A FAILED backup whose removal was cut short, and one deleted while the emulator ran in mock mode. */
    @Test
    void aStartRemovesTheDataLeftOfBackupsThatCannotBeRestored() {
        StoredMysqlDbSystem system = activeSystem();
        String kept = backUp(real, system, "kept").backup().getId();
        String deleted = backUp(real, system, "deleted").backup().getId();
        mock.systems().deleteBackup(deleted, null);
        String failed = backUp(real, system, "failed").backup().getId();
        backup(failed).setLifecycleState("FAILED");
        doThrow(new IllegalStateException("Docker is not up")).doNothing().when(containers)
                .removeBackup("mysql-backup-" + failed);

        real.systems().restartPersistedSystems();
        real.systems().restartPersistedSystems();
        real.systems().restartPersistedSystems();

        verify(containers, times(1)).removeBackup("mysql-backup-" + deleted);
        verify(containers, times(2)).removeBackup("mysql-backup-" + failed);
        verify(containers, never()).removeBackup("mysql-backup-" + kept);
    }

    // ── Restore ────────────────────────────────────────────────────────────────

    private StoredMysqlDbSystem restored(MysqlService.Created created) {
        real.systems().pollReadiness();
        return real.systems().getDbSystem(created.system().getId());
    }

    @Test
    void aRestoredSystemStartsOnTheDataOfTheBackupAndKeepsItsAdminVersionAndStorage() {
        String backupId = backUp(real, activeSystem(), "nightly").backup().getId();
        Map<String, Object> details = restoreDetails(backupId);
        details.put("adminUsername", "ignored");
        details.put("adminPassword", "Ignored_#11");

        StoredMysqlDbSystem system = restored(real.systems().createDbSystem(details));

        InOrder order = inOrder(containers);
        order.verify(containers).restore(system, "mysql-backup-" + backupId);
        order.verify(containers).start(eq(system), isNull());
        assertEquals("ACTIVE", system.getLifecycleState());
        assertEquals("adminUser", system.getAdminUsername());
        Map<String, Object> wire = system.toWire();
        assertEquals(Map.of("sourceType", "BACKUP", "backupId", backupId), wire.get("source"));
        assertEquals("8.4.3", wire.get("mysqlVersion"));
        assertEquals(80, wire.get("dataStorageSizeInGBs"));
        assertEquals("MySQL.4", wire.get("shapeName"));
    }

    @Test
    void aRestoreCanUpgradeAndGrowButNotDowngradeShrinkOrBecomeAlwaysFree() {
        String backupId = backUp(real, activeSystem(), "nightly").backup().getId();
        for (Map<String, Object> invalid : List.<Map<String, Object>>of(Map.of("mysqlVersion", "8.4.2"),
                Map.of("mysqlVersion", "8.0"), Map.of("dataStorageSizeInGBs", 79),
                Map.of("shapeName", "MySQL.Free"))) {
            Map<String, Object> details = restoreDetails(backupId);
            details.putAll(invalid);
            assertEquals("InvalidParameter", refused(() -> real.systems().createDbSystem(details)).getCode(),
                    invalid.toString());
        }
        Map<String, Object> larger = restoreDetails(backupId);
        larger.put("mysqlVersion", "9.1.0");
        larger.put("dataStorageSizeInGBs", 100);

        StoredMysqlDbSystem system = restored(real.systems().createDbSystem(larger));

        assertEquals("9.1.0", system.getMysqlVersion());
        assertEquals(100, system.getDataStorageSizeInGBs());
    }

    /** Its new version has not opened the data yet, so a restore starts on the one that wrote it. */
    @Test
    void aBackupOfAStoppedSystemHasTheVersionOfItsData() {
        StoredMysqlDbSystem system = activeSystem();
        real.systems().stopDbSystem(system.getId(), Map.of("shutdownType", "FAST"), null);
        real.systems().updateDbSystem(system.getId(), Map.of("mysqlVersion", "9.1.0"), null);

        String backupId = backUp(real, system, "before-upgrade").backup().getId();

        assertEquals("8.4.3", backup(backupId).getMysqlVersion());
        assertEquals("8.4.3", backup(backupId).getDbSystemSnapshot().get("mysqlVersion"));
        assertEquals("8.4.3", restored(real.systems().createDbSystem(restoreDetails(backupId))).getMysqlVersion());
        real.systems().startDbSystem(system.getId(), null);
        real.systems().pollReadiness();
        assertEquals("9.1.0", backUp(real, system, "after-upgrade").backup().getMysqlVersion());
    }

    @Test
    void aRestoreThatCannotCopyTheDataFailsWithoutStartingAnEmptyServer() {
        String backupId = backUp(real, activeSystem(), "nightly").backup().getId();
        doThrow(new IllegalStateException("the data is gone")).when(containers).restore(any(), any());

        MysqlService.Created created = real.systems().createDbSystem(restoreDetails(backupId));

        StoredMysqlDbSystem system = restored(created);
        assertEquals("FAILED", system.getLifecycleState());
        assertTrue(system.getLifecycleDetails().contains("the data is gone"));
        assertEquals("FAILED", workRequest(created.workRequestId()).getStatus());
        verify(containers, never()).start(eq(system), any());
    }

    @Test
    void aResetDuringARestoreRemovesTheBackupTheCopyBroughtBack() {
        String backupId = backUp(real, activeSystem(), "nightly").backup().getId();
        doAnswer(call -> {
            real.systems().clear();
            return null;
        }).when(containers).restore(any(), any());

        real.systems().createDbSystem(restoreDetails(backupId));

        verify(containers, times(2)).removeBackup("mysql-backup-" + backupId);
        assertTrue(systemStore.keys().isEmpty());
    }

    @Test
    void aBackupTakenInMockModeIsRestoredOnlyInMockMode() {
        StoredMysqlDbSystem system = mock.systems().createDbSystem(systemDetails()).system();
        String backupId = backUp(mock, system, "no-data").backup().getId();

        assertEquals("InvalidParameter",
                refused(() -> real.systems().createDbSystem(restoreDetails(backupId))).getCode());
        assertEquals("ACTIVE", mock.systems().createDbSystem(restoreDetails(backupId)).system().getLifecycleState());
    }

    @Test
    void anUpgradeFromABackupCannotSkipTheLongTermSupportVersion() {
        Map<String, Object> source = systemDetails();
        source.put("mysqlVersion", "8.0.41");
        StoredMysqlDbSystem system = mock.systems().createDbSystem(source).system();
        Map<String, Object> details = restoreDetails(backUp(mock, system, "old").backup().getId());

        details.put("mysqlVersion", "9.1.0");
        assertEquals("InvalidParameter", refused(() -> mock.systems().createDbSystem(details)).getCode());
        details.put("mysqlVersion", "8.4.4");
        assertEquals("8.4.4", mock.systems().createDbSystem(details).system().getMysqlVersion());
    }

    @Test
    void aBackupDeletedRightAfterARestoreIsReadBeforeItsDataGoes() {
        String backupId = backUp(real, activeSystem(), "nightly").backup().getId();

        deferred.systems().createDbSystem(restoreDetails(backupId));
        String delete = deferred.systems().deleteBackup(backupId, null);
        assertEquals("DELETING", backup(backupId).getLifecycleState());
        assertEquals("RelatedResourceNotAuthorizedOrNotFound",
                refused(() -> deferred.systems().createDbSystem(restoreDetails(backupId))).getCode());
        queued.forEach(Runnable::run);

        InOrder order = inOrder(containers);
        order.verify(containers).restore(any(), eq("mysql-backup-" + backupId));
        order.verify(containers).removeBackup("mysql-backup-" + backupId);
        assertEquals("DELETED", backup(backupId).getLifecycleState());
        assertEquals("SUCCEEDED", workRequest(delete).getStatus());
    }

    // ── Records ────────────────────────────────────────────────────────────────

    @Test
    void aDeleteDockerRefusesFailsTheBackupAndCanBeSentAgain() {
        String backupId = backUp(real, activeSystem(), "nightly").backup().getId();
        doThrow(new IllegalStateException("volume is in use")).doNothing().when(containers).removeBackup(any());

        String first = real.systems().deleteBackup(backupId, null);
        assertEquals("FAILED", backup(backupId).getLifecycleState());
        assertEquals("FAILED", workRequest(first).getStatus());
        real.systems().deleteBackup(backupId, null);

        assertEquals("DELETED", backup(backupId).getLifecycleState());
        assertEquals("Conflict", refused(() -> real.systems().deleteBackup(backupId, null)).getCode());
    }

    @Test
    void updateChangesOnlyWhatItCarriesAndHonoursTheEtag() {
        StoredMysqlBackup created = backUp(real, activeSystem(), "nightly").backup();
        String etag = created.getEtag();

        assertEquals("InvalidParameter", refused(() -> real.backups().updateBackup(created.getId(),
                Map.of("displayName", "half", "retentionInDays", 400), null)).getCode());
        assertEquals("nightly", backup(created.getId()).getDisplayName(), "a refused update changes nothing");
        StoredMysqlBackup updated = real.backups().updateBackup(created.getId(),
                Map.of("retentionInDays", 30, "softDelete", "DISABLED", "freeformTags", Map.of("team", "orders")), etag);

        assertEquals("nightly", updated.getDisplayName());
        assertEquals(30, updated.getRetentionInDays());
        assertEquals("DISABLED", updated.getSoftDelete());
        assertEquals(Map.of("team", "orders"), updated.getFreeformTags());
        assertEquals(412, refused(() -> real.backups().updateBackup(created.getId(), Map.of(), etag)).getHttpStatus());
    }

    @Test
    void listFiltersAndSorts() {
        StoredMysqlDbSystem system = activeSystem();
        backUp(real, system, "b");
        clock.advance(Duration.ofMinutes(1));
        backUp(real, system, "a");

        assertEquals(List.of("a", "b"), names(EVERYTHING, null, null));
        assertEquals(List.of("b", "a"), names(EVERYTHING, "timeCreated", "ASC"));
        assertEquals(List.of("b", "a"), names(EVERYTHING, "displayName", "DESC"));
        assertEquals(List.of("b"), names(filter("ACTIVE", "b", "MANUAL"), null, null));
        assertEquals(List.of(), names(filter(null, null, "AUTOMATIC"), null, null));
        assertEquals(List.of(), names(filter("DELETED", null, null), null, null));
        assertEquals("InvalidParameter", refused(() -> names(filter("GONE", null, null), null, null)).getCode());
        assertEquals("InvalidParameter", refused(() -> names(EVERYTHING, "TIMECREATED", null)).getCode());
    }

    private List<String> names(MysqlBackupsService.Filter filter, String sortBy, String sortOrder) {
        return real.backups().listBackups(COMPARTMENT, filter, sortBy, sortOrder).stream()
                .map(StoredMysqlBackup::getDisplayName).toList();
    }

    @Test
    void aBackupHoldsItsCompartmentUntilItIsMovedOrDeleted() {
        String backupId = backUp(real, activeSystem(), "nightly").backup().getId();
        List<String> held = List.of("MySQL backup " + backupId);
        assertEquals(held, real.backups().resourcesIn(TENANCY, COMPARTMENT));

        String move = real.backups().changeCompartment(backupId, OTHER_COMPARTMENT, null);

        assertEquals("SUCCEEDED", workRequest(move).getStatus());
        assertEquals(List.of(), real.backups().resourcesIn(TENANCY, COMPARTMENT));
        assertEquals(held, real.backups().resourcesIn(TENANCY, OTHER_COMPARTMENT));
        real.systems().deleteBackup(backupId, null);
        assertEquals(List.of(), real.backups().resourcesIn(TENANCY, OTHER_COMPARTMENT));
    }

    // ── Events ─────────────────────────────────────────────────────────────────

    @Test
    void theOperationsOfABackupEmitTheDocumentedEventsInItsPartition() {
        StoredMysqlDbSystem system = activeSystem();

        String backupId = backUp(real, system, "nightly").backup().getId();
        real.backups().updateBackup(backupId, Map.of("description", "kept"), null);
        real.systems().deleteBackup(backupId, null);

        assertEquals(List.of("createbackup.begin CREATING", "createbackup.end ACTIVE", "updatebackup ACTIVE",
                "deletebackup.begin DELETING", "deletebackup.end DELETED"), emitted());
        OciEvents.Event end = events.get(1);
        assertEquals("Mysqlaas", end.source());
        assertEquals(backupId, end.resourceId());
        assertEquals("Floc:US-ASHBURN-AD-1", end.availabilityDomain());
        assertEquals("MANUAL", end.additionalDetails().get("creationType"));
        assertEquals(system.getId(), end.additionalDetails().get("dbSystemId"));
        assertEquals(List.of(TENANCY + "/us-ashburn-1", TENANCY + "/us-ashburn-1"), partitions);
    }

    @Test
    void aBackupThatFailsEndsWithTheFailedState() {
        StoredMysqlDbSystem system = activeSystem();
        when(containers.backup(any(), any(), anyBoolean())).thenThrow(new IllegalStateException("disk full"));

        backUp(real, system, "nightly");

        assertEquals(List.of("createbackup.begin CREATING", "createbackup.end FAILED"), emitted());
    }

    private List<String> emitted() {
        return events.stream().map(event -> event.eventType().substring("com.oraclecloud.mysqlaas.".length()) + " "
                + event.additionalDetails().get("lifecycleState")).toList();
    }
}
