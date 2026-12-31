package io.floci.oci.services.compute;

import io.floci.oci.core.common.OciEvents;
import io.floci.oci.services.compute.model.StoredBootVolume;
import io.floci.oci.services.compute.model.StoredVolume;

import java.util.List;

/**
 * The events block and boot volumes emit (Events/Reference/eventsproducers.htm). Their operations finish
 * within the request, so {@code .begin} and {@code .end} come together.
 */
final class BlockVolumeEvents {

    private final OciEvents events;

    BlockVolumeEvents(OciEvents events) {
        this.events = events;
    }

    void created(StoredVolume volume) {
        emit("createvolume", volume);
    }

    void updated(StoredVolume volume) {
        emit("updatevolume", volume);
    }

    void deleted(StoredVolume volume) {
        emit("deletevolume", volume);
    }

    void updated(StoredBootVolume volume) {
        emit("updatebootvolume", volume);
    }

    void deleted(StoredBootVolume volume) {
        emit("deletebootvolume", volume);
    }

    private void emit(String operation, StoredVolume volume) {
        emit(operation, volume.getCompartmentId(), volume.getDisplayName(), volume.getId(),
                volume.getAvailabilityDomain());
    }

    private void emit(String operation, StoredBootVolume volume) {
        emit(operation, volume.compartmentId(), volume.displayName(), volume.id(), volume.availabilityDomain());
    }

    private void emit(String operation, String compartmentId, String displayName, String id,
                      String availabilityDomain) {
        for (String phase : List.of(".begin", ".end")) {
            events.emit(new OciEvents.Event("com.oraclecloud.blockvolumes." + operation + phase, "BlockVolumes",
                    compartmentId, displayName, id, availabilityDomain, null, null, null));
        }
    }
}
