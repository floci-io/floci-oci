package io.floci.oci.services.compute.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * A VolumeAttachment (oci-go-sdk/core/volume_attachment.go), discriminated by {@code attachmentType}:
 * {@code paravirtualized}, {@code iscsi} or {@code emulated}. {@code mountPath} is floci-oci's own: where
 * the volume's Docker named volume is mounted in the instance container; {@code workRequestId} is the
 * attach or detach work request still open on it, or null.
 */
@RegisterForReflection
public record StoredVolumeAttachment(String id, String instanceId, String volumeId, String compartmentId,
                                     String availabilityDomain, String attachmentType, String device,
                                     String displayName, boolean readOnly, boolean shareable,
                                     boolean pvEncryptionInTransitEnabled, String mountPath, String lifecycleState,
                                     String timeCreated, String workRequestId, boolean volumeCreatedDuringLaunch) {

    /** This attachment in {@code state}, with {@code pendingWorkRequestId} as the work request still open on it. */
    public StoredVolumeAttachment withState(String state, String pendingWorkRequestId) {
        return new StoredVolumeAttachment(id, instanceId, volumeId, compartmentId, availabilityDomain, attachmentType,
                device, displayName, readOnly, shareable, pvEncryptionInTransitEnabled, mountPath, state, timeCreated,
                pendingWorkRequestId, volumeCreatedDuringLaunch);
    }

    public StoredVolumeAttachment withCompartmentId(String newCompartmentId) {
        return new StoredVolumeAttachment(id, instanceId, volumeId, newCompartmentId, availabilityDomain,
                attachmentType, device, displayName, readOnly, shareable, pvEncryptionInTransitEnabled, mountPath,
                lifecycleState, timeCreated, workRequestId, volumeCreatedDuringLaunch);
    }

    @JsonIgnore
    public boolean isLive() {
        return "ATTACHING".equals(lifecycleState) || "ATTACHED".equals(lifecycleState)
                || "DETACHING".equals(lifecycleState);
    }
}
