package io.floci.oci.services.compute.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * A VnicAttachment (oci-go-sdk/core/vnic_attachment.go): the instance's primary VNIC, made at launch,
 * or a secondary one from AttachVnic.
 */
@RegisterForReflection
public record StoredVnicAttachment(String id, String instanceId, String compartmentId, String availabilityDomain,
                                   String subnetId, String vnicId, String displayName, int nicIndex,
                                   String lifecycleState, String timeCreated) {

    public StoredVnicAttachment withLifecycleState(String state) {
        return new StoredVnicAttachment(id, instanceId, compartmentId, availabilityDomain, subnetId, vnicId,
                displayName, nicIndex, state, timeCreated);
    }

    public StoredVnicAttachment withCompartmentId(String newCompartmentId) {
        return new StoredVnicAttachment(id, instanceId, newCompartmentId, availabilityDomain, subnetId, vnicId,
                displayName, nicIndex, lifecycleState, timeCreated);
    }

    @JsonIgnore
    public boolean isLive() {
        return "ATTACHING".equals(lifecycleState) || "ATTACHED".equals(lifecycleState);
    }
}
