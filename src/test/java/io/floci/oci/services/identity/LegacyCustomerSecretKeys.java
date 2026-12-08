package io.floci.oci.services.identity;

import io.floci.oci.services.identity.model.StoredCustomerSecretKey;

/** Turns a Customer Secret Key into one stored before floci-oci kept secrets, for tests in other packages. */
public final class LegacyCustomerSecretKeys {

    private LegacyCustomerSecretKeys() {
    }

    public static void forgetSecret(CustomerSecretKeyService keys, String userId, String accessKey) {
        StoredCustomerSecretKey key = keys.list(userId).stream()
                .filter(k -> accessKey.equals(k.getId()))
                .findFirst()
                .orElseThrow();
        key.setSecret(null);
        keys.store(key);
    }
}
