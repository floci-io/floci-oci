package io.floci.oci.services.functions;

import io.floci.oci.core.common.OciEvents;
import io.floci.oci.services.functions.model.StoredApplication;
import io.floci.oci.services.functions.model.StoredFunction;

/** The events applications and functions emit (Events/Reference/eventsproducers.htm), whose examples have no tags. */
final class FunctionEvents {

    private static final String PRODUCER = "functions";

    private final OciEvents events;

    FunctionEvents(OciEvents events) {
        this.events = events;
    }

    void application(String operation, StoredApplication application) {
        emit(operation, application.getCompartmentId(), application.getDisplayName(), application.getId());
    }

    void function(String operation, StoredFunction function) {
        emit(operation, function.getCompartmentId(), function.getDisplayName(), function.getId());
    }

    private void emit(String operation, String compartmentId, String name, String id) {
        events.emit(new OciEvents.Event("com.oraclecloud." + PRODUCER + "." + operation, PRODUCER, compartmentId,
                name, id, null, null, null, null));
    }
}
