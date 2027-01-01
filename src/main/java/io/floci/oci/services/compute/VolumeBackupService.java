package io.floci.oci.services.compute;

import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageFactory;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.CompartmentUsage;
import io.floci.oci.core.common.Etags;
import io.floci.oci.core.common.OciContext;
import io.floci.oci.core.common.OciEvents;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.common.Ocids;
import io.floci.oci.core.storage.TenancyAwareStorageBackend;
import io.floci.oci.services.compute.model.StoredVolume;
import io.floci.oci.services.compute.model.StoredVolumeBackup;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Backups of block volumes ({@code /20160918/volumeBackups}) and the volumes made from them. A backup is CREATING
 * until the volume's files are copied, AVAILABLE then, and FAULTY when the copy fails. Every backup is a whole copy:
 * {@code type} is only read back, as Oracle sees "no functional difference" between the two when one is restored.
 * In mock mode no files exist and every state change is immediate.
 *
 * <p>A backup's own work, its restores and its removal wait in one queue, so a backup deleted right after a restore
 * was asked for is removed once the restore has read it. A reset does not wait for that queue: a copy that comes
 * later does nothing, and one under way removes what it leaves behind.
 */
@ApplicationScoped
public class VolumeBackupService implements Resettable, CompartmentUsage {

    private static final Logger LOG = Logger.getLogger(VolumeBackupService.class);
    private static final String ID_TYPE = "volumebackup";
    private static final String SOURCE_TYPE = "volumeBackup";
    private static final String CREATING = "CREATING";
    private static final String AVAILABLE = "AVAILABLE";
    private static final String TERMINATED = "TERMINATED";
    private static final String FAULTY = "FAULTY";
    private static final List<String> RETENTION_SWITCHES = List.of("isPreventDeletionEnabled",
            "isRetentionLockEnabled", "isIndefiniteRetentionEnabled");

    private final StorageBackend<String, StoredVolumeBackup> backups;
    private final ComputeService compute;
    private final VolumeBackupCopier copier;
    private final EmulatorConfig config;
    private final OciContext ociContext;
    private final Clock clock;
    private final BlockVolumeEvents events;

    @Inject
    public VolumeBackupService(StorageFactory storageFactory, ComputeService compute, VolumeBackupCopier copier,
                               EmulatorConfig config, OciContext ociContext, Instance<OciEvents> events) {
        this(storageFactory.create("compute", "compute-volume-backups.json",
                        new TypeReference<Map<String, StoredVolumeBackup>>() {}),
                compute, copier, config, ociContext, Clock.systemUTC(), OciEvents.of(events));
    }

    /** Storage-injecting constructor for tests. */
    VolumeBackupService(StorageBackend<String, StoredVolumeBackup> backups, ComputeService compute,
                        VolumeBackupCopier copier, EmulatorConfig config, OciContext ociContext, Clock clock,
                        OciEvents events) {
        this.backups = backups;
        this.compute = compute;
        this.copier = copier;
        this.config = config;
        this.ociContext = ociContext;
        this.clock = clock;
        this.events = new BlockVolumeEvents(events);
    }

    void onStart(@Observes StartupEvent ev) {
        if (compute.realMode() && config.services().compute().enabled()) {
            abandonCopies();
            removeDeletedFiles();
        }
    }

    /** A copy that a restart of floci-oci interrupted is not taken up again: its backup or volume is FAULTY. */
    synchronized void abandonCopies() {
        TenancyAwareStorageBackend.entriesByPartition(backups, null).forEach((partition, entries) ->
                entries.forEach((id, backup) -> {
                    if (CREATING.equals(backup.lifecycleState())) {
                        TenancyAwareStorageBackend.putIn(backups, partition, id,
                                backup.withState(FAULTY, 0, Etags.newEtag()));
                        LOG.warnv("The restart interrupted backup {0} of volume {1}", id, backup.volumeId());
                        compute.inBackground(id, () -> removeFiles(id));
                    }
                }));
        for (String volumeId : compute.abandonFilling()) {
            LOG.warnv("The restart interrupted the restore into volume {0}", volumeId);
            compute.inBackground(volumeId, () -> {
                try {
                    copier.abandonRestore(volumeId);
                } catch (RuntimeException e) {
                    LOG.warnv("Could not end the copy into volume {0}: {1}", volumeId, e.getMessage());
                }
            });
        }
    }

    @Override
    public synchronized void clear() {
        if (compute.realMode()) {
            TenancyAwareStorageBackend.scanAll(backups).stream()
                    .filter(backup -> !backup.filesRemoved())
                    .forEach(backup -> removeFiles(backup.id()));
        }
        backups.clear();
    }

    @Override
    public List<String> resourcesIn(String tenancyId, String compartmentId) {
        return TenancyAwareStorageBackend.scanTenancy(backups, tenancyId).stream()
                .filter(backup -> compartmentId.equals(backup.compartmentId())
                        && !TERMINATED.equals(backup.lifecycleState()))
                .map(backup -> "volume backup " + backup.id())
                .toList();
    }

    /** CreateVolumeBackup, in the volume's compartment: "backups ... are created in the same compartment". */
    public synchronized StoredVolumeBackup create(Map<String, Object> details) {
        Map<String, Object> d = details != null ? details : Map.of();
        String volumeId = ComputeRequests.requireString(d, "volumeId");
        String type = ComputeRequests.string(d, "type");
        ComputeRequests.requireEnum(type, Set.of("FULL", "INCREMENTAL"), "type");
        refuseRetention(d);
        String displayName = ComputeRequests.string(d, "displayName");
        Map<String, String> freeformTags = ComputeRequests.stringMap(d, "freeformTags");
        Map<String, Map<String, Object>> definedTags = ComputeRequests.definedTags(d, "definedTags");
        String kmsKeyId = ComputeRequests.string(d, "kmsKeyId");
        String id = Ocids.generate(ID_TYPE, ociContext.realm(), ociContext.regionCode());
        boolean toCopy = compute.realMode();
        StoredVolume volume = toCopy ? compute.reserveForBackup(volumeId) : compute.availableVolume(volumeId);
        Instant now = clock.instant();
        StoredVolumeBackup backup = new StoredVolumeBackup(id, volume.getCompartmentId(), volumeId,
                displayName != null ? displayName : "volumebackup" + ComputeService.NAME_STAMP.format(now),
                type != null ? type : "INCREMENTAL", kmsKeyId, volume.getSizeInGBs(), 0,
                toCopy ? CREATING : AVAILABLE, false, now.toString(), Etags.newEtag(),
                freeformTags != null ? freeformTags : new LinkedHashMap<>(),
                definedTags != null ? definedTags : new LinkedHashMap<>());
        if (!toCopy) {
            backups.put(id, backup);
            events.backup("createvolumebackup.begin", backup);
            events.backup("createvolumebackup.end", backup);
            return backup;
        }
        try {
            backups.put(id, backup);
            events.backup("createvolumebackup.begin", backup);
            compute.backUp(volumeId, () -> copy(id, volumeId));
        } catch (RuntimeException e) {
            compute.releaseFromBackup(volumeId);
            throw ComputeService.undoing(e, () -> backups.delete(id));
        }
        LOG.infov("createVolumeBackup {0} of volume {1}", id, volumeId);
        return backup;
    }

    private void copy(String id, String volumeId) {
        if (forgotten(id)) {
            return;
        }
        String state = FAULTY;
        long bytes = 0;
        try {
            bytes = copier.backUp(volumeId, compute.hasFiles(volumeId), id, copy -> compute.whileFrozen(volumeId, copy));
            state = AVAILABLE;
        } catch (RuntimeException e) {
            LOG.warnv("Could not create backup {0} of volume {1}: {2}", id, volumeId, e.getMessage());
        }
        if (!settle(id, state, bytes)) {
            removeFiles(id);
        }
        removeDeletedFiles();
    }

    /** True once a reset forgot the backup. */
    private synchronized boolean forgotten(String id) {
        return backups.get(id).isEmpty();
    }

    /** A reset cannot remove the files of a backup while they are restored, so that is done here afterwards. */
    private void restore(String id, String volumeId) {
        try {
            copier.restore(id, volumeId);
        } finally {
            if (forgotten(id)) {
                removeFiles(id);
            }
        }
    }

    /** False when a reset forgot the backup while its files were copied. */
    private synchronized boolean settle(String id, String state, long bytes) {
        Optional<StoredVolumeBackup> copied = backups.get(id).map(b -> b.withState(state, bytes, Etags.newEtag()));
        copied.ifPresent(backup -> {
            backups.put(id, backup);
            if (AVAILABLE.equals(state)) {
                events.backup("createvolumebackup.end", backup);
            }
        });
        return copied.isPresent();
    }

    public synchronized StoredVolumeBackup get(String id) {
        return backups.get(id).orElseThrow(() -> OciException.notAuthorizedOrNotFound(
                "Authorization failed or requested resource not found: volume backup " + id));
    }

    /** ListVolumeBackups: {@code compartmentId} is mandatory (list_volume_backups_request_response.go). */
    public synchronized List<StoredVolumeBackup> list(String compartmentId, String volumeId, String displayName,
                                                      String sourceVolumeBackupId, String lifecycleState,
                                                      String sortBy, String sortOrder) {
        return backups.scan(k -> true).stream()
                .filter(b -> compartmentId.equals(b.compartmentId()))
                .filter(b -> volumeId == null || volumeId.equals(b.volumeId()))
                .filter(b -> displayName == null || displayName.equals(b.displayName()))
                .filter(b -> sourceVolumeBackupId == null)
                .filter(b -> lifecycleState == null || lifecycleState.equalsIgnoreCase(b.lifecycleState()))
                .sorted(ComputeService.order(sortBy, sortOrder, StoredVolumeBackup::displayName,
                        StoredVolumeBackup::timeCreated))
                .toList();
    }

    /** UpdateVolumeBackup: the name, the tags and the key. */
    public synchronized StoredVolumeBackup update(String id, Map<String, Object> details, String ifMatch) {
        StoredVolumeBackup backup = available(id, ifMatch);
        Map<String, Object> d = details != null ? details : Map.of();
        refuseRetention(d);
        String displayName = ComputeRequests.string(d, "displayName");
        String kmsKeyId = ComputeRequests.string(d, "kmsKeyId");
        Map<String, String> freeformTags = ComputeRequests.stringMap(d, "freeformTags");
        Map<String, Map<String, Object>> definedTags = ComputeRequests.definedTags(d, "definedTags");
        StoredVolumeBackup updated = backup.withChanges(displayName != null ? displayName : backup.displayName(),
                kmsKeyId != null ? kmsKeyId : backup.kmsKeyId(),
                freeformTags != null ? freeformTags : backup.freeformTags(),
                definedTags != null ? definedTags : backup.definedTags(), Etags.newEtag());
        backups.put(id, updated);
        events.backup("updatevolumebackup", updated);
        return updated;
    }

    public synchronized StoredVolumeBackup changeCompartment(String id, String compartmentId) {
        StoredVolumeBackup moved = available(id, null).withCompartmentId(compartmentId, Etags.newEtag());
        backups.put(id, moved);
        events.backup("changevolumebackupcompartment", moved);
        return moved;
    }

    /**
     * DeleteVolumeBackup: TERMINATED at once, and still readable, as the Terraform provider waits for that state.
     * One that is CREATING is 409 IncorrectState; deleting a TERMINATED one changes nothing.
     */
    public synchronized void delete(String id, String ifMatch) {
        StoredVolumeBackup backup = get(id);
        Etags.checkIfMatch(ifMatch, backup.etag());
        if (TERMINATED.equals(backup.lifecycleState())) {
            return;
        }
        if (CREATING.equals(backup.lifecycleState())) {
            throw incorrectState(backup);
        }
        StoredVolumeBackup deleted = backup.withState(TERMINATED, backup.usedBytes(), Etags.newEtag());
        backups.put(id, deleted);
        LOG.infov("deleteVolumeBackup {0}", id);
        events.backup("deletevolumebackup.begin", deleted);
        events.backup("deletevolumebackup.end", deleted);
        if (compute.realMode()) {
            removeDeletedFiles();
        }
    }

    /**
     * CreateVolume, which may name a backup in {@code sourceDetails} or in the deprecated {@code volumeBackupId}
     * that the CLI sends. The volume can be larger than the backup and in any availability domain of its region.
     */
    public synchronized StoredVolume createVolume(Map<String, Object> details) {
        String backupId = sourceBackupId(details != null ? details : Map.of());
        if (backupId == null) {
            return compute.createVolume(details);
        }
        StoredVolumeBackup backup = backups.get(backupId)
                .filter(b -> !TERMINATED.equals(b.lifecycleState()))
                .orElseThrow(() -> OciException.relatedResourceNotAuthorizedOrNotFound(
                        "Authorization failed or requested resource not found: volume backup " + backupId));
        if (!AVAILABLE.equals(backup.lifecycleState())) {
            throw incorrectState(backup);
        }
        return compute.createVolume(details, new ComputeService.VolumeSource(
                Map.of("type", SOURCE_TYPE, "id", backupId), backup.sizeInGBs(), backupId,
                volumeId -> restore(backupId, volumeId)));
    }

    /** Null when the request names no source or another kind of source. */
    private static String sourceBackupId(Map<String, Object> details) {
        Object source = details.get("sourceDetails");
        if (source == null) {
            return ComputeRequests.string(details, "volumeBackupId");
        }
        return source instanceof Map<?, ?> map && map.get("type") instanceof String type
                && SOURCE_TYPE.equalsIgnoreCase(type)
                ? ComputeRequests.requireString(ComputeRequests.map(details, "sourceDetails"), "id", "sourceDetails.id")
                : null;
    }

    private StoredVolumeBackup available(String id, String ifMatch) {
        StoredVolumeBackup backup = get(id);
        Etags.checkIfMatch(ifMatch, backup.etag());
        if (!AVAILABLE.equals(backup.lifecycleState())) {
            throw incorrectState(backup);
        }
        return backup;
    }

    /** The Terraform provider sends the switches it does not set as false when it updates a backup. */
    private static void refuseRetention(Map<String, Object> details) {
        if (details.get("retentionPeriod") != null
                || RETENTION_SWITCHES.stream().anyMatch(name -> Boolean.TRUE.equals(details.get(name)))) {
            throw OciException.notImplemented("The retention of volume backups is not emulated by floci-oci");
        }
    }

    /**
     * Removes the files of every TERMINATED backup that still has them, in every tenancy and region. It runs after
     * a delete, after each copy and at startup, so a removal Docker refused is tried again then.
     */
    private synchronized void removeDeletedFiles() {
        TenancyAwareStorageBackend.entriesByPartition(backups, null).forEach((partition, entries) ->
                entries.forEach((id, backup) -> {
                    if (TERMINATED.equals(backup.lifecycleState()) && !backup.filesRemoved()) {
                        compute.inBackground(id, () -> removeFilesOfDeleted(partition, id));
                    }
                }));
    }

    private void removeFilesOfDeleted(String partition, String id) {
        if (!removeFiles(id)) {
            return;
        }
        synchronized (this) {
            TenancyAwareStorageBackend.getIn(backups, partition, id).ifPresent(backup ->
                    TenancyAwareStorageBackend.putIn(backups, partition, id, backup.withFilesRemoved()));
        }
    }

    /** False when Docker refused. */
    private boolean removeFiles(String id) {
        try {
            copier.remove(id);
            return true;
        } catch (RuntimeException e) {
            LOG.warnv("Could not remove the Docker volume of volume backup {0}: {1}", id, e.getMessage());
            return false;
        }
    }

    private static OciException incorrectState(StoredVolumeBackup backup) {
        return OciException.incorrectState("Volume backup " + backup.id() + " is " + backup.lifecycleState());
    }
}
