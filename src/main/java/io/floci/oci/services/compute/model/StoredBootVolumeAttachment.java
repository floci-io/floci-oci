package io.floci.oci.services.compute.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

/** A BootVolumeAttachment (oci-go-sdk/core/boot_volume_attachment.go). */
@RegisterForReflection
public record StoredBootVolumeAttachment(String id, String instanceId, String bootVolumeId, String compartmentId,
                                         String availabilityDomain, String displayName, String lifecycleState,
                                         String timeCreated, String timeUpdated) {

    public StoredBootVolumeAttachment withLifecycleState(String state, String now) {
        return new StoredBootVolumeAttachment(id, instanceId, bootVolumeId, compartmentId, availabilityDomain,
                displayName, state, timeCreated, now);
    }

    public StoredBootVolumeAttachment withCompartmentId(String newCompartmentId, String now) {
        return new StoredBootVolumeAttachment(id, instanceId, bootVolumeId, newCompartmentId, availabilityDomain,
                displayName, lifecycleState, timeCreated, now);
    }
}
