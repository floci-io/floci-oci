package io.floci.oci.services.database;

import io.floci.oci.core.common.OciEvents;
import io.floci.oci.services.database.model.StoredAutonomousDatabase;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * The lifecycle events Autonomous Databases emit (adbsb/autonomous-database-events.html), named by the work
 * request that tracks the operation.
 */
final class AutonomousDatabaseEvents {

    private final OciEvents events;

    AutonomousDatabaseEvents(OciEvents events) {
        this.events = events;
    }

    void begin(String operationType, StoredAutonomousDatabase database) {
        emit(type(operationType) + ".begin", database);
    }

    void end(String operationType, StoredAutonomousDatabase database) {
        emit(type(operationType) + ".end", database);
    }

    /** An update that changes one of these has its own events next to the ones of the update. */
    void changed(StoredAutonomousDatabase database, String previousName, Map<String, Object> previous) {
        Map<String, Object> now = database.getAttributes();
        if (!Objects.equals(previousName, database.getDbName())) {
            beginAndEnd("changeautonomousdatabasename", database);
        }
        if (!Objects.equals(previous.get("whitelistedIps"), now.get("whitelistedIps"))) {
            beginAndEnd("updateautonomousdatabaseacl", database);
        }
        if (!Objects.equals(previous.get("openMode"), now.get("openMode"))) {
            beginAndEnd("updateautonomousdatabaseopenmode", database);
        }
        boolean scales = Boolean.TRUE.equals(now.get("isAutoScalingEnabled"));
        if (scales != Boolean.TRUE.equals(previous.get("isAutoScalingEnabled"))) {
            emit(scales ? "autonomousdatabaseautoscaleenabled" : "autonomousdatabaseautoscaledisabled", database);
        }
    }

    void walletGenerated(StoredAutonomousDatabase database) {
        emit("generateautonomousdatabasewallet", database);
    }

    private static String type(String operationType) {
        return "CREATE_AUTONOMOUS_DATABASE".equals(operationType) ? "autonomous.database.instance.create"
                : operationType.toLowerCase(Locale.ROOT).replace("_", "");
    }

    private void beginAndEnd(String operation, StoredAutonomousDatabase database) {
        emit(operation + ".begin", database);
        emit(operation + ".end", database);
    }

    @SuppressWarnings("unchecked")
    private void emit(String operation, StoredAutonomousDatabase database) {
        Map<String, Object> attributes = database.getAttributes();
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("cpuCoreCount", attributes.get("cpuCoreCount"));
        details.put("lifecycleState", database.getLifecycleState());
        details.put("dataStorageSizeInTBs", attributes.get("dataStorageSizeInTBs"));
        details.put("timeCreated", database.getTimeCreated());
        details.put("autonomousDatabaseType", Boolean.TRUE.equals(attributes.get("isDedicated"))
                ? "Dedicated Infrastructure" : "Serverless Infrastructure");
        events.emit(new OciEvents.Event("com.oraclecloud.databaseservice." + operation, "databaseservice",
                database.getCompartmentId(), database.getDisplayName(), database.getId(),
                (String) attributes.get("availabilityDomain"),
                (Map<String, String>) attributes.get("freeformTags"),
                (Map<String, Map<String, Object>>) attributes.get("definedTags"), details));
    }
}
