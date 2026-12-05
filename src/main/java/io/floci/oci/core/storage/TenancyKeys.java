package io.floci.oci.core.storage;

import io.floci.core.storage.ScopeKeyCodec;

import java.util.Optional;

/**
 * floci-oci's storage keys: {@code <partition>/<key>}, where a partition is a tenancy OCID in a
 * global store and {@code <tenancy>:<region>} in a regional one. A stored key belongs to the
 * partition before its first slash, when that slash is past the first character. A bare key from
 * before multi-tenancy moves into the current partition on a {@code get} that misses it, and reads
 * across every partition include it.
 */
final class TenancyKeys implements ScopeKeyCodec {

    static final TenancyKeys INSTANCE = new TenancyKeys();

    private TenancyKeys() {
    }

    @Override
    public String prefix(String partition) {
        return partition + "/";
    }

    @Override
    public Optional<String> scopeOf(String storedKey) {
        int slash = storedKey.indexOf('/');
        return slash > 0 ? Optional.of(storedKey.substring(0, slash)) : Optional.empty();
    }

    @Override
    public boolean migratesOnRead(String key) {
        return true;
    }

    @Override
    public boolean legacyInDefaultScope() {
        return true;
    }
}
