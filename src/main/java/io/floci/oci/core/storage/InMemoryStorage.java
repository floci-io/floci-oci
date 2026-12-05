package io.floci.oci.core.storage;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Predicate;

/**
 * Thread-safe in-memory storage backed by ConcurrentHashMap.
 * No persistence — data is lost on shutdown unless explicitly flushed.
 */
public class InMemoryStorage<K, V> implements StorageBackend<K, V> {

    /** Single writes share it; {@link #apply} takes it exclusively to swap in the whole batch. */
    private final ReentrantReadWriteLock batchLock = new ReentrantReadWriteLock();
    private volatile ConcurrentHashMap<K, V> store = new ConcurrentHashMap<>();

    @Override
    public void put(K key, V value) {
        batchLock.readLock().lock();
        try {
            store.put(key, value);
        } finally {
            batchLock.readLock().unlock();
        }
    }

    @Override
    public Optional<V> get(K key) {
        return Optional.ofNullable(store.get(key));
    }

    @Override
    public void delete(K key) {
        batchLock.readLock().lock();
        try {
            store.remove(key);
        } finally {
            batchLock.readLock().unlock();
        }
    }

    /** Builds the changed map and swaps it in, so readers see the whole batch or none of it. */
    @Override
    public void apply(StorageBatch<K, V> batch) {
        if (batch.isEmpty()) {
            return;
        }
        batchLock.writeLock().lock();
        try {
            store = StorageBatches.applied(store, batch);
        } finally {
            batchLock.writeLock().unlock();
        }
    }

    @Override
    public List<V> scan(Predicate<K> keyFilter) {
        List<V> result = new ArrayList<>();
        store.forEach((k, v) -> {
            if (keyFilter.test(k)) {
                result.add(v);
            }
        });
        return result;
    }

    @Override
    public Set<K> keys() {
        return Collections.unmodifiableSet(store.keySet());
    }

    @Override
    public void flush() {
        // No-op for in-memory storage
    }

    @Override
    public void load() {
        // No-op for in-memory storage
    }

    @Override
    public void clear() {
        batchLock.readLock().lock();
        try {
            store.clear();
        } finally {
            batchLock.readLock().unlock();
        }
    }
}
