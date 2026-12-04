package io.floci.oci.core.storage;

import io.floci.oci.core.common.JacksonConfig;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationFeature;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * JSON file-backed persistent storage.
 * Loads all data into memory on startup for fast reads.
 * Write-through on every put/delete.
 * Uses atomic writes (temp file + rename) for safety.
 */
public class PersistentStorage<K, V> implements StorageBackend<K, V> {

    private static final Logger LOG = Logger.getLogger(PersistentStorage.class);

    /** Single writes share it; {@link #apply} takes it exclusively to swap in the whole batch. */
    private final ReentrantReadWriteLock batchLock = new ReentrantReadWriteLock();
    private volatile ConcurrentHashMap<K, V> store = new ConcurrentHashMap<>();
    private final Path filePath;
    private final ObjectMapper objectMapper;
    private final TypeReference<Map<K, V>> typeReference;

    public PersistentStorage(Path filePath, TypeReference<Map<K, V>> typeReference) {
        this.filePath = filePath;
        this.typeReference = typeReference;
        this.objectMapper = JacksonConfig.isoDateMapperBuilder().enable(SerializationFeature.INDENT_OUTPUT).build();
    }

    @Override
    public void put(K key, V value) {
        batchLock.readLock().lock();
        try {
            store.put(key, value);
        } finally {
            batchLock.readLock().unlock();
        }
        persistToDisk();
    }

    /**
     * Builds the changed map and swaps it in, so readers see the whole batch or none of it, then
     * writes the file once. An empty batch changes no entries but still rewrites the file.
     */
    @Override
    public void apply(StorageBatch<K, V> batch) {
        if (batch.isEmpty()) {
            persistToDisk();
            return;
        }
        batchLock.writeLock().lock();
        try {
            store = StorageBatches.applied(store, batch);
        } finally {
            batchLock.writeLock().unlock();
        }
        persistToDisk();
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
        persistToDisk();
    }

    @Override
    public List<V> scan(Predicate<K> keyFilter) {
        return store.entrySet().stream()
                .filter(e -> keyFilter.test(e.getKey()))
                .map(Map.Entry::getValue)
                .collect(Collectors.toCollection(ArrayList::new));
    }

    @Override
    public Set<K> keys() {
        return Collections.unmodifiableSet(store.keySet());
    }

    @Override
    public void flush() {
        persistToDisk();
    }

    @Override
    public void load() {
        if (!Files.exists(filePath)) {
            LOG.debugv("No persistent file found at {0}, starting with empty store", filePath);
            return;
        }
        try {
            Map<K, V> data = objectMapper.readValue(filePath.toFile(), typeReference);
            store.clear();
            store.putAll(data);
            LOG.infov("Loaded {0} entries from {1}", store.size(), filePath);
        } catch (JacksonException e) {
            // Starting empty here silently drops all persisted state for this store, which can leave
            // other services (e.g. CloudFormation) referencing resources that now appear missing
            // (see issue #1634). Quarantine the unreadable file and log loudly so the data loss is
            // detectable rather than masquerading as an empty store.
            quarantineUnreadableFile(e);
        }
    }

    private void quarantineUnreadableFile(RuntimeException cause) {
        Path quarantine = filePath.resolveSibling(filePath.getFileName() + ".corrupt");
        try {
            Files.move(filePath, quarantine, StandardCopyOption.REPLACE_EXISTING);
            LOG.errorv(cause, "Failed to load persisted data from {0}; moved the unreadable file to "
                    + "{1} and started with an empty store. This store's state was lost.",
                    filePath, quarantine);
        } catch (IOException moveError) {
            LOG.errorv(cause, "Failed to load persisted data from {0}; could not quarantine it ({1}). "
                    + "Starting with an empty store. This store's state was lost.",
                    filePath, moveError.getMessage());
        }
    }

    @Override
    public void clear() {
        batchLock.readLock().lock();
        try {
            store.clear();
        } finally {
            batchLock.readLock().unlock();
        }
        persistToDisk();
    }

    private synchronized void persistToDisk() {
        try {
            Files.createDirectories(filePath.getParent());
            Path tempFile = filePath.resolveSibling(filePath.getFileName() + ".tmp");
            objectMapper.writeValue(tempFile.toFile(), store);
            Files.move(tempFile, filePath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (JacksonException | IOException e) {
            LOG.errorv(e, "Failed to persist data to {0}", filePath);
        }
    }
}
