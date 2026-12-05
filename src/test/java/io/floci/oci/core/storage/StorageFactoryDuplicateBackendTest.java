package io.floci.oci.core.storage;

import io.floci.core.storage.PersistentStorage;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageFactory;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.core.type.TypeReference;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Reproduces issue #1921: two components request the same storage file, the factory hands out
 * two independent backends, and on graceful shutdown the stale duplicate flushes last and
 * clobbers the persisted state written by the active instance.
 */
@QuarkusTest
@TestProfile(StorageFactoryDuplicateBackendTest.PersistentProfile.class)
class StorageFactoryDuplicateBackendTest {

    private static final String STORAGE_PATH = "/tmp/floci-dedupe-backend-test";
    private static final String FILE_NAME = "identity-users.json";

    @Inject
    StorageFactory storageFactory;

    @BeforeEach
    void reset() throws IOException {
        // StorageFactory is an application-scoped singleton, so a backend for this file may already
        // exist and hold in-memory state from app startup. Clear all backends (wipes memory + disk),
        // then remove the file so both create() calls below start from an empty store.
        storageFactory.clearAll();
        Files.deleteIfExists(Path.of(STORAGE_PATH, FILE_NAME));
    }

    @Test
    void duplicateBackendsForSameFileDoNotClobberOnFlush() {
        TypeReference<Map<String, String>> typeRef = new TypeReference<>() {};

        // Active component (e.g. IdentityService) opens the tables file.
        StorageBackend<String, String> active = storageFactory.createGlobal("identity", FILE_NAME, typeRef);
        // A second component (e.g. a second component) opens the same file later.
        storageFactory.createGlobal("identity", FILE_NAME, typeRef);

        // Active component writes tables; persistent mode write-throughs to disk.
        for (int i = 0; i < 60; i++) {
            active.put("table-" + i, "definition-" + i);
        }

        // Graceful shutdown flushes every registered backend. The stale duplicate must not
        // overwrite the active instance's data.
        storageFactory.flushAll();

        // Read the persisted file back with an independent reader.
        PersistentStorage<String, String> reader =
                new PersistentStorage<>(Path.of(STORAGE_PATH, FILE_NAME), typeRef);
        reader.load();

        assertEquals(60, reader.keys().size(),
                "persisted table definitions should survive flushAll despite the duplicate backend");
    }

    public static final class PersistentProfile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of(
                    "floci-oci.storage.mode", "memory",
                    "floci-oci.storage.services.identity.mode", "persistent",
                    "floci-oci.storage.persistent-path", STORAGE_PATH
            );
        }
    }
}
