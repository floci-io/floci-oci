package io.floci.oci.services.kms;

import io.floci.oci.core.common.OciEvents;
import io.floci.oci.services.kms.model.StoredKey;
import io.floci.oci.services.kms.model.StoredKey.StoredKeyVersion;
import io.floci.oci.services.kms.model.StoredVault;

import java.util.Map;

/**
 * The events vaults, keys and key versions emit (KeyManagement/Tasks/event_notification.htm), each with a
 * {@code .begin} and an {@code .end}. Oracle lists none for updating a vault or a key.
 */
final class KmsEvents {

    private final OciEvents events;

    KmsEvents(OciEvents events) {
        this.events = events;
    }

    void vault(String operation, StoredVault vault) {
        emit(operation + ".begin", vault, vault.getCompartmentId());
        emit(operation + ".end", vault, vault.getCompartmentId());
    }

    /** {@code .begin} carries the compartment the vault leaves and {@code .end} the one it is in now. */
    void vaultMoved(StoredVault vault, String from) {
        emit("changevaultcompartment.begin", vault, from);
        emit("changevaultcompartment.end", vault, vault.getCompartmentId());
    }

    void key(String operation, StoredKey key) {
        emit(operation, key, Map.of("vaultId", key.getVaultId()));
    }

    /** Oracle's example names the key as the resource and the new version in the details. */
    void keyVersionCreated(StoredKey key, StoredKeyVersion version) {
        emit("createkeyversion", key, Map.of("vaultId", key.getVaultId(), "keyId", key.getId(),
                "keyversionId", version.getId()));
    }

    private void emit(String operation, StoredVault vault, String compartmentId) {
        send(operation, compartmentId, vault.getDisplayName(), vault.getId(), null);
    }

    private void emit(String operation, StoredKey key, Map<String, Object> details) {
        send(operation + ".begin", key.getCompartmentId(), key.getDisplayName(), key.getId(), details);
        send(operation + ".end", key.getCompartmentId(), key.getDisplayName(), key.getId(), details);
    }

    private void send(String operation, String compartmentId, String name, String id, Map<String, Object> details) {
        events.emit(new OciEvents.Event("com.oraclecloud.keymanagementservice." + operation, "KeyManagementService",
                compartmentId, name, id, null, null, null, details));
    }
}
