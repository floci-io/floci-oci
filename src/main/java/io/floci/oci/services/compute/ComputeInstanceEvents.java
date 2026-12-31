package io.floci.oci.services.compute;

import io.floci.oci.core.common.OciEvents;
import io.floci.oci.services.compute.model.StoredInstance;

import java.util.LinkedHashMap;
import java.util.List;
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
    static final String ATTACH_VOLUME = "attachvolume";
    static final String DETACH_VOLUME = "detachvolume";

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

    /** Oracle's reference says the volume attachment events carry no additional details. */
    void volumeBegin(String operation, StoredInstance instance) {
        send(operation + ".begin", instance, null);
    }

    void volumeEnd(String operation, StoredInstance instance) {
        send(operation + ".end", instance, null);
    }

    /** Oracle's VNIC example names the instance as the resource and carries only the subnet as its details. */
    void vnicAttached(StoredInstance instance, String subnetId) {
        emitVnic("attachvnic", instance, subnetId);
    }

    void vnicDetached(StoredInstance instance, String subnetId) {
        emitVnic("detachvnic", instance, subnetId);
    }

    private void emitVnic(String operation, StoredInstance instance, String subnetId) {
        for (String phase : List.of(".begin", ".end")) {
            events.emit(new OciEvents.Event(TYPE_PREFIX + operation + phase, SOURCE, instance.getCompartmentId(),
                    instance.getDisplayName(), instance.getId(), instance.getAvailabilityDomain(), null, null,
                    Map.of("subnetId", subnetId)));
        }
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
        send(type, instance, details);
    }

    private void send(String type, StoredInstance instance, Map<String, Object> details) {
        events.emit(new OciEvents.Event(TYPE_PREFIX + type, SOURCE, instance.getCompartmentId(),
                instance.getDisplayName(), instance.getId(), instance.getAvailabilityDomain(),
                instance.getFreeformTags(), instance.getDefinedTags(), details));
    }
}
