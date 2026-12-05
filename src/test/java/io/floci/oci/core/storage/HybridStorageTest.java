package io.floci.oci.core.storage;

import io.floci.core.storage.HybridStorage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class HybridStorageTest {

    @TempDir
    Path tempDir;

    private HybridStorage<String, String> storage;

    @BeforeEach
    void setUp() {
        Path filePath = tempDir.resolve("hybrid-test.json");
        storage = new HybridStorage<>(filePath, new TypeReference<>() {
        }, 60000);
    }

    @AfterEach
    void tearDown() {
        storage.shutdown();
    }

    @Test
    void putAndGetFromMemory() {
        storage.put("key1", "value1");
        assertEquals("value1", storage.get("key1").orElseThrow());
    }

    @Test
    void explicitFlushPersistsData() {
        Path filePath = tempDir.resolve("flush-test.json");
        var store1 = new HybridStorage<>(filePath, new TypeReference<Map<String, String>>() {}, 60000);
        store1.put("key1", "value1");
        store1.flush();
        store1.shutdown();

        var store2 = new HybridStorage<>(filePath, new TypeReference<Map<String, String>>() {}, 60000);
        store2.load();
        assertEquals("value1", store2.get("key1").orElseThrow());
        store2.shutdown();
    }

    @Test
    void deleteRemovesFromMemory() {
        storage.put("key1", "value1");
        storage.delete("key1");
        assertTrue(storage.get("key1").isEmpty());
    }

    @Test
    void scanWorks() {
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
    void clearRemovesAll() {
        storage.put("key1", "value1");
        storage.put("key2", "value2");
        storage.clear();
        assertTrue(storage.get("key1").isEmpty());
        assertTrue(storage.get("key2").isEmpty());
    }
}
