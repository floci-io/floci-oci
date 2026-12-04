package io.floci.oci.core.storage;

import java.util.concurrent.ConcurrentHashMap;

/** The copy-and-swap step the map-backed storage backends share for {@link StorageBackend#apply}. */
final class StorageBatches {

    private StorageBatches() {
    }

    /**
     * The map with {@code batch} applied, deletes first. A batch of one entry changes {@code current} in
     * place, since one map operation is already all-or-nothing for readers; a larger batch is applied
     * to a copy that the caller swaps in. The caller holds the lock that excludes other writers.
     */
    static <K, V> ConcurrentHashMap<K, V> applied(ConcurrentHashMap<K, V> current, StorageBatch<K, V> batch) {
        boolean single = batch.puts().size() + batch.deletes().size() == 1;
        ConcurrentHashMap<K, V> next = single ? current : new ConcurrentHashMap<>(current);
        batch.deletes().forEach(next::remove);
        next.putAll(batch.puts());
        return next;
    }
}
