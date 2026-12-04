package io.floci.oci.core.storage;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Puts and deletes applied together by {@link StorageBackend#apply}. Deletes run first, so a key in
 * both ends up put. Both halves are copied on construction and keep the caller's iteration order;
 * null keys, values and elements are rejected.
 *
 * @param <K> the key type
 * @param <V> the value type
 */
public record StorageBatch<K, V>(Map<K, V> puts, Set<K> deletes) {

    public StorageBatch {
        Objects.requireNonNull(puts, "puts");
        Objects.requireNonNull(deletes, "deletes");
        Map<K, V> putsCopy = new LinkedHashMap<>();
        puts.forEach((key, value) -> putsCopy.put(Objects.requireNonNull(key, "put key"),
                Objects.requireNonNull(value, "put value")));
        Set<K> deletesCopy = new LinkedHashSet<>();
        deletes.forEach(key -> deletesCopy.add(Objects.requireNonNull(key, "delete key")));
        puts = Collections.unmodifiableMap(putsCopy);
        deletes = Collections.unmodifiableSet(deletesCopy);
    }

    public static <K, V> StorageBatch<K, V> of(Map<K, V> puts, Collection<K> deletes) {
        Objects.requireNonNull(deletes, "deletes");
        return new StorageBatch<>(puts, new LinkedHashSet<>(deletes));
    }

    public static <K, V> StorageBatch<K, V> puts(Map<K, V> puts) {
        return new StorageBatch<>(puts, Set.of());
    }

    public static <K, V> StorageBatch<K, V> deletes(Collection<K> deletes) {
        return of(Map.of(), deletes);
    }

    public boolean isEmpty() {
        return puts.isEmpty() && deletes.isEmpty();
    }
}
