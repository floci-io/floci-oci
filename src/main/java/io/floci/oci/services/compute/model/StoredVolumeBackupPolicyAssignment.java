package io.floci.oci.services.compute.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

/** A VolumeBackupPolicyAssignment (oci-go-sdk/core/volume_backup_policy_assignment.go). */
@RegisterForReflection
public record StoredVolumeBackupPolicyAssignment(String id, String assetId, String policyId, String xrcKmsKeyId,
                                                 String timeCreated, String etag) {
}
