package io.floci.oci.services.compute;

import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageFactory;
import io.floci.oci.core.common.Etags;
import io.floci.oci.core.common.OciContext;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.common.Ocids;
import io.floci.oci.services.compute.model.StoredVolumeBackupPolicyAssignment;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/**
 * Oracle's predefined volume backup policies and their assignments to volumes and boot volumes. The
 * assignment is recorded and read back; no backup is ever taken. An assignment lives as long as its
 * volume: it is never served once the volume is TERMINATED, and its record is dropped with
 * {@link #forgetTerminated}.
 */
@ApplicationScoped
public class VolumeBackupPolicyService implements Resettable {

    private static final Logger LOG = Logger.getLogger(VolumeBackupPolicyService.class);
    private static final String ASSIGNMENT_TYPE = "volumebackuppolicyassign";
    private static final String TERMINATED = "TERMINATED";

    private final StorageBackend<String, StoredVolumeBackupPolicyAssignment> assignments;
    private final Function<String, Optional<String>> volumeState;
    private final OciContext ociContext;
    private final Clock clock;

    @Inject
    public VolumeBackupPolicyService(StorageFactory storageFactory, ComputeService compute, OciContext ociContext) {
        this(storageFactory.create("compute", "compute-volume-backup-policy-assignments.json",
                        new TypeReference<Map<String, StoredVolumeBackupPolicyAssignment>>() {}),
                compute::volumeState, ociContext, Clock.systemUTC());
    }

    /**
     * Storage-injecting constructor for tests.
     *
     * @param volumeState the lifecycle state of the volume or boot volume an OCID names, empty when there is none
     */
    VolumeBackupPolicyService(StorageBackend<String, StoredVolumeBackupPolicyAssignment> assignments,
                              Function<String, Optional<String>> volumeState, OciContext ociContext, Clock clock) {
        this.assignments = assignments;
        this.volumeState = volumeState;
        this.ociContext = ociContext;
        this.clock = clock;
    }

    @Override
    public synchronized void clear() {
        assignments.clear();
    }

    /**
     * ListVolumeBackupPolicies: Oracle's policies without a compartment, the compartment's own with
     * one ("If no compartment is specified, the Oracle defined backup policies are listed"). User
     * defined policies are not emulated, so a compartment has none.
     */
    public List<VolumeBackupPolicyCatalog.Policy> listPolicies(String compartmentId) {
        return compartmentId == null ? VolumeBackupPolicyCatalog.POLICIES : List.of();
    }

    /** GetVolumeBackupPolicy, also the check a volume create makes before it names the policy. */
    public VolumeBackupPolicyCatalog.Policy getPolicy(String id) {
        if (!Ocids.isOfType(id, "volumebackuppolicy")) {
            throw OciException.invalidParameter("Invalid Parameter");
        }
        return VolumeBackupPolicyCatalog.policy(id, ociContext.realm()).orElseThrow(VolumeBackupPolicyService::notFound);
    }

    /**
     * CreateVolumeBackupPolicyAssignment. A volume has at most one policy: assigning one silently
     * unassigns the one before, and assigning the same one again makes a new assignment too. The one
     * before goes only once the new one is saved, so a failed save leaves the volume with its policy.
     */
    public synchronized StoredVolumeBackupPolicyAssignment assign(Map<String, Object> details) {
        String policyId = ComputeRequests.requireString(details, "policyId");
        String assetId = ComputeRequests.string(details, "assetId");
        String xrcKmsKeyId = ComputeRequests.string(details, "xrcKmsKeyId");
        if (!isVolumeOcid(assetId)) {
            throw OciException.invalidParameter("Invalid asset type.");
        }
        if (xrcKmsKeyId != null && !Ocids.isValid(xrcKmsKeyId)) {
            throw OciException.invalidParameter("The " + xrcKmsKeyId
                    + " for xrcKmsKeyId is invalid or incorrectly formatted.");
        }
        getPolicy(policyId);
        String state = volumeState.apply(assetId).orElseThrow(VolumeBackupPolicyService::notFound);
        if (TERMINATED.equals(state)) {
            throw OciException.incorrectState("Incorrect State");
        }
        forgetTerminated();
        List<StoredVolumeBackupPolicyAssignment> before = assignments.scan(k -> true).stream()
                .filter(assignment -> assetId.equals(assignment.assetId()))
                .toList();
        StoredVolumeBackupPolicyAssignment assignment = new StoredVolumeBackupPolicyAssignment(
                Ocids.generate(ASSIGNMENT_TYPE, ociContext.realm(), ociContext.regionCode()),
                assetId, policyId, xrcKmsKeyId, clock.instant().toString(), Etags.newEtag());
        assignments.put(assignment.id(), assignment);
        try {
            before.forEach(replaced -> assignments.delete(replaced.id()));
        } catch (RuntimeException e) {
            throw ComputeService.undoing(e, () -> assignments.delete(assignment.id()));
        }
        LOG.infov("assign volume backup policy {0} to {1}", policyId, assetId);
        return assignment;
    }

    public synchronized StoredVolumeBackupPolicyAssignment getAssignment(String id) {
        if (!Ocids.isOfType(id, ASSIGNMENT_TYPE)) {
            throw OciException.invalidParameter("Invalid Parameter");
        }
        return assignments.get(id).filter(this::keepIfLive).orElseThrow(VolumeBackupPolicyService::notFound);
    }

    /**
     * GetVolumeBackupPolicyAssetAssignment: the volume's assignment, if it has one. A TERMINATED volume
     * has none; a missing, malformed or unknown {@code assetId} is 404, as on OCI.
     */
    public synchronized Optional<StoredVolumeBackupPolicyAssignment> assignmentOf(String assetId) {
        if (assetId == null || volumeState.apply(assetId).isEmpty()) {
            throw notFound();
        }
        return assignments.scan(k -> true).stream()
                .filter(assignment -> assetId.equals(assignment.assetId()))
                .filter(this::keepIfLive)
                .findFirst();
    }

    public synchronized void deleteAssignment(String id) {
        assignments.delete(getAssignment(id).id());
    }

    /**
     * Drops the assignments whose volume is TERMINATED or gone. It runs after a volume or a boot volume
     * is deleted and before each new assignment, which covers a boot volume that went with its instance.
     */
    public synchronized void forgetTerminated() {
        assignments.scan(k -> true).forEach(this::keepIfLive);
    }

    private boolean keepIfLive(StoredVolumeBackupPolicyAssignment assignment) {
        if (volumeState.apply(assignment.assetId()).filter(state -> !TERMINATED.equals(state)).isPresent()) {
            return true;
        }
        assignments.delete(assignment.id());
        return false;
    }

    private static boolean isVolumeOcid(String id) {
        return Ocids.isOfType(id, "volume") || Ocids.isOfType(id, "bootvolume");
    }

    private static OciException notFound() {
        return OciException.notAuthorizedOrNotFound("Authorization failed or requested resource not found.");
    }
}
