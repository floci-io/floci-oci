package io.floci.oci.services.mysql;

import io.floci.oci.core.common.OciEvents;
import io.floci.oci.services.mysql.model.StoredMysqlDbSystem;

import java.util.LinkedHashMap;
import java.util.Map;

/** The events DB systems emit (mysql-database/doc/db-system-events.html). */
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
}
