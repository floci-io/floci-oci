package io.floci.oci.core.storage;

import io.floci.oci.core.common.RequestContext;
import jakarta.enterprise.inject.Instance;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Decorator over {@link StorageBackend} that transparently prefixes every storage key
 * with the current tenancy OCID, providing per-tenancy resource isolation.
 *
 * <p>On the synchronous request path the tenancy OCID is read from {@link RequestContext},
 * which is populated by {@code the signature auth filter} before any handler runs.
 * Outside a request (async workers, startup) the {@code defaultTenancyId} is used.
 *
 * <p>Async workers that must access a specific tenancy's data should use the explicit
 * {@code *ForTenancy} overloads, passing the partition the resource lives in: the tenancy OCID
 * for a global store, {@link #regionalPartition} for a regional one.
 *
 * <p>Backward compatibility: on a {@link #get} miss for the prefixed key, the un-prefixed
 * key is tried and the entry is migrated on read. This covers existing persistent/WAL data
 * created before multi-tenancy support was added.
 */
public class TenancyAwareStorageBackend<V> implements StorageBackend<String, V> {

    private final StorageBackend<String, V> delegate;
    private final Supplier<String> partition;

    public TenancyAwareStorageBackend(StorageBackend<String, V> delegate,
                                      Instance<RequestContext> requestContextInstance,
                                      String defaultTenancyId) {
        this(delegate, () -> RequestContext.currentTenancyId(requestContextInstance,
                defaultTenancyId));
    }

    /**
     * @param partition the key prefix for the current call: the tenancy OCID for global
     *                  stores, {@code <tenancy>:<region>} for regional ones
     */
    public TenancyAwareStorageBackend(StorageBackend<String, V> delegate,
                                      Supplier<String> partition) {
        this.delegate = delegate;
        this.partition = partition;
    }

    /** The partition of a regional store: {@code <tenancy>:<region>}. */
    public static String regionalPartition(String tenancyId, String region) {
        return tenancyId + ":" + region;
    }

    /** The tenancy OCID a partition belongs to, for either a global or a regional store. */
    public static String tenancyOf(String partition) {
        int colon = partition.indexOf(':');
        return colon < 0 ? partition : partition.substring(0, colon);
    }

    /** The region of a regional partition; empty for a global store's partition. */
    public static Optional<String> regionOf(String partition) {
        int colon = partition.indexOf(':');
        return colon < 0 ? Optional.empty() : Optional.of(partition.substring(colon + 1));
    }

    /**
     * Moves entries written before region partitioning into {@code <tenancy>:<region>/<key>},
     * so existing persisted data lands in {@code region}: {@code <tenancy>/<key>} keeps its
     * tenancy, and a bare key from before multi-tenancy goes to {@code defaultTenancyId}, rather
     * than to whichever region first reads it. Tenancy OCIDs never contain {@code ':'}, which
     * tells the layouts apart.
     *
     * @return the number of entries moved
     */
    public int migrateToRegion(String defaultTenancyId, String region) {
        Map<String, V> moves = new LinkedHashMap<>();
        List<String> oldKeys = new ArrayList<>();
        for (String rawKey : delegate.keys()) {
            int slash = rawKey.indexOf('/');
            String head = slash < 0 ? rawKey : rawKey.substring(0, slash);
            String target;
            if (!head.startsWith("ocid1.tenancy.")) {
                target = regionalPartition(defaultTenancyId, region) + "/" + rawKey;
            } else if (slash > 0 && !head.contains(":")) {
                target = regionalPartition(head, region) + rawKey.substring(slash);
            } else {
                continue;
            }
            Optional<V> value = delegate.get(rawKey);
            if (value.isPresent()) {
                moves.put(target, value.get());
                oldKeys.add(rawKey);
            }
        }
        if (!moves.isEmpty()) {
            delegate.putAllAndDelete(moves, oldKeys);
        }
        return moves.size();
    }

    /** Puts {@code entries} into one partition as a single change. */
    public void putAllForTenancy(String partition, Map<String, V> entries) {
        Map<String, V> prefixedEntries = new LinkedHashMap<>();
        entries.forEach((key, value) -> prefixedEntries.put(partition + "/" + key, value));
        delegate.putAllAndDelete(prefixedEntries, List.of());
    }

    /** Deletes {@code keys} from one partition as a single change. */
    public void deleteAllForTenancy(String partition, Collection<String> keys) {
        delegate.putAllAndDelete(Map.of(), keys.stream().map(key -> partition + "/" + key).toList());
    }

    @Override
    public void put(String key, V value) {
        delegate.put(prefixed(key), value);
    }

    @Override
    public Optional<V> get(String key) {
        String prefixedKey = prefixed(key);
        Optional<V> result = delegate.get(prefixedKey);
        if (result.isPresent()) {
            return result;
        }
        // Backward-compat: try un-prefixed key (pre-multi-tenancy data) and migrate on read.
        result = delegate.get(key);
        if (result.isPresent()) {
            delegate.put(prefixedKey, result.get());
            delegate.delete(key);
        }
        return result;
    }

    @Override
    public void delete(String key) {
        delegate.delete(prefixed(key));
    }

    /** Prefixes both halves with the current partition and applies them as one batch of the delegate. */
    @Override
    public void apply(StorageBatch<String, V> batch) {
        if (batch.isEmpty()) {
            return;
        }
        String prefix = prefix() + "/";
        Map<String, V> puts = new LinkedHashMap<>();
        batch.puts().forEach((key, value) -> puts.put(prefix + key, value));
        List<String> deletes = batch.deletes().stream().map(key -> prefix + key).toList();
        delegate.apply(StorageBatch.of(puts, deletes));
    }

    @Override
    public List<V> scan(Predicate<String> keyFilter) {
        String prefix = prefix() + "/";
        return delegate.scan(k -> k.startsWith(prefix) && keyFilter.test(k.substring(prefix.length())));
    }

    @Override
    public Set<String> keys() {
        String prefix = prefix() + "/";
        return delegate.keys().stream()
                .filter(k -> k.startsWith(prefix))
                .map(k -> k.substring(prefix.length()))
                .collect(Collectors.toUnmodifiableSet());
    }

    @Override
    public void flush() {
        delegate.flush();
    }

    @Override
    public void load() {
        delegate.load();
    }

    @Override
    public void clear() {
        delegate.clear();
    }

    // --- Explicit-tenancy methods for async workers ---

    /** Scans all values across every tenancy, without any tenancy prefix filtering. */
    public List<V> scanAllTenancies() {
        return delegate.scan(k -> true);
    }

    /**
     * Returns all entries across every tenancy as a map of logical-key (tenancy prefix stripped)
     * to value. Entries without a slash-prefixed tenancy segment are skipped.
     */
    public Map<String, V> scanAllTenanciesAsMap() {
        Map<String, V> result = new LinkedHashMap<>();
        for (String rawKey : delegate.keys()) {
            int slash = rawKey.indexOf('/');
            if (slash < 0) {
                continue;
            }
            String logicalKey = rawKey.substring(slash + 1);
            delegate.get(rawKey).ifPresent(v -> result.put(logicalKey, v));
        }
        return result;
    }

    /**
     * Reads {@code key} from {@code partition} of {@code store}, whatever partition the current
     * request addresses. A store that is not tenancy-aware (unit tests) has one partition.
     */
    public static <V> Optional<V> getIn(StorageBackend<String, V> store, String partition, String key) {
        if (store instanceof TenancyAwareStorageBackend<V> tenancyAware) {
            return tenancyAware.getForTenancy(partition, key);
        }
        return store.get(key);
    }

    /** Writes {@code key} into {@code partition} of {@code store}; see {@link #getIn}. */
    public static <V> void putIn(StorageBackend<String, V> store, String partition, String key, V value) {
        if (store instanceof TenancyAwareStorageBackend<V> tenancyAware) {
            tenancyAware.putForTenancy(partition, key, value);
        } else {
            store.put(key, value);
        }
    }

    /** Puts {@code entries} into {@code partition} of {@code store} as one change; see {@link #getIn}. */
    public static <V> void putAllIn(StorageBackend<String, V> store, String partition, Map<String, V> entries) {
        if (store instanceof TenancyAwareStorageBackend<V> tenancyAware) {
            tenancyAware.putAllForTenancy(partition, entries);
        } else {
            store.putAllAndDelete(entries, List.of());
        }
    }

    /** Deletes {@code keys} from {@code partition} of {@code store} as one change; see {@link #getIn}. */
    public static <V> void deleteAllIn(StorageBackend<String, V> store, String partition, Collection<String> keys) {
        if (store instanceof TenancyAwareStorageBackend<V> tenancyAware) {
            tenancyAware.deleteAllForTenancy(partition, keys);
        } else {
            store.putAllAndDelete(Map.of(), keys);
        }
    }

    /** The entries of {@code partition} of {@code store} whose key passes {@code keyFilter}; see {@link #getIn}. */
    public static <V> List<V> scanIn(StorageBackend<String, V> store, String partition, Predicate<String> keyFilter) {
        if (store instanceof TenancyAwareStorageBackend<V> tenancyAware) {
            return tenancyAware.scanForTenancy(partition, keyFilter);
        }
        return store.scan(keyFilter);
    }

    /** Every entry of every partition of {@code store}; all of it for a store that is not tenancy-aware. */
    public static <V> List<V> scanAll(StorageBackend<String, V> store) {
        if (store instanceof TenancyAwareStorageBackend<V> tenancyAware) {
            return tenancyAware.scanAllTenancies();
        }
        return store.scan(k -> true);
    }

    /**
     * Finds {@code key} in any partition {@code tenancyId} owns (its region partitions in a
     * regional store), for callers outside a request scope. A store that is not tenancy-aware
     * has one partition.
     */
    public static <V> Optional<V> findInTenancy(StorageBackend<String, V> store, String tenancyId, String key) {
        if (!(store instanceof TenancyAwareStorageBackend<V> tenancyAware)) {
            return store.get(key);
        }
        for (String partition : tenancyAware.tenancies()) {
            if (tenancyOf(partition).equals(tenancyId)) {
                Optional<V> found = tenancyAware.getForTenancy(partition, key);
                if (found.isPresent()) {
                    return found;
                }
            }
        }
        return Optional.empty();
    }

    /**
     * Every entry of {@code store}, grouped by partition and keyed by logical key, for startup
     * migrations. A store that is not tenancy-aware (unit tests) has nothing to migrate, so the
     * result is empty.
     */
    public static <V> Map<String, Map<String, V>> entriesByPartition(StorageBackend<String, V> store) {
        if (!(store instanceof TenancyAwareStorageBackend<V> tenancyAware)) {
            return Map.of();
        }
        Map<String, Map<String, V>> result = new LinkedHashMap<>();
        for (String partition : tenancyAware.tenancies()) {
            Map<String, V> entries = new LinkedHashMap<>();
            for (String key : tenancyAware.keysForTenancy(partition)) {
                tenancyAware.getForTenancy(partition, key).ifPresent(value -> entries.put(key, value));
            }
            result.put(partition, entries);
        }
        return result;
    }

    /**
     * Like {@link #entriesByPartition(StorageBackend)}, but a store that is not tenancy-aware
     * is one partition named {@code solePartition} (which may be null when the caller has no
     * tenancy, as in unit tests), for callers that treat it as live data.
     */
    public static <V> Map<String, Map<String, V>> entriesByPartition(StorageBackend<String, V> store,
                                                                     String solePartition) {
        if (store instanceof TenancyAwareStorageBackend<V>) {
            return entriesByPartition(store);
        }
        Map<String, V> entries = new LinkedHashMap<>();
        for (String key : store.keys()) {
            store.get(key).ifPresent(value -> entries.put(key, value));
        }
        Map<String, Map<String, V>> result = new LinkedHashMap<>();
        if (!entries.isEmpty()) {
            result.put(solePartition, entries);
        }
        return result;
    }

    /** An entry of a regional store and the tenancy whose partition holds it. */
    public record Owned<V>(String tenancyId, V value) {
    }

    /**
     * Finds {@code key} in {@code region} without knowing its tenancy, for requests that carry
     * no signature (a pre-authenticated request). A store that is not tenancy-aware (unit tests)
     * has one partition, owned by {@code soleTenancyId}.
     */
    public static <V> Optional<Owned<V>> findInRegion(StorageBackend<String, V> store, String region,
                                                       String key, String soleTenancyId) {
        if (!(store instanceof TenancyAwareStorageBackend<V> tenancyAware)) {
            return store.get(key).map(value -> new Owned<>(soleTenancyId, value));
        }
        for (String partition : tenancyAware.tenancies()) {
            String tenancyId = tenancyOf(partition);
            if (partition.equals(regionalPartition(tenancyId, region))) {
                Optional<V> value = tenancyAware.getForTenancy(partition, key);
                if (value.isPresent()) {
                    return Optional.of(new Owned<>(tenancyId, value.get()));
                }
            }
        }
        return Optional.empty();
    }

    /**
     * Every entry {@code tenancyId} owns, in every region partition of a regional store (or its
     * single partition in a global one). A store that is not tenancy-aware (unit tests) has one
     * partition, so all of it is returned.
     */
    public static <V> List<V> scanTenancy(StorageBackend<String, V> store, String tenancyId) {
        if (!(store instanceof TenancyAwareStorageBackend<V> tenancyAware)) {
            return store.scan(k -> true);
        }
        List<V> result = new ArrayList<>();
        for (String partition : tenancyAware.tenancies()) {
            if (tenancyOf(partition).equals(tenancyId)) {
                result.addAll(tenancyAware.scanForTenancy(partition, k -> true));
            }
        }
        return result;
    }

    public Optional<V> getForTenancy(String tenancyId, String key) {
        return delegate.get(tenancyId + "/" + key);
    }

    public void putForTenancy(String tenancyId, String key, V value) {
        delegate.put(tenancyId + "/" + key, value);
    }

    public void deleteForTenancy(String tenancyId, String key) {
        delegate.delete(tenancyId + "/" + key);
    }

    public List<V> scanForTenancy(String tenancyId, Predicate<String> keyFilter) {
        String prefix = tenancyId + "/";
        return delegate.scan(k -> k.startsWith(prefix) && keyFilter.test(k.substring(prefix.length())));
    }

    /**
     * The partitions that own at least one entry: tenancy OCIDs in a global store,
     * {@code <tenancy>:<region>} in a regional one.
     */
    public Set<String> tenancies() {
        return delegate.keys().stream()
                .filter(k -> k.indexOf('/') > 0)
                .map(k -> k.substring(0, k.indexOf('/')))
                .collect(Collectors.toUnmodifiableSet());
    }

    public Set<String> keysForTenancy(String tenancyId) {
        String prefix = tenancyId + "/";
        return delegate.keys().stream()
                .filter(k -> k.startsWith(prefix))
                .map(k -> k.substring(prefix.length()))
                .collect(Collectors.toUnmodifiableSet());
    }

    // ---

    private String prefix() {
        return partition.get();
    }

    private String prefixed(String key) {
        return prefix() + "/" + key;
    }
}
