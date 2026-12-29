package io.floci.oci.services.psql;

import io.floci.oci.core.common.OciEvents;
import io.floci.oci.services.psql.model.StoredBackup;
import io.floci.oci.services.psql.model.StoredDbSystem;

import java.util.Map;

/**
 * The events DB systems and backups emit (postgresql/events.htm), named by the work request that tracks the
 * operation. Moving a DB system or a backup has no event in Oracle's reference.
 */
final class PsqlEvents {

    private static final Map<String, String> TYPES = Map.of(
            "CREATE_POSTGRESQL_DB_SYSTEM", "createdbsystem",
            "UPDATE_POSTGRESQL_DB_SYSTEM", "updatedbsystem",
            "DELETE_POSTGRESQL_DB_SYSTEM", "deletedbsystem",
            "CREATE_POSTGRESQL_DB_SYSTEM_BACKUP", "createbackup",
            "DELETE_POSTGRESQL_DB_SYSTEM_BACKUP", "deletebackup");

    private final OciEvents events;

    PsqlEvents(OciEvents events) {
        this.events = events;
    }

    void begin(String operationType, StoredDbSystem system) {
        emit(operationType, ".begin", system);
    }

    void end(String operationType, StoredDbSystem system) {
        emit(operationType, ".end", system);
    }

    void begin(String operationType, StoredBackup backup) {
        emit(operationType, ".begin", backup);
    }

    void end(String operationType, StoredBackup backup) {
        emit(operationType, ".end", backup);
    }

    private void emit(String operationType, String phase, StoredDbSystem system) {
        events.emit(new OciEvents.Event("com.oraclecloud.postgresql." + TYPES.get(operationType) + phase,
                "postgresql", system.getCompartmentId(), system.getDisplayName(), system.getId(), null,
                system.getFreeformTags(), system.getDefinedTags(), null));
    }

    private void emit(String operationType, String phase, StoredBackup backup) {
        events.emit(new OciEvents.Event("com.oraclecloud.postgresql." + TYPES.get(operationType) + phase,
                "postgresql", backup.getCompartmentId(), backup.getDisplayName(), backup.getId(), null,
                backup.getFreeformTags(), backup.getDefinedTags(), null));
    }
}
