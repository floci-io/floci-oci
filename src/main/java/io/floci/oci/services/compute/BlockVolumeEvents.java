package io.floci.oci.services.compute;

import io.floci.oci.core.common.OciEvents;
import io.floci.oci.services.compute.model.StoredBootVolume;
import io.floci.oci.services.compute.model.StoredVolume;
import io.floci.oci.services.compute.model.StoredVolumeBackup;

import java.util.List;

/**
 * The events block volumes, their backups and boot volumes emit (Events/Reference/eventsproducers.htm). Most
 * operations finish within the request, so {@code .begin} and {@code .end} come together.
 */
final class BlockVolumeEvents {

    private final OciEvents events;

    BlockVolumeEvents(OciEvents events) {
        this.events = events;
    }

    void created(StoredVolume volume) {
        creating(volume);
        filled(volume);
    }

    /** A volume made from a backup is created once the files are in it, which is when {@link #filled} comes. */
    void creating(StoredVolume volume) {
        emit("createvolume.begin", volume.getCompartmentId(), volume.getDisplayName(), volume.getId(),
                volume.getAvailabilityDomain());
    }

    void filled(StoredVolume volume) {
        emit("createvolume.end", volume.getCompartmentId(), volume.getDisplayName(), volume.getId(),
                volume.getAvailabilityDomain());
    }

    void backup(String operation, StoredVolumeBackup backup) {
        emit(operation, backup.compartmentId(), backup.displayName(), backup.id(), null);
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
        emitBoth(operation, volume.getCompartmentId(), volume.getDisplayName(), volume.getId(),
                volume.getAvailabilityDomain());
    }

    private void emit(String operation, StoredBootVolume volume) {
        emitBoth(operation, volume.compartmentId(), volume.displayName(), volume.id(), volume.availabilityDomain());
    }

    private void emitBoth(String operation, String compartmentId, String displayName, String id,
                          String availabilityDomain) {
        for (String phase : List.of(".begin", ".end")) {
            emit(operation + phase, compartmentId, displayName, id, availabilityDomain);
        }
    }

    private void emit(String type, String compartmentId, String displayName, String id, String availabilityDomain) {
        events.emit(new OciEvents.Event("com.oraclecloud.blockvolumes." + type, "BlockVolumes",
                compartmentId, displayName, id, availabilityDomain, null, null, null));
    }
}
