package io.floci.oci.core.storage;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Generic storage abstraction for emulator services.
 *
 * @param <K> the key type
 * @param <V> the value type
 */
public interface StorageBackend<K, V> {

    void put(K key, V value);

    Optional<V> get(K key);

    void delete(K key);

    /**
     * Return a new mutable list of values whose keys pass the filter. Callers may sort,
     * filter, or otherwise mutate the returned list without affecting the underlying store.
     */
    List<V> scan(Predicate<K> keyFilter);

    /** Return all keys in this store. */
    Set<K> keys();

    default boolean isEmpty() {
        return keys().isEmpty();
    }

    /**
     * Applies the batch as one change: readers of this backend see all of it or none of it, and where
     * the backend's on-disk format has a batch record, a reload sees all of it or none of it too.
     * Deletes run before puts. An empty batch changes no entries. The default throws
     * {@link UnsupportedOperationException}; every core backend overrides it.
     */
    default void apply(StorageBatch<K, V> batch) {
        throw new UnsupportedOperationException(getClass().getName() + " does not support batches");
    }

    /**
     * A durable boundary: once it returns, the current contents survive a process crash; a failure
     * throws. {@link #flush()} stays best-effort for lifecycle and background use. Default: flush().
     */
    default void checkpoint() {
        flush();
    }

    /** Persist data to disk if applicable. */
    void flush();

    /** Load data from disk on startup. */
    void load();

    /** Clear all data. */
    void clear();

    /**
     * Applies {@code puts} and {@code deletes} as one change: {@link #apply} of
     * {@link StorageBatch#of}. Deletes run first, so a key in both ends up put.
     */
    default void putAllAndDelete(Map<K, V> puts, Collection<K> deletes) {
        apply(StorageBatch.of(puts, deletes));
    }
}
