package io.floci.oci.core.storage;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import tools.jackson.core.type.TypeReference;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The {@link StorageBackend#apply} contract, run against every backend and the tenancy decorator. */
class StorageBackendApplyContractTest {

    private static final TypeReference<Map<String, String>> STRINGS = new TypeReference<>() {};
    private static final long NEVER = 3_600_000;
    private static final String PARTITION = "ocid1.tenancy.oc1..contract:us-ashburn-1";

    enum Kind {
        IN_MEMORY((dir, closers) -> new InMemoryStorage<>()),
        HYBRID((dir, closers) -> hybrid(dir.resolve("hybrid.json"), closers)),
        PERSISTENT((dir, closers) -> new PersistentStorage<>(dir.resolve("persistent.json"), STRINGS)),
        WAL((dir, closers) -> wal(dir, "wal", closers)),
        TENANCY_OVER_IN_MEMORY((dir, closers) -> tenancyAware(new InMemoryStorage<>())),
        TENANCY_OVER_HYBRID((dir, closers) -> tenancyAware(hybrid(dir.resolve("tenancy-hybrid.json"), closers))),
        TENANCY_OVER_PERSISTENT((dir, closers) -> tenancyAware(
                new PersistentStorage<>(dir.resolve("tenancy-persistent.json"), STRINGS))),
        TENANCY_OVER_WAL((dir, closers) -> tenancyAware(wal(dir, "tenancy-wal", closers)));

        final BiFunction<Path, List<Runnable>, StorageBackend<String, String>> factory;

        Kind(BiFunction<Path, List<Runnable>, StorageBackend<String, String>> factory) {
            this.factory = factory;
        }

        private static StorageBackend<String, String> hybrid(Path file, List<Runnable> closers) {
            HybridStorage<String, String> hybrid = new HybridStorage<>(file, STRINGS, NEVER);
            closers.add(hybrid::shutdown);
            return hybrid;
        }

        private static StorageBackend<String, String> wal(Path dir, String name, List<Runnable> closers) {
            WalStorage<String, String> wal = new WalStorage<>(dir.resolve(name + "-snapshot.json"),
                    dir.resolve(name + ".wal"), STRINGS, NEVER);
            closers.add(wal::shutdown);
            return wal;
        }

        private static StorageBackend<String, String> tenancyAware(StorageBackend<String, String> delegate) {
            return new TenancyAwareStorageBackend<>(delegate, () -> PARTITION);
        }
    }

    @TempDir
    Path tempDir;

    private final List<Runnable> closers = new ArrayList<>();

    @AfterEach
    void closeAll() {
        closers.forEach(Runnable::run);
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void putsAndDeletesAreVisibleTogether(Kind kind) {
        StorageBackend<String, String> store = open(kind);
        store.put("old-1", "x");
        store.put("old-2", "x");
        store.put("kept", "k");

        store.apply(StorageBatch.of(Map.of("new-1", "a", "new-2", "b"), List.of("old-1", "old-2", "missing")));

        assertEquals(Set.of("new-1", "new-2", "kept"), store.keys());
        assertEquals("a", store.get("new-1").orElseThrow());
        assertEquals("b", store.get("new-2").orElseThrow());
        assertTrue(store.get("old-1").isEmpty());
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void deletesRunBeforePuts(Kind kind) {
        StorageBackend<String, String> store = open(kind);
        store.put("both", "before");

        store.apply(StorageBatch.of(Map.of("both", "after"), List.of("both")));

        assertEquals("after", store.get("both").orElseThrow());
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void putsOnlyAndDeletesOnly(Kind kind) {
        StorageBackend<String, String> store = open(kind);

        store.apply(StorageBatch.puts(Map.of("a", "1", "b", "2")));
        assertEquals(Set.of("a", "b"), store.keys());

        store.apply(StorageBatch.deletes(List.of("a")));
        assertEquals(Set.of("b"), store.keys());
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void emptyBatchChangesNoEntries(Kind kind) {
        StorageBackend<String, String> store = open(kind);
        store.put("a", "1");

        store.apply(StorageBatch.of(Map.of(), List.of()));

        assertEquals(Set.of("a"), store.keys());
        assertEquals("1", store.get("a").orElseThrow());
        assertTrue(StorageBatch.of(Map.of(), List.of()).isEmpty());
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void legacyPutAllAndDeleteReachesApply(Kind kind) {
        StorageBackend<String, String> store = open(kind);
        store.put("old", "x");
        store.put("both", "before");

        store.putAllAndDelete(Map.of("new", "y", "both", "after"), List.of("old", "both"));

        assertEquals(Set.of("new", "both"), store.keys());
        assertEquals("after", store.get("both").orElseThrow());
    }

    @ParameterizedTest
    @EnumSource(value = Kind.class, mode = EnumSource.Mode.EXCLUDE,
            names = {"IN_MEMORY", "TENANCY_OVER_IN_MEMORY"})
    void reloadSeesTheBatch(Kind kind) {
        StorageBackend<String, String> store = open(kind);
        store.put("old", "x");
        store.put("kept", "k");
        store.apply(StorageBatch.of(Map.of("new-1", "a", "new-2", "b"), List.of("old")));
        store.checkpoint();

        StorageBackend<String, String> reloaded = open(kind);

        assertEquals(Set.of("new-1", "new-2", "kept"), reloaded.keys());
        assertEquals("a", reloaded.get("new-1").orElseThrow());
    }

    /** A reader never sees half a batch: exactly one of the two keys is there at any moment. */
    @ParameterizedTest
    @EnumSource(Kind.class)
    void readersSeeAllOrNothingOfABatch(Kind kind) throws InterruptedException {
        StorageBackend<String, String> store = open(kind);
        store.put("left", "on");
        AtomicBoolean done = new AtomicBoolean(false);
        AtomicReference<String> torn = new AtomicReference<>();
        Thread reader = new Thread(() -> {
            while (!done.get() && torn.get() == null) {
                Set<String> keys = Set.copyOf(store.keys());
                if (!keys.equals(Set.of("left")) && !keys.equals(Set.of("right"))) {
                    torn.set(keys.toString());
                }
            }
        });
        reader.start();
        try {
            for (int i = 0; i < 200; i++) {
                boolean toRight = i % 2 == 0;
                store.apply(StorageBatch.of(Map.of(toRight ? "right" : "left", "on"),
                        List.of(toRight ? "left" : "right")));
            }
        } finally {
            done.set(true);
            reader.join();
        }
        assertNull(torn.get(), "a reader saw part of a batch");
    }

    @Test
    void batchKeepsTheCallersOrderAndRejectsNulls() {
        Map<String, String> puts = new LinkedHashMap<>();
        for (int i = 20; i > 0; i--) {
            puts.put("p" + i, "v" + i);
        }
        List<String> deletes = List.of("d9", "d3", "d7", "d1", "d5");

        StorageBatch<String, String> batch = StorageBatch.of(puts, deletes);

        assertEquals(List.copyOf(puts.keySet()), List.copyOf(batch.puts().keySet()));
        assertEquals(deletes, List.copyOf(batch.deletes()));
        puts.put("late", "x");
        assertFalse(batch.puts().containsKey("late"), "the batch copies its input");
        assertThrows(UnsupportedOperationException.class, () -> batch.puts().put("x", "y"));
        assertThrows(UnsupportedOperationException.class, () -> batch.deletes().add("x"));

        Map<String, String> nullValue = new HashMap<>();
        nullValue.put("k", null);
        Map<String, String> nullKey = new HashMap<>();
        nullKey.put(null, "v");
        List<String> nullDelete = new ArrayList<>();
        nullDelete.add(null);
        assertThrows(NullPointerException.class, () -> StorageBatch.puts(nullValue));
        assertThrows(NullPointerException.class, () -> StorageBatch.puts(nullKey));
        assertThrows(NullPointerException.class, () -> StorageBatch.deletes(nullDelete));
    }

    @Test
    void theInterfaceDefaultRefusesABatch() {
        StorageBackend<String, String> plain = new NoBatchStorage();

        assertThrows(UnsupportedOperationException.class,
                () -> plain.apply(StorageBatch.puts(Map.of("a", "1"))));
        assertThrows(UnsupportedOperationException.class,
                () -> plain.putAllAndDelete(Map.of("a", "1"), List.of()));
    }

    /** A backend that leaves {@link StorageBackend#apply} to the interface default. */
    private static final class NoBatchStorage implements StorageBackend<String, String> {
        private final InMemoryStorage<String, String> store = new InMemoryStorage<>();

        @Override
        public void put(String key, String value) {
            store.put(key, value);
        }

        @Override
        public Optional<String> get(String key) {
            return store.get(key);
        }

        @Override
        public void delete(String key) {
            store.delete(key);
        }

        @Override
        public List<String> scan(Predicate<String> keyFilter) {
            return store.scan(keyFilter);
        }

        @Override
        public Set<String> keys() {
            return store.keys();
        }

        @Override
        public void flush() {
            store.flush();
        }

        @Override
        public void load() {
            store.load();
        }

        @Override
        public void clear() {
            store.clear();
        }
    }

    private StorageBackend<String, String> open(Kind kind) {
        StorageBackend<String, String> store = kind.factory.apply(tempDir, closers);
        store.load();
        return store;
    }
}
