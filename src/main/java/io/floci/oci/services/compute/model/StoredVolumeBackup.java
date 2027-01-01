package io.floci.oci.services.compute.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Map;

/**
 * A VolumeBackup (oci-go-sdk/core/volume_backup.go). In real mode a Docker named volume of its own holds the
 * files, so the backup outlives the volume it was taken of.
 *
 * @param sizeInGBs the size of the volume when the backup was taken, the least a restored volume can have
 * @param usedBytes what the files take, 0 until they are copied and in mock mode
 * @param filesRemoved whether the Docker named volume of a TERMINATED backup is gone
 */
@RegisterForReflection
public record StoredVolumeBackup(String id, String compartmentId, String volumeId, String displayName, String type,
                                 String kmsKeyId, long sizeInGBs, long usedBytes, String lifecycleState,
                                 boolean filesRemoved, String timeCreated, String etag,
                                 Map<String, String> freeformTags, Map<String, Map<String, Object>> definedTags) {

    public StoredVolumeBackup withState(String state, long bytes, String newEtag) {
        return new StoredVolumeBackup(id, compartmentId, volumeId, displayName, type, kmsKeyId, sizeInGBs, bytes,
                state, filesRemoved, timeCreated, newEtag, freeformTags, definedTags);
    }

    public StoredVolumeBackup withFilesRemoved() {
        return new StoredVolumeBackup(id, compartmentId, volumeId, displayName, type, kmsKeyId, sizeInGBs, usedBytes,
                lifecycleState, true, timeCreated, etag, freeformTags, definedTags);
    }

    public StoredVolumeBackup withCompartmentId(String compartment, String newEtag) {
        return new StoredVolumeBackup(id, compartment, volumeId, displayName, type, kmsKeyId, sizeInGBs, usedBytes,
                lifecycleState, filesRemoved, timeCreated, newEtag, freeformTags, definedTags);
    }

    public StoredVolumeBackup withChanges(String name, String key, Map<String, String> freeform,
                                          Map<String, Map<String, Object>> defined, String newEtag) {
        return new StoredVolumeBackup(id, compartmentId, volumeId, name, type, key, sizeInGBs, usedBytes,
                lifecycleState, filesRemoved, timeCreated, newEtag, freeform, defined);
    }
}
