package io.floci.oci.services.compute;

import io.floci.oci.core.common.OciEvents;
import io.floci.oci.services.compute.model.StoredImage;

/** The events a custom image emits (Events/Reference/eventsproducers.htm). Oracle's example has no tags or details. */
final class ComputeImageEvents {

    private final OciEvents events;

    ComputeImageEvents(OciEvents events) {
        this.events = events;
    }

    void createBegin(StoredImage image) {
        emit("createimage.begin", image);
    }

    void createEnd(StoredImage image) {
        emit("createimage.end", image);
    }

    void updated(StoredImage image) {
        emit("updateimage", image);
    }

    /** Oracle: "Change image compartment doesn't include the resource name or availability domain." */
    void moved(StoredImage image) {
        emit("moveimage", image, null, OciEvents.NO_AVAILABILITY_DOMAIN);
    }

    void deleted(StoredImage image) {
        emit("deleteimage", image);
    }

    private void emit(String operation, StoredImage image) {
        emit(operation, image, image.getDisplayName(), null);
    }

    private void emit(String operation, StoredImage image, String name, String availabilityDomain) {
        events.emit(new OciEvents.Event("com.oraclecloud.computeapi." + operation, "ComputeApi",
                image.getCompartmentId(), name, image.getId(), availabilityDomain, null, null, null));
    }
}
