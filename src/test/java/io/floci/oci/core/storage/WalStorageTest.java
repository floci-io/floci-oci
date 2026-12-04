package io.floci.oci.core.storage;

import io.floci.oci.core.common.JacksonConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class WalStorageTest {

    @TempDir
    Path tempDir;

    private WalStorage<String, String> storage;

    @BeforeEach
    void setUp() {
        Path snapshotPath = tempDir.resolve("snapshot.json");
        Path walPath = tempDir.resolve("data.wal");
        storage = new WalStorage<>(snapshotPath, walPath, new TypeReference<>() {}, 60000);
        storage.load();
    }

    @AfterEach
    void tearDown() {
        storage.shutdown();
    }

    @Test
    void putAndGet() {
        storage.put("key1", "value1");
        assertEquals("value1", storage.get("key1").orElseThrow());
    }

    @Test
    void getReturnsEmptyForMissingKey() {
        assertTrue(storage.get("nonexistent").isEmpty());
    }

    @Test
    void deleteRemovesEntry() {
        storage.put("key1", "value1");
        storage.delete("key1");
        assertTrue(storage.get("key1").isEmpty());
    }

    @Test
    void scanWithPredicate() {
        storage.put("a.1", "v1");
        storage.put("a.2", "v2");
        storage.put("b.1", "v3");

        List<String> results = storage.scan(key -> key.startsWith("a."));
        assertEquals(2, results.size());
    }

    @Test
    void scanReturnsMutableList() {
        storage.put("a", "1");
        storage.put("b", "2");
        List<String> result = storage.scan(key -> true);
        assertDoesNotThrow(() -> result.sort(String::compareTo));
        assertDoesNotThrow(() -> result.add("3"));
    }

    @Test
    void clearRemovesAllEntries() {
        storage.put("key1", "value1");
        storage.put("key2", "value2");
        storage.clear();
        assertTrue(storage.get("key1").isEmpty());
        assertTrue(storage.get("key2").isEmpty());
    }

    @Test
    void flushAndLoadRestoresData() {
        Path snapshotPath = tempDir.resolve("persist-snapshot.json");
        Path walPath = tempDir.resolve("persist-data.wal");

        var store1 = new WalStorage<>(snapshotPath, walPath,
                new TypeReference<Map<String, String>>() {}, 60000);
        store1.load();
        store1.put("key1", "value1");
        store1.put("key2", "value2");
        store1.flush();
        store1.shutdown();

        var store2 = new WalStorage<>(snapshotPath, walPath,
                new TypeReference<Map<String, String>>() {}, 60000);
        store2.load();
        assertEquals("value1", store2.get("key1").orElseThrow());
        assertEquals("value2", store2.get("key2").orElseThrow());
        store2.shutdown();
    }

    @Test
    void walReplayRestoresUncompactedWrites() {
        Path snapshotPath = tempDir.resolve("replay-snapshot.json");
        Path walPath = tempDir.resolve("replay-data.wal");

        var store1 = new WalStorage<>(snapshotPath, walPath,
                new TypeReference<Map<String, String>>() {}, 600000);
        store1.load();
        store1.put("key1", "value1");
        store1.put("key2", "value2");
        store1.delete("key1");

        // Load a second instance from the same WAL (before compaction)
        var store2 = new WalStorage<>(snapshotPath, walPath,
                new TypeReference<Map<String, String>>() {}, 600000);
        store2.load();
        assertTrue(store2.get("key1").isEmpty());
        assertEquals("value2", store2.get("key2").orElseThrow());

        store1.shutdown();
        store2.shutdown();
    }

    @Test
    void walWritesBinaryFormat() throws IOException {
        Path walPath = tempDir.resolve("binary-check.wal");
        Path snapshotPath = tempDir.resolve("binary-check-snapshot.json");

        WalStorage<String, String> store = new WalStorage<>(snapshotPath, walPath,
                new TypeReference<Map<String, String>>() {}, 600000);
        store.load();
        store.put("k", "v");
        store.delete("d");

        // Read raw binary WAL and verify structure (CBOR-encoded payloads)
        ObjectMapper cborMapper = JacksonConfig.cborMapperBuilder().build();
        try (DataInputStream in = new DataInputStream(Files.newInputStream(walPath))) {
            // First entry: PUT
            assertEquals(WalStorage.OP_PUT, in.readByte());
            int keyLen = in.readInt();
            assertTrue(keyLen > 0);
            byte[] keyBytes = in.readNBytes(keyLen);
            // CBOR short string "k" starts with 0x61 (major type 3, length 1)
            assertEquals((byte) 0x61, keyBytes[0], "CBOR string type byte expected");
            assertEquals("k", cborMapper.readValue(keyBytes, String.class));
            int valueLen = in.readInt();
            assertTrue(valueLen > 0);
            byte[] valueBytes = in.readNBytes(valueLen);
            assertEquals((byte) 0x61, valueBytes[0], "CBOR string type byte expected");
            assertEquals("v", cborMapper.readValue(valueBytes, String.class));

            // Second entry: DELETE
            assertEquals(WalStorage.OP_DELETE, in.readByte());
            int delKeyLen = in.readInt();
            byte[] delKeyBytes = in.readNBytes(delKeyLen);
            assertEquals((byte) 0x61, delKeyBytes[0], "CBOR string type byte expected");
            assertEquals("d", cborMapper.readValue(delKeyBytes, String.class));

            // No more data
            assertEquals(0, in.available());
        }

        store.shutdown();
    }

    /**
     * Pins the records {@code apply} writes: one PUT or DELETE record per entry, deletes first, each the
     * same bytes that {@code put} and {@code delete} write, and no batch record.
     */
    @Test
    void applyWritesOnePutOrDeleteRecordPerEntryDeletesFirst() throws IOException {
        Path batchWal = tempDir.resolve("batch.wal");
        WalStorage<String, String> batched = new WalStorage<>(tempDir.resolve("batch-snapshot.json"), batchWal,
                new TypeReference<Map<String, String>>() {}, 600000);
        Path singleWal = tempDir.resolve("single.wal");
        WalStorage<String, String> single = new WalStorage<>(tempDir.resolve("single-snapshot.json"), singleWal,
                new TypeReference<Map<String, String>>() {}, 600000);
        try {
            batched.load();
            single.load();
            Map<String, String> puts = new LinkedHashMap<>();
            puts.put("k", "v");
            puts.put("a", "b");
            batched.apply(StorageBatch.of(puts, List.of("d", "c")));
            single.delete("d");
            single.delete("c");
            single.put("k", "v");
            single.put("a", "b");

            byte[] written = Files.readAllBytes(batchWal);
            assertArrayEquals(Files.readAllBytes(singleWal), written);
            // DELETE: [0x02] [len 2] [CBOR key]; PUT: [0x01] [len 2] [CBOR key] [len 2] [CBOR value]
            assertEquals("02000000026164" + "02000000026163"
                    + "0100000002616b000000026176" + "01000000026161000000026162",
                    HexFormat.of().formatHex(written));
        } finally {
            batched.shutdown();
            single.shutdown();
        }
    }

    @Test
    void applyReplaysAfterReload() {
        Path snapshotPath = tempDir.resolve("apply-replay-snapshot.json");
        Path walPath = tempDir.resolve("apply-replay.wal");
        WalStorage<String, String> store1 = new WalStorage<>(snapshotPath, walPath,
                new TypeReference<Map<String, String>>() {}, 600000);
        store1.load();
        store1.put("old", "x");
        store1.apply(StorageBatch.of(Map.of("new", "y", "old", "z"), List.of("old", "gone")));

        WalStorage<String, String> store2 = new WalStorage<>(snapshotPath, walPath,
                new TypeReference<Map<String, String>>() {}, 600000);
        store2.load();
        assertEquals("z", store2.get("old").orElseThrow());
        assertEquals("y", store2.get("new").orElseThrow());
        store1.shutdown();
        store2.shutdown();
    }

    @Test
    void truncatedWalEntryIsSkippedGracefully() throws IOException {
        Path walPath = tempDir.resolve("truncated.wal");
        Path snapshotPath = tempDir.resolve("truncated-snapshot.json");

        var store1 = new WalStorage<>(snapshotPath, walPath,
                new TypeReference<Map<String, String>>() {}, 600000);
        store1.load();
        store1.put("good", "data");
        store1.put("another", "entry");

        // Truncate the WAL file mid-entry (chop off last few bytes)
        long walSize = Files.size(walPath);
        try (RandomAccessFile raf = new RandomAccessFile(walPath.toFile(), "rw")) {
            raf.setLength(walSize - 3);
        }

        // Load a new instance — should recover the first complete entry
        var store2 = new WalStorage<>(snapshotPath, walPath,
                new TypeReference<Map<String, String>>() {}, 600000);
        store2.load();
        assertEquals("data", store2.get("good").orElseThrow());
        // The truncated second entry may or may not be recovered depending on where truncation hit

        store1.shutdown();
        store2.shutdown();
    }
}
