package io.floci.oci.services.compute.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Map;

/**
 * A BootVolume (oci-go-sdk/core/boot_volume.go), created with its instance from the launch image.
 * The instance's container filesystem is its disk; in real mode a Docker image committed from that
 * container keeps it when the container is created again (a volume attachment, or a launch from
 * this preserved boot volume).
 */
@RegisterForReflection
public record StoredBootVolume(String id, String compartmentId, String availabilityDomain, String displayName,
                               String imageId, long sizeInGBs, long vpusPerGB, String lifecycleState,
                               String timeCreated, Map<String, String> freeformTags,
                               Map<String, Map<String, Object>> definedTags) {

    public StoredBootVolume withLifecycleState(String state) {
        return new StoredBootVolume(id, compartmentId, availabilityDomain, displayName, imageId, sizeInGBs,
                vpusPerGB, state, timeCreated, freeformTags, definedTags);
    }

    public StoredBootVolume withChanges(String newDisplayName, long newSizeInGBs, long newVpusPerGB,
                                        Map<String, String> newFreeformTags,
                                        Map<String, Map<String, Object>> newDefinedTags) {
        return new StoredBootVolume(id, compartmentId, availabilityDomain, newDisplayName, imageId, newSizeInGBs,
                newVpusPerGB, lifecycleState, timeCreated, newFreeformTags, newDefinedTags);
    }
}
