package io.floci.oci.services.compute.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Map;

/**
 * A BootVolume (oci-go-sdk/core/boot_volume.go), created with its instance from the launch image.
 * There is no disk behind it: the instance's container filesystem plays that part.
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
}
