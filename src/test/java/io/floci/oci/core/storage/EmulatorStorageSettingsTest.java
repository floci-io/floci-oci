package io.floci.oci.core.storage;

import io.floci.core.config.CoreStorageConfig;
import io.floci.core.storage.StorageFactory;
import io.floci.core.storage.WalDialect;
import io.floci.oci.config.EmulatorConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class EmulatorStorageSettingsTest {

    private static final TypeReference<Map<String, String>> STRINGS = new TypeReference<>() {};

    @TempDir
    Path tempDir;

    private EmulatorConfig config;

    @BeforeEach
    void setUp() {
        config = mock(EmulatorConfig.class);
        EmulatorConfig.StorageConfig storage = mock(EmulatorConfig.StorageConfig.class);
        CoreStorageConfig.Wal wal = mock(CoreStorageConfig.Wal.class);
        EmulatorConfig.ServiceStorageConfig queue = mock(EmulatorConfig.ServiceStorageConfig.class);
        when(config.storage()).thenReturn(storage);
        when(storage.persistentPath()).thenReturn(tempDir.toString());
        when(storage.mode()).thenReturn("memory");
        when(storage.wal()).thenReturn(wal);
        when(wal.compactionIntervalMs()).thenReturn(30_000L);
        when(queue.mode()).thenReturn(Optional.of("persistent"));
        when(queue.flushInterval()).thenReturn(Duration.ofMillis(1_000));
        when(storage.services()).thenReturn(Map.of("queue", queue));
    }

    @Test
    void readsFlociOciStorageConfig() {
        EmulatorStorageSettings settings = new EmulatorStorageSettings(config);

        assertEquals(tempDir.toString(), settings.persistentPath());
        assertEquals("memory", settings.mode());
        assertEquals(Optional.of("persistent"), settings.serviceMode("queue"));
        assertEquals(Optional.empty(), settings.serviceMode("objectstorage"));
        assertEquals(Optional.of(Duration.ofMillis(1_000)), settings.serviceFlushInterval("queue"));
        assertEquals(Optional.empty(), settings.serviceFlushInterval("objectstorage"));
        assertEquals(30_000L, settings.walCompactionIntervalMs());
        assertEquals(WalDialect.PUT_DELETE, settings.walDialect());
        assertEquals("floci-oci", settings.configPrefix());
    }

    @Test
    void aSecondFactoryOnTheSameDataDirectoryFailsFast() {
        StorageFactory first = new StorageFactory(new EmulatorStorageSettings(config));
        try {
            first.create("queue", "queue-queues.json", STRINGS);
            assertTrue(Files.exists(tempDir.resolve(".floci-oci.lock")));

            StorageFactory second = new StorageFactory(new EmulatorStorageSettings(config));
            assertThrows(IllegalStateException.class, () -> second.create("queue", "queue-other.json", STRINGS));
        } finally {
            first.shutdownAll();
        }
    }
}
