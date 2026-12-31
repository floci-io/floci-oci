package io.floci.oci.services.mysql;

import io.floci.oci.core.common.OciEvents;
import io.floci.oci.services.mysql.model.StoredMysqlBackup;
import io.floci.oci.services.mysql.model.StoredMysqlDbSystem;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The events DB systems and backups emit (mysql-database/doc/db-system-events.html and backup-events.html).
 */
final class MysqlEvents {

    private final OciEvents events;

    MysqlEvents(OciEvents events) {
        this.events = events;
    }

    void begin(String operation, StoredMysqlDbSystem system) {
        emit(operation + ".begin", system);
    }

    void end(String operation, StoredMysqlDbSystem system) {
        emit(operation + ".end", system);
    }

    void begin(String operation, StoredMysqlBackup backup) {
        emit(operation + ".begin", backup);
    }

    void end(String operation, StoredMysqlBackup backup) {
        emit(operation + ".end", backup);
    }

    /** The one backup event without phases. */
    void updated(StoredMysqlBackup backup) {
        emit("updatebackup", backup);
    }

    private void emit(String operation, StoredMysqlDbSystem system) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("lifecycleState", system.getLifecycleState());
        details.put("lifecycleDetails", system.getLifecycleDetails());
        details.put("timeCreated", system.getTimeCreated());
        details.put("timeUpdated", system.getTimeUpdated());
        details.put("configurationId", system.getConfigurationId());
        details.put("shapeName", system.getShapeName());
        events.emit(new OciEvents.Event("com.oraclecloud.mysqlaas." + operation, "Mysqlaas",
                system.getCompartmentId(), system.getDisplayName(), system.getId(), system.getAvailabilityDomain(),
                system.getFreeformTags(), system.getDefinedTags(), details));
    }

    private void emit(String operation, StoredMysqlBackup backup) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("timeCreated", backup.getTimeCreated());
        details.put("timeUpdated", backup.getTimeUpdated());
        details.put("lifecycleState", backup.getLifecycleState());
        details.put("lifecycleDetails", backup.getLifecycleDetails());
        details.put("backupType", backup.getBackupType());
        details.put("creationType", StoredMysqlBackup.CREATION_TYPE);
        details.put("dbSystemId", backup.getDbSystemId());
        events.emit(new OciEvents.Event("com.oraclecloud.mysqlaas." + operation, "Mysqlaas",
                backup.getCompartmentId(), backup.getDisplayName(), backup.getId(),
                (String) backup.getDbSystemSnapshot().get("availabilityDomain"),
                backup.getFreeformTags(), backup.getDefinedTags(), details));
    }
}
