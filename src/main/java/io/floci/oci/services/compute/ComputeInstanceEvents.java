package io.floci.oci.services.compute;

import io.floci.oci.core.common.OciEvents;
import io.floci.oci.services.compute.model.StoredInstance;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * The events an instance emits, with the payload of Oracle's instance examples
 * (Events/Reference/eventsproducers.htm). An operation has a {@code .begin} event when it is accepted
 * and an {@code .end} event when it has succeeded; UpdateInstance has a single one, when its changes
 * are in place. The shape is the one the container has, not one a resize has yet to apply.
 */
final class ComputeInstanceEvents {

    static final String LAUNCH = "launchinstance";
    static final String TERMINATE = "terminateinstance";
    static final String CHANGE_COMPARTMENT = "changeinstancecompartment";

    private static final String TYPE_PREFIX = "com.oraclecloud.computeapi.";
    private static final String SOURCE = "ComputeApi";

    private final OciEvents events;

    ComputeInstanceEvents(OciEvents events) {
        this.events = events;
    }

    void begin(String operation, StoredInstance instance) {
        emit(operation + ".begin", instance, null);
    }

    void end(String operation, StoredInstance instance) {
        emit(operation + ".end", instance, null);
    }

    void actionBegin(String action, StoredInstance instance) {
        emit("instanceaction.begin", instance, action);
    }

    void actionEnd(String action, StoredInstance instance) {
        emit("instanceaction.end", instance, action);
    }

    void updated(StoredInstance instance) {
        emit("updateinstance", instance, null);
    }

    private void emit(String type, StoredInstance instance, String action) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("imageId", instance.getImageId());
        if (action != null) {
            details.put("instanceActionType", action.toLowerCase(Locale.ROOT));
        }
        details.put("shape", instance.getAttributes()
                .getOrDefault(ComputeService.APPLIED_SHAPE, instance.getShape()));
        details.put("type", "CustomerVmi");
        events.emit(new OciEvents.Event(TYPE_PREFIX + type, SOURCE, instance.getCompartmentId(),
                instance.getDisplayName(), instance.getId(), instance.getAvailabilityDomain(),
                instance.getFreeformTags(), instance.getDefinedTags(), details));
    }
}
