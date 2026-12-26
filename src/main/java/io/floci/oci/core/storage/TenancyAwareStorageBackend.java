package io.floci.oci.core.storage;

import io.floci.core.storage.ScopeSupplier;
import io.floci.core.storage.ScopedStorageBackend;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageBatch;
import io.floci.oci.core.common.Regions;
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

/**
 * floci-oci's tenancy store: a {@link ScopedStorageBackend} whose scope is a partition, the
 * tenancy OCID for a global store and {@code <tenancy>:<region>} for a regional one, so every
 * storage key is {@code <partition>/<key>} ({@link TenancyKeys}).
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
public class TenancyAwareStorageBackend<V> extends ScopedStorageBackend<V> {

    /** Whether a partition is {@code <tenancy>:<region>} rather than the tenancy alone. */
    private final boolean regional;

    public TenancyAwareStorageBackend(StorageBackend<String, V> delegate,
                                      Instance<RequestContext> requestContextInstance,
                                      String defaultTenancyId) {
        this(delegate, () -> RequestContext.currentTenancyId(requestContextInstance, defaultTenancyId),
                defaultTenancyId, false);
    }

    /**
     * @param partition the key prefix for the current call, {@code <tenancy>:<region>}; one without a
     *                  colon is a tenancy alone
     */
    public TenancyAwareStorageBackend(StorageBackend<String, V> delegate,
                                      Supplier<String> partition) {
        super(delegate, TenancyKeys.INSTANCE, partition::get);
        this.regional = true;
    }

    private TenancyAwareStorageBackend(StorageBackend<String, V> delegate, ScopeSupplier partition,
                                       String defaultPartition, boolean regional) {
        super(delegate, TenancyKeys.INSTANCE, partition, defaultPartition);
        this.regional = regional;
    }

    /** A regional store: {@code partition} gives {@code <tenancy>:<region>}, as {@code defaultPartition} is. */
    static <V> TenancyAwareStorageBackend<V> regional(StorageBackend<String, V> delegate,
                                                      Supplier<String> partition,
                                                      String defaultPartition) {
        return new TenancyAwareStorageBackend<>(delegate, partition::get, defaultPartition, true);
    }

    /** A global store: {@code partition} gives the tenancy alone, as {@code defaultPartition} is. */
    static <V> TenancyAwareStorageBackend<V> global(StorageBackend<String, V> delegate,
                                                    Supplier<String> partition,
                                                    String defaultPartition) {
        return new TenancyAwareStorageBackend<>(delegate, partition::get, defaultPartition, false);
    }

    /** The partition of a regional store: {@code <tenancy>:<region>}. */
    public static String regionalPartition(String tenancyId, String region) {
        return tenancyId + ":" + region;
    }

    /**
     * The tenancy a regional store's partition belongs to. A tenancy that is not an OCID may hold a
     * colon itself, so the region follows the last one. A global store's partition is the tenancy
     * already: do not pass it here.
     */
    public static String tenancyOf(String partition) {
        int colon = partition.lastIndexOf(':');
        return colon < 0 ? partition : partition.substring(0, colon);
    }

    /** The tenancy that owns {@code partition} of this store. */
    private String ownerOf(String partition) {
        return regional ? tenancyOf(partition) : partition;
    }

    /** The region of a regional store's partition; empty when it names none. */
    public static Optional<String> regionOf(String partition) {
        int colon = partition.lastIndexOf(':');
        return colon < 0 ? Optional.empty() : Optional.of(partition.substring(colon + 1));
    }

    /**
     * Moves entries written before region partitioning into {@code <tenancy>:<region>/<key>},
     * so existing persisted data lands in {@code region}: {@code <tenancy>/<key>} keeps its
     * tenancy, and a bare key from before multi-tenancy goes to {@code defaultTenancyId}, rather
     * than to whichever region first reads it. Holds this store's monitor, as every move of an entry does.
     *
     * <p>A key whose partition already ends in a region stays where it is, whatever its tenancy looks
     * like: a request may be signed for a tenancy that is not an OCID, and its entries must survive a
     * restart. {@code <tenancy>/<key>} is recognised for tenancy OCIDs only, because any other head
     * reads the same as a bare key with a slash in it, such as {@code <bucket>/<object>}.
     *
     * @param otherRegions regions besides the public ones and {@code region} that entries may be in, such as
     *                     an earlier default region that is some tenancy's home
     * @return the number of entries moved
     */
    public synchronized int migrateToRegion(String defaultTenancyId, String region, Set<String> otherRegions) {
        Map<String, V> moves = new LinkedHashMap<>();
        List<String> oldKeys = new ArrayList<>();
        for (String rawKey : delegate().keys()) {
            int slash = rawKey.indexOf('/');
            String head = slash < 0 ? rawKey : rawKey.substring(0, slash);
            String target;
            if (slash > 0 && isRegional(head, region, otherRegions)) {
                continue;
            }
            if (!head.startsWith("ocid1.tenancy.")) {
                target = regionalPartition(defaultTenancyId, region) + "/" + rawKey;
            } else if (slash > 0 && !head.contains(":")) {
                target = regionalPartition(head, region) + rawKey.substring(slash);
            } else {
                continue;
            }
            Optional<V> value = delegate().get(rawKey);
            if (value.isPresent()) {
                moves.put(target, value.get());
                oldKeys.add(rawKey);
            }
        }
        if (!moves.isEmpty()) {
            delegate().apply(StorageBatch.of(moves, oldKeys));
        }
        return moves.size();
    }

    /**
     * Whether {@code partition} is {@code <tenancy>:<region>}, for a public region, the configured
     * {@code defaultRegion} or one of {@code otherRegions}. The tenancy may hold a colon itself, so the
     * region follows the last one.
     */
    private static boolean isRegional(String partition, String defaultRegion, Set<String> otherRegions) {
        int colon = partition.lastIndexOf(':');
        if (colon <= 0) {
            return false;
        }
        String region = partition.substring(colon + 1);
        return region.equals(defaultRegion) || otherRegions.contains(region) || Regions.byName(region).isPresent();
    }

    /** Puts {@code entries} into one partition as a single change. */
    public void putAllForTenancy(String partition, Map<String, V> entries) {
        applyIn(partition, StorageBatch.puts(entries));
    }

    /** Deletes {@code keys} from one partition as a single change. */
    public void deleteAllForTenancy(String partition, Collection<String> keys) {
        applyIn(partition, StorageBatch.deletes(keys));
    }

    // --- Explicit-tenancy methods for async workers ---

    /** Scans all values across every tenancy, without any tenancy prefix filtering. */
    public List<V> scanAllTenancies() {
        return scanEveryScope(key -> true);
    }

    /**
     * Returns all entries across every tenancy as a map of logical-key (tenancy prefix stripped)
     * to value. Entries without a slash-prefixed tenancy segment are skipped.
     */
    public Map<String, V> scanAllTenanciesAsMap() {
        Map<String, V> result = new LinkedHashMap<>();
        for (String rawKey : delegate().keys()) {
            int slash = rawKey.indexOf('/');
            if (slash < 0) {
                continue;
            }
            String logicalKey = rawKey.substring(slash + 1);
            delegate().get(rawKey).ifPresent(v -> result.put(logicalKey, v));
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
            store.apply(StorageBatch.puts(entries));
        }
    }

    /** Deletes {@code keys} from {@code partition} of {@code store} as one change; see {@link #getIn}. */
    public static <V> void deleteAllIn(StorageBackend<String, V> store, String partition, Collection<String> keys) {
        if (store instanceof TenancyAwareStorageBackend<V> tenancyAware) {
            tenancyAware.deleteAllForTenancy(partition, keys);
        } else {
            store.apply(StorageBatch.deletes(keys));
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
            if (tenancyAware.ownerOf(partition).equals(tenancyId)) {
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
            if (tenancyAware.ownerOf(partition).equals(tenancyId)) {
                result.addAll(tenancyAware.scanForTenancy(partition, k -> true));
            }
        }
        return result;
    }

    public Optional<V> getForTenancy(String tenancyId, String key) {
        return getIn(tenancyId, key);
    }

    public void putForTenancy(String tenancyId, String key, V value) {
        putIn(tenancyId, key, value);
    }

    public void deleteForTenancy(String tenancyId, String key) {
        deleteIn(tenancyId, key);
    }

    public List<V> scanForTenancy(String tenancyId, Predicate<String> keyFilter) {
        return scanIn(tenancyId, keyFilter);
    }

    /**
     * The partitions that own at least one entry: tenancy OCIDs in a global store,
     * {@code <tenancy>:<region>} in a regional one.
     */
    public Set<String> tenancies() {
        return scopes();
    }

    public Set<String> keysForTenancy(String tenancyId) {
        return keysIn(tenancyId);
    }
}
