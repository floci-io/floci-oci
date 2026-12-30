package io.floci.oci.services.compute;

import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageException;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.OciContext;
import io.floci.oci.core.common.OciException;
import io.floci.oci.services.compute.model.StoredVolumeBackupPolicyAssignment;
import io.floci.oci.testing.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Statuses, codes and answers follow a recording of real OCI unless a test says otherwise. */
class VolumeBackupPolicyServiceTest {

    private static final String VOLUME = "ocid1.volume.oc1.iad.unittestvolume";
    private static final String BOOT_VOLUME = "ocid1.bootvolume.oc1.iad.unittestbootvolume";
    private static final String GOLD =
            "ocid1.volumebackuppolicy.oc1..aaaaaaaagcremuefit7dpcnjpdrtphjk4bwm3emm55t6cghctt2m6iyyjdva";
    private static final String SILVER =
            "ocid1.volumebackuppolicy.oc1..aaaaaaaa7hwv7iscewqqcmyqe2zuzfce6setvckhbxduswtxf6ctew7e54ja";

    private final FailingStore assignments = new FailingStore();
    private final Map<String, String> volumeStates = new HashMap<>();
    private VolumeBackupPolicyService service;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        lenient().when(config.defaultRealm()).thenReturn("oc1");
        lenient().when(config.defaultRegion()).thenReturn("us-ashburn-1");
        volumeStates.put(VOLUME, "AVAILABLE");
        volumeStates.put(BOOT_VOLUME, "AVAILABLE");
        service = new VolumeBackupPolicyService(assignments, id -> Optional.ofNullable(volumeStates.get(id)),
                OciContext.fromConfig(config), new MutableClock());
    }

    private StoredVolumeBackupPolicyAssignment assign(String assetId, String policyId) {
        return service.assign(Map.of("assetId", assetId, "policyId", policyId));
    }

    private static void refused(int status, String code, Runnable call) {
        OciException e = assertThrows(OciException.class, call::run);
        assertEquals(status, e.getHttpStatus());
        assertEquals(code, e.getCode());
    }

    @Test
    void oraclesPoliciesAreListedOnlyWithoutACompartment() {
        assertEquals(List.of("silver", "bronze", "gold"), service.listPolicies(null).stream()
                .map(VolumeBackupPolicyCatalog.Policy::displayName).toList());
        assertEquals(List.of(), service.listPolicies("ocid1.compartment.oc1..unittest"));
    }

    @Test
    void getPolicyFindsAPredefinedPolicyByItsOcid() {
        VolumeBackupPolicyCatalog.Policy gold = service.getPolicy(GOLD);

        assertEquals("gold", gold.displayName());
        assertEquals(List.of("ONE_DAY", "ONE_WEEK", "ONE_MONTH", "ONE_YEAR"),
                gold.schedules().stream().map(VolumeBackupPolicyCatalog.Schedule::period).toList());
        assertEquals(List.of(604_800L, 2_419_200L, 31_557_600L, 157_680_000L),
                gold.schedules().stream().map(VolumeBackupPolicyCatalog.Schedule::retentionSeconds).toList());
    }

    @Test
    void anUnknownPolicyIsNotFoundAndAMalformedOneInvalid() {
        refused(404, "NotAuthorizedOrNotFound", () -> service.getPolicy("ocid1.volumebackuppolicy.oc1..unknown"));
        refused(400, "InvalidParameter", () -> service.getPolicy("nope"));
    }

    @Test
    void assignRecordsTheAssignment() {
        StoredVolumeBackupPolicyAssignment assignment = assign(VOLUME, GOLD);

        assertTrue(assignment.id().startsWith("ocid1.volumebackuppolicyassign.oc1.iad."));
        assertEquals(VOLUME, assignment.assetId());
        assertEquals(GOLD, assignment.policyId());
        assertNull(assignment.xrcKmsKeyId());
        assertEquals(assignment, service.getAssignment(assignment.id()));
        assertEquals(Optional.of(assignment), service.assignmentOf(VOLUME));
    }

    @Test
    void aBootVolumeTakesAPolicyOfItsOwn() {
        StoredVolumeBackupPolicyAssignment onVolume = assign(VOLUME, GOLD);
        StoredVolumeBackupPolicyAssignment onBootVolume = assign(BOOT_VOLUME, SILVER);

        assertEquals(Optional.of(onVolume), service.assignmentOf(VOLUME));
        assertEquals(Optional.of(onBootVolume), service.assignmentOf(BOOT_VOLUME));
    }

    @Test
    void assigningAnotherPolicyUnassignsTheOneBefore() {
        StoredVolumeBackupPolicyAssignment first = assign(VOLUME, GOLD);
        StoredVolumeBackupPolicyAssignment second = assign(VOLUME, SILVER);

        refused(404, "NotAuthorizedOrNotFound", () -> service.getAssignment(first.id()));
        assertEquals(Optional.of(second), service.assignmentOf(VOLUME));
        assertEquals(1, assignments.scan(k -> true).size());
    }

    @Test
    void assigningTheSamePolicyAgainMakesANewAssignment() {
        StoredVolumeBackupPolicyAssignment first = assign(VOLUME, GOLD);
        StoredVolumeBackupPolicyAssignment second = assign(VOLUME, GOLD);

        assertNotEquals(first.id(), second.id());
        refused(404, "NotAuthorizedOrNotFound", () -> service.getAssignment(first.id()));
    }

    @Test
    void aRefusedAssignmentKeepsTheOneBefore() {
        StoredVolumeBackupPolicyAssignment before = assign(VOLUME, GOLD);

        refused(400, "MissingParameter", () -> service.assign(Map.of()));
        refused(400, "MissingParameter", () -> service.assign(null));
        refused(400, "MissingParameter", () -> service.assign(Map.of("assetId", VOLUME)));
        refused(400, "InvalidParameter", () -> service.assign(Map.of("policyId", GOLD)));
        refused(400, "InvalidParameter", () -> assign("nope", GOLD));
        refused(400, "InvalidParameter", () -> assign(VOLUME, "nope"));
        refused(404, "NotAuthorizedOrNotFound", () -> assign(VOLUME, "ocid1.volumebackuppolicy.oc1..unknown"));
        refused(404, "NotAuthorizedOrNotFound", () -> assign("ocid1.volume.oc1.iad.unknown", GOLD));
        refused(400, "InvalidParameter", () -> service.assign(
                Map.of("assetId", VOLUME, "policyId", SILVER, "xrcKmsKeyId", "nope")));

        assertEquals(Optional.of(before), service.assignmentOf(VOLUME));
    }

    @Test
    void anAssignmentThatCannotBeSavedKeepsTheOneBefore() {
        StoredVolumeBackupPolicyAssignment before = assign(VOLUME, GOLD);

        assignments.failingPuts = true;
        assertThrows(StorageException.class, () -> assign(VOLUME, SILVER));
        assignments.failingPuts = false;

        assertEquals(Optional.of(before), service.assignmentOf(VOLUME));
        assertEquals(List.of(before), assignments.scan(k -> true));
    }

    @Test
    void anAssignmentThatCannotReplaceTheOneBeforeIsNotKept() {
        StoredVolumeBackupPolicyAssignment before = assign(VOLUME, GOLD);

        assignments.undeletable = before.id();
        assertThrows(StorageException.class, () -> assign(VOLUME, SILVER));
        assignments.undeletable = null;

        assertEquals(List.of(before), assignments.scan(k -> true));
    }

    @Test
    void aTerminatedVolumeLosesItsAssignmentAndTakesNoOther() {
        StoredVolumeBackupPolicyAssignment assignment = assign(VOLUME, GOLD);
        volumeStates.put(VOLUME, "TERMINATED");

        assertEquals(Optional.empty(), service.assignmentOf(VOLUME));
        refused(404, "NotAuthorizedOrNotFound", () -> service.getAssignment(assignment.id()));
        refused(404, "NotAuthorizedOrNotFound", () -> service.deleteAssignment(assignment.id()));
        refused(409, "IncorrectState", () -> assign(VOLUME, SILVER));
        assertEquals(List.of(), assignments.scan(k -> true));
    }

    @Test
    void forgetTerminatedDropsOnlyTheRecordsOfVolumesThatAreGone() {
        assign(BOOT_VOLUME, GOLD);
        StoredVolumeBackupPolicyAssignment kept = assign(VOLUME, GOLD);
        volumeStates.put(BOOT_VOLUME, "TERMINATED");

        service.forgetTerminated();

        assertEquals(List.of(kept), assignments.scan(k -> true));
    }

    @Test
    void aNewAssignmentDropsTheRecordsOfVolumesThatAreGone() {
        assign(BOOT_VOLUME, GOLD);
        volumeStates.remove(BOOT_VOLUME);

        StoredVolumeBackupPolicyAssignment kept = assign(VOLUME, GOLD);

        assertEquals(List.of(kept), assignments.scan(k -> true));
    }

    @Test
    void theAssignmentOfAnUnknownVolumeIsNotFound() {
        for (String assetId : new String[] {null, "nope", "ocid1.volume.oc1.iad.unknown"}) {
            refused(404, "NotAuthorizedOrNotFound", () -> service.assignmentOf(assetId));
        }
    }

    @Test
    void deleteAssignmentLeavesTheVolumeWithoutAPolicy() {
        StoredVolumeBackupPolicyAssignment assignment = assign(VOLUME, GOLD);

        service.deleteAssignment(assignment.id());

        assertEquals(Optional.empty(), service.assignmentOf(VOLUME));
        refused(404, "NotAuthorizedOrNotFound", () -> service.deleteAssignment(assignment.id()));
        refused(400, "InvalidParameter", () -> service.getAssignment("nope"));
    }

    @Test
    void clearForgetsEveryAssignment() {
        assign(VOLUME, GOLD);

        service.clear();

        assertEquals(Optional.empty(), service.assignmentOf(VOLUME));
    }

    /** A store whose saves fail on demand, keeping what it held as a failed save does. */
    private static final class FailingStore extends InMemoryStorage<String, StoredVolumeBackupPolicyAssignment> {

        boolean failingPuts;
        String undeletable;

        @Override
        public synchronized void put(String key, StoredVolumeBackupPolicyAssignment value) {
            if (failingPuts) {
                throw new StorageException("Simulated failed save of " + key);
            }
            super.put(key, value);
        }

        @Override
        public synchronized void delete(String key) {
            if (key.equals(undeletable)) {
                throw new StorageException("Simulated failed removal of " + key);
            }
            super.delete(key);
        }
    }
}
