package io.floci.oci.services.compute.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

/** A VnicAttachment (oci-go-sdk/core/vnic_attachment.go): the instance's primary VNIC. */
@RegisterForReflection
public record StoredVnicAttachment(String id, String instanceId, String compartmentId, String availabilityDomain,
                                   String subnetId, String vnicId, String displayName, int nicIndex,
                                   String lifecycleState, String timeCreated) {

    public StoredVnicAttachment withLifecycleState(String state) {
        return new StoredVnicAttachment(id, instanceId, compartmentId, availabilityDomain, subnetId, vnicId,
                displayName, nicIndex, state, timeCreated);
    }
}
