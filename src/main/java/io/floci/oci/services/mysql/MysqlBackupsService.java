package io.floci.oci.services.mysql;

import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageFactory;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.CompartmentUsage;
import io.floci.oci.core.common.Etags;
import io.floci.oci.core.common.OciContext;
import io.floci.oci.core.common.OciEvents;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.common.Ocids;
import io.floci.oci.core.common.Timestamps;
import io.floci.oci.core.storage.TenancyAwareStorageBackend;
import io.floci.oci.core.workrequest.StoredWorkRequest;
import io.floci.oci.core.workrequest.WorkRequestService;
import io.floci.oci.services.mysql.model.StoredMysqlBackup;
import io.floci.oci.services.mysql.model.StoredMysqlDbSystem;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The records of the manual backups of MySQL HeatWave DB systems, their work requests and their events.
 * It never touches Docker: {@link MysqlService} copies and removes the data on its one lifecycle worker,
 * so a backup is not removed while a restore still reads it, and reports the outcome here.
 */
@ApplicationScoped
public class MysqlBackupsService implements CompartmentUsage {

    private static final Logger LOG = Logger.getLogger(MysqlBackupsService.class);

    static final Set<String> LIFECYCLE_STATES = Set.of("CREATING", "ACTIVE", "INACTIVE", "UPDATING", "DELETING",
            "DELETED", "FAILED", "DELETE_SCHEDULED");
    private static final Set<String> TRANSIENT_STATES = Set.of("CREATING", "DELETING");
    private static final Set<String> BACKUP_TYPES = Set.of("FULL", "INCREMENTAL");
    private static final Set<String> CREATION_TYPES = Set.of("MANUAL", "AUTOMATIC", "OPERATOR");
    private static final Set<String> SOFT_DELETE = Set.of("ENABLED", "DISABLED");
    private static final Set<String> VALIDATION_STATUSES = Set.of("NOT_VALIDATED", "VALIDATED", "NEEDS_ATTENTION",
            "FAILED");
    private static final Set<String> PREPARATION_STATUSES = Set.of("PREPARED", "NOT_PREPARED");
    private static final Set<String> SORT_FIELDS = Set.of("timeCreated", "timeUpdated", "displayName");
    private static final Set<String> SORT_ORDERS = Set.of("ASC", "DESC");
    private static final String ENTITY_TYPE = "backup";
    private static final String BASE_PATH = MysqlService.API_PREFIX + "/backups/";
    /** How long a manual backup is kept unless the request says otherwise, which is also the longest it can be. */
    static final int MAX_RETENTION_DAYS = 365;
    private static final long GIBIBYTE = 1024L * 1024 * 1024;

    /** What CreateBackup returns: the body and the work request to poll. */
    public record Created(StoredMysqlBackup backup, String workRequestId) {
    }

    /** The filters of ListBackups, each null when absent. */
    public record Filter(String backupId, String lifecycleState, String dbSystemId, String displayName,
                         String softDelete, String backupPreparationStatus, String validationStatus,
                         String creationType) {
    }

    private final StorageBackend<String, StoredMysqlBackup> backups;
    private final EmulatorConfig config;
    private final WorkRequestService workRequests;
    private final MysqlContainerManager containers;
    private final OciContext ociContext;
    private final Clock clock;
    private final MysqlEvents events;

    @Inject
    public MysqlBackupsService(StorageFactory storageFactory, EmulatorConfig config, WorkRequestService workRequests,
                               MysqlContainerManager containers, OciContext ociContext, Instance<OciEvents> events) {
        this(storageFactory.create("mysql", "mysql-backups.json",
                        new TypeReference<Map<String, StoredMysqlBackup>>() {}),
                config, workRequests, containers, ociContext, Clock.systemUTC(), OciEvents.of(events));
    }

    /**
     * Storage-injecting constructor for tests.
     *
     * @param containers null for a service whose backups hold no data, whatever the mock flag says
     */
    MysqlBackupsService(StorageBackend<String, StoredMysqlBackup> backups, EmulatorConfig config,
                        WorkRequestService workRequests, MysqlContainerManager containers, OciContext ociContext,
                        Clock clock, OciEvents events) {
        this.backups = backups;
        this.config = config;
        this.workRequests = workRequests;
        this.containers = containers;
        this.ociContext = ociContext;
        this.clock = clock;
        this.events = new MysqlEvents(events);
    }

    private boolean realMode() {
        return containers != null && !config.services().mysql().mock();
    }

    @Override
    public List<String> resourcesIn(String tenancyId, String compartmentId) {
        return CompartmentUsage.live(backups, tenancyId, compartmentId, StoredMysqlBackup::getCompartmentId,
                StoredMysqlBackup::getLifecycleState, backup -> "MySQL backup " + backup.getId()).toList();
    }

    /**
     * Records a backup of {@code system}, which the caller has checked can be backed up. In real mode it is
     * CREATING until {@link #finishCreate}; in mock mode there is nothing to copy, so it is ACTIVE at once.
     */
    synchronized Created create(StoredMysqlDbSystem system, Map<String, Object> details) {
        if (MysqlCatalog.FREE_SHAPE.equals(system.getShapeName())) {
            throw OciException.invalidParameter("DB system " + system.getId()
                    + " is Always Free and cannot be backed up manually");
        }
        String backupType = choice(details, "backupType", BACKUP_TYPES, "INCREMENTAL");
        String softDelete = choice(details, "softDelete", SOFT_DELETE, "ENABLED");
        Integer retention = retention(details);
        Instant now = clock.instant();
        StoredMysqlBackup backup = new StoredMysqlBackup();
        backup.setId(Ocids.generate("mysqlbackup", ociContext.realm(), ociContext.regionCode()));
        String displayName = MysqlRequests.string(details, "displayName");
        backup.setDisplayName(displayName != null ? displayName : "mysqlbackup" + MysqlService.NAME_STAMP.format(now));
        backup.setDescription(MysqlRequests.string(details, "description"));
        backup.setCompartmentId(system.getCompartmentId());
        backup.setTimeCreated(now.toString());
        backup.setTimeUpdated(now.toString());
        backup.setBackupType(backupType);
        backup.setSoftDelete(softDelete);
        backup.setRetentionInDays(retention != null ? retention : MAX_RETENTION_DAYS);
        backup.setDbSystemId(system.getId());
        backup.setDbSystemSnapshot(system.toSnapshotWire());
        backup.setDataStorageSizeInGBs(system.getDataStorageSizeInGBs());
        backup.setMysqlVersion(system.versionOfData());
        backup.setShapeName(system.getShapeName());
        backup.setFreeformTags(MysqlRequests.stringMap(details, "freeformTags"));
        backup.setDefinedTags(MysqlRequests.definedTags(details));
        backup.setEtag(Etags.newEtag());
        backup.setTenancyId(system.getTenancyId());
        backup.setRegion(system.getRegion());
        if (!realMode()) {
            backup.setLifecycleState("ACTIVE");
            backup.setBackupSizeInGBs(1);
            backups.put(backup.getId(), backup);
            return new Created(backup, completed("CREATE_BACKUP", "createbackup", backup, "CREATED"));
        }
        backup.setLifecycleState("CREATING");
        backup.setVolumeName(containers.backupVolumeName(backup.getId()));
        backup.setSourceState(system.getLifecycleState());
        String workRequestId = workRequests.inProgress(MysqlService.WR_SERVICE, "CREATE_BACKUP",
                backup.getCompartmentId(), resources(backup, "CREATED"));
        backup.setWorkRequestId(workRequestId);
        backups.put(backup.getId(), backup);
        events.begin("createbackup", backup);
        return new Created(backup, workRequestId);
    }

    /**
     * Records how the copy of a CREATING backup ended. Runs in the partition of the backup, like
     * {@link #finishDelete}.
     *
     * @param failure null when the copy succeeded
     * @return whether the backup keeps its data; false when it failed, or when a reset forgot it
     */
    synchronized boolean finishCreate(String backupId, long bytes, String failure) {
        StoredMysqlBackup backup = backups.get(backupId)
                .filter(found -> "CREATING".equals(found.getLifecycleState())).orElse(null);
        if (backup == null) {
            return false;
        }
        if (failure == null) {
            backup.setBackupSizeInGBs((int) Math.max(1, Math.ceilDiv(bytes, GIBIBYTE)));
        }
        settle(backup, failure == null ? "ACTIVE" : "FAILED", failure);
        events.end("createbackup", backup);
        return failure == null;
    }

    public StoredMysqlBackup getBackup(String backupId) {
        return backups.get(backupId).orElseThrow(() -> OciException.notAuthorizedOrNotFound(
                "Authorization failed or requested resource not found: backup " + backupId));
    }

    public List<StoredMysqlBackup> listBackups(String compartmentId, Filter filter, String sortBy, String sortOrder) {
        MysqlRequests.requireEnum(filter.lifecycleState(), LIFECYCLE_STATES, "lifecycleState");
        MysqlRequests.requireEnum(filter.softDelete(), SOFT_DELETE, "softDelete");
        MysqlRequests.requireEnum(filter.backupPreparationStatus(), PREPARATION_STATUSES, "backupPreparationStatus");
        MysqlRequests.requireEnum(filter.validationStatus(), VALIDATION_STATUSES, "validationStatus");
        MysqlRequests.requireEnum(filter.creationType(), CREATION_TYPES, "creationType");
        MysqlRequests.requireEnum(sortBy, SORT_FIELDS, "sortBy");
        MysqlRequests.requireEnum(sortOrder, SORT_ORDERS, "sortOrder");
        boolean byName = "displayName".equals(sortBy);
        Comparator<StoredMysqlBackup> order = byName ? Comparator.comparing(StoredMysqlBackup::getDisplayName)
                : Timestamps.byTime("timeUpdated".equals(sortBy)
                        ? StoredMysqlBackup::getTimeUpdated : StoredMysqlBackup::getTimeCreated);
        order = order.thenComparing(StoredMysqlBackup::getId);
        if (sortOrder != null ? "DESC".equals(sortOrder) : !byName) {
            order = order.reversed();
        }
        return backups.scan(k -> true).stream()
                .filter(b -> compartmentId.equals(b.getCompartmentId()))
                .filter(b -> matches(filter.backupId(), b.getId()))
                .filter(b -> matches(filter.lifecycleState(), b.getLifecycleState()))
                .filter(b -> matches(filter.dbSystemId(), b.getDbSystemId()))
                .filter(b -> matches(filter.displayName(), b.getDisplayName()))
                .filter(b -> matches(filter.softDelete(), b.getSoftDelete()))
                .filter(b -> matches(filter.backupPreparationStatus(), StoredMysqlBackup.PREPARATION_STATUS))
                .filter(b -> matches(filter.validationStatus(), StoredMysqlBackup.VALIDATION_STATUS))
                .filter(b -> matches(filter.creationType(), StoredMysqlBackup.CREATION_TYPE))
                .sorted(order)
                .toList();
    }

    private static boolean matches(String wanted, String actual) {
        return wanted == null || wanted.equals(actual);
    }

    public synchronized StoredMysqlBackup updateBackup(String backupId, Map<String, Object> details, String ifMatch) {
        StoredMysqlBackup backup = mutable(backupId, ifMatch, "updated", "ACTIVE");
        String softDelete = choice(details, "softDelete", SOFT_DELETE, backup.getSoftDelete());
        Integer retention = retention(details);
        if (MysqlRequests.string(details, "displayName") != null) {
            backup.setDisplayName(MysqlRequests.string(details, "displayName"));
        }
        if (details.containsKey("description")) {
            backup.setDescription(MysqlRequests.string(details, "description"));
        }
        backup.setSoftDelete(softDelete);
        if (retention != null) {
            backup.setRetentionInDays(retention);
        }
        if (MysqlRequests.stringMap(details, "freeformTags") != null) {
            backup.setFreeformTags(MysqlRequests.stringMap(details, "freeformTags"));
        }
        if (MysqlRequests.definedTags(details) != null) {
            backup.setDefinedTags(MysqlRequests.definedTags(details));
        }
        touch(backup);
        backups.put(backup.getId(), backup);
        events.updated(backup);
        return backup;
    }

    /** The SDK has no work request operation type for a move, so it is tracked as an UPDATE_BACKUP (inferred). */
    public synchronized String changeCompartment(String backupId, String compartmentId, String ifMatch) {
        StoredMysqlBackup backup = mutable(backupId, ifMatch, "moved", "ACTIVE");
        backup.setCompartmentId(compartmentId);
        touch(backup);
        backups.put(backup.getId(), backup);
        return workRequests.succeeded(MysqlService.WR_SERVICE, "UPDATE_BACKUP", compartmentId,
                resources(backup, "UPDATED"));
    }

    /**
     * Starts the deletion of a backup, which stays readable as DELETED. In real mode it is DELETING until
     * {@link #finishDelete}.
     */
    synchronized String delete(String backupId, String ifMatch) {
        StoredMysqlBackup backup = mutable(backupId, ifMatch, "deleted", "ACTIVE", "FAILED");
        backup.setLifecycleDetails(null);
        if (!realMode()) {
            backup.setLifecycleState("DELETED");
            touch(backup);
            backups.put(backup.getId(), backup);
            return completed("DELETE_BACKUP", "deletebackup", backup, "DELETED");
        }
        backup.setLifecycleState("DELETING");
        String workRequestId = workRequests.inProgress(MysqlService.WR_SERVICE, "DELETE_BACKUP",
                backup.getCompartmentId(), resources(backup, "DELETED"));
        backup.setWorkRequestId(workRequestId);
        touch(backup);
        backups.put(backup.getId(), backup);
        events.begin("deletebackup", backup);
        return workRequestId;
    }

    /** Records how the removal of a DELETING backup's data ended. A FAILED one can be deleted again. */
    synchronized void finishDelete(String backupId, String failure) {
        backups.get(backupId).filter(found -> "DELETING".equals(found.getLifecycleState())).ifPresent(backup -> {
            if (failure == null) {
                backup.setVolumeName(null);
            }
            settle(backup, failure == null ? "DELETED" : "FAILED", failure);
            if (failure == null) {
                events.end("deletebackup", backup);
            }
        });
    }

    /**
     * An ACTIVE backup to create a DB system from, in the caller's tenancy and region. One taken in mock mode has
     * no data, so real mode refuses it.
     */
    StoredMysqlBackup requireRestorable(String backupId) {
        StoredMysqlBackup found = backups.get(backupId)
                .filter(backup -> "ACTIVE".equals(backup.getLifecycleState()))
                .orElseThrow(() -> OciException.relatedResourceNotAuthorizedOrNotFound(
                        "Authorization failed or requested resource not found: backup " + backupId));
        if (realMode() && found.getVolumeName() == null) {
            throw OciException.invalidParameter("Backup " + backupId + " was taken in mock mode and has no data");
        }
        return found;
    }

    /** Records that the data of a backup that cannot be restored is gone, so the next start does not look for it. */
    synchronized void forgetData(String backupId) {
        backups.get(backupId).ifPresent(backup -> {
            backup.setVolumeName(null);
            backups.put(backupId, backup);
        });
    }

    /** Whether some backup still has its data in {@code volumeName}. */
    boolean holds(String volumeName) {
        return allBackups().stream().anyMatch(backup -> volumeName.equals(backup.getVolumeName()));
    }

    /** Every backup of every tenancy and region, for startup, shutdown and reset. */
    List<StoredMysqlBackup> allBackups() {
        return TenancyAwareStorageBackend.scanAll(backups);
    }

    /** Forgets every backup. The caller removes their data. */
    synchronized void clear() {
        backups.clear();
    }

    private void settle(StoredMysqlBackup backup, String state, String failure) {
        backup.setLifecycleState(state);
        backup.setLifecycleDetails(failure);
        touch(backup);
        finishWorkRequest(backup);
        if (failure == null) {
            LOG.infov("Backup {0} of DB system {1} is {2}", backup.getId(), backup.getDbSystemId(), state);
        } else {
            LOG.warnv("Backup {0} of DB system {1} is {2}: {3}", backup.getId(), backup.getDbSystemId(), state,
                    failure);
        }
    }

    /**
     * Finishes the work request of a settled backup. The backup keeps its id until then, so a stop in between
     * leaves it for the next start.
     */
    synchronized void finishWorkRequest(StoredMysqlBackup backup) {
        backups.put(backup.getId(), backup);
        String failure = backup.getLifecycleDetails();
        List<StoredWorkRequest.ErrorEntry> errors = failure == null ? List.of()
                : List.of(new StoredWorkRequest.ErrorEntry("InternalServerError", failure));
        workRequests.finish(backup.getTenancyId(), backup.getRegion(), backup.getWorkRequestId(),
                failure == null ? "SUCCEEDED" : "FAILED", errors);
        backup.setWorkRequestId(null);
        backups.put(backup.getId(), backup);
    }

    /** The work request and the events of an operation that is done when its request returns. */
    private String completed(String operationType, String event, StoredMysqlBackup backup, String actionType) {
        events.begin(event, backup);
        events.end(event, backup);
        return workRequests.succeeded(MysqlService.WR_SERVICE, operationType, backup.getCompartmentId(),
                resources(backup, actionType));
    }

    /**
     * The backup, when its etag matches and it is in one of {@code states}. A state an operation passes through
     * is refused with {@code 409 IncorrectState}, which OCI SDKs retry, and a settled one with
     * {@code 409 Conflict}, which they do not, as for DB systems.
     */
    private StoredMysqlBackup mutable(String backupId, String ifMatch, String action, String... states) {
        StoredMysqlBackup backup = getBackup(backupId);
        Etags.checkIfMatch(ifMatch, backup.getEtag());
        if (!List.of(states).contains(backup.getLifecycleState())) {
            String message = "Backup " + backupId + " is " + backup.getLifecycleState() + " and cannot be " + action;
            throw TRANSIENT_STATES.contains(backup.getLifecycleState())
                    ? new OciException("IncorrectState", message, 409) : OciException.conflict(message);
        }
        return backup;
    }

    private static Integer retention(Map<String, Object> details) {
        Integer days = MysqlRequests.integer(details, "retentionInDays");
        if (days != null && (days < 1 || days > MAX_RETENTION_DAYS)) {
            throw OciException.invalidParameter("retentionInDays must be from 1 to " + MAX_RETENTION_DAYS);
        }
        return days;
    }

    private static String choice(Map<String, Object> details, String key, Set<String> allowed, String fallback) {
        String value = MysqlRequests.string(details, key);
        MysqlRequests.requireEnum(value, allowed, key);
        return value != null ? value : fallback;
    }

    private void touch(StoredMysqlBackup backup) {
        backup.setTimeUpdated(clock.instant().toString());
        backup.setEtag(Etags.newEtag());
    }

    private static List<StoredWorkRequest.Resource> resources(StoredMysqlBackup backup, String actionType) {
        return List.of(WorkRequestService.resource(ENTITY_TYPE, actionType, backup.getId(),
                BASE_PATH + backup.getId()));
    }
}
