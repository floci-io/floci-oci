package io.floci.oci.services.compute.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Map;

/**
 * A BlockVolumeReplica (oci-go-sdk/core/block_volume_replica.go): the copy of a block volume that
 * its {@code blockVolumeReplicas} asks for, in another region or another availability domain of the
 * same region. {@code region} is where it lives, the only region that serves it. floci-oci volumes
 * hold no data, so nothing is copied.
 */
@RegisterForReflection
public record StoredBlockVolumeReplica(String id, String region, String availabilityDomain, String compartmentId,
                                       String displayName, String blockVolumeId, long sizeInGBs, String kmsKeyId,
                                       String lifecycleState, String timeCreated, String timeLastSynced,
                                       Map<String, String> freeformTags,
                                       Map<String, Map<String, Object>> definedTags) {

    public StoredBlockVolumeReplica withLifecycleState(String state) {
        return new StoredBlockVolumeReplica(id, region, availabilityDomain, compartmentId, displayName, blockVolumeId,
                sizeInGBs, kmsKeyId, state, timeCreated, timeLastSynced, freeformTags, definedTags);
    }

    @JsonIgnore
    public boolean isLive() {
        return !"TERMINATING".equals(lifecycleState) && !"TERMINATED".equals(lifecycleState);
    }
}
