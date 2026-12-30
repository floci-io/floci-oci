package io.floci.oci.core.storage;

import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageException;
import io.floci.core.storage.StorageFactory;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.OciContext;
import io.floci.oci.core.common.ServiceDescriptor;
import io.floci.oci.core.common.ServiceRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.type.TypeReference;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class StorageResetTest {

    private static final TypeReference<Map<String, String>> STRINGS = new TypeReference<>() {
    };

    @TempDir
    Path data;

    private StorageFactory factory;

    @AfterEach
    void stop() {
        if (factory != null) {
            factory.shutdownAll();
        }
    }

    /** The emulator as it starts on {@code data}, with the MySQL, Queue and (disabled) Vault services. */
    private StorageReset start(String mode, Map<String, String> serviceModes) {
        stop();
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.defaultTenancyId()).thenReturn("ocid1.tenancy.oc1..default");
        when(config.defaultRegion()).thenReturn("us-ashburn-1");
        when(config.storage().mode()).thenReturn(mode);
        when(config.storage().persistentPath()).thenReturn(data.toString());
        when(config.storage().hybrid().flushInterval()).thenReturn(Duration.ofSeconds(5));
        when(config.storage().wal().compactionIntervalMs()).thenReturn(30000L);
        Map<String, EmulatorConfig.ServiceStorageConfig> services = new HashMap<>();
        serviceModes.forEach((service, serviceMode) -> {
            EmulatorConfig.ServiceStorageConfig storage = mock(EmulatorConfig.ServiceStorageConfig.class);
            when(storage.mode()).thenReturn(Optional.of(serviceMode));
            when(storage.flushInterval()).thenReturn(Duration.ofSeconds(5));
            services.put(service, storage);
        });
        when(config.storage().services()).thenReturn(services);
        OciContext context = mock(OciContext.class);
        when(context.tenancyId()).thenReturn("my-tenancy");
        when(context.region()).thenReturn("us-ashburn-1");
        factory = new StorageFactoryProducer().storageFactory(config, context);

        ServiceRegistry registry = new ServiceRegistry();
        registry.register(ServiceDescriptor.builder("mysql").storageKey("mysql").build());
        registry.register(ServiceDescriptor.builder("queue").storageKey("queue").build());
        registry.register(ServiceDescriptor.builder("vault").storageKey("vault").enabled(false).build());
        registry.register(ServiceDescriptor.builder("identity").storageKey("identity").build());
        registry.register(ServiceDescriptor.builder("stateless").build());
        return new StorageReset(factory, registry);
    }

    private StorageBackend<String, String> store(String service, String fileName) {
        return factory.create(service, fileName, STRINGS);
    }

    private void write(String... names) throws IOException {
        for (String name : names) {
            Path file = data.resolve(name);
            Files.createDirectories(file.getParent());
            Files.writeString(file, "{}");
        }
    }

    private Set<String> files() throws IOException {
        try (Stream<Path> files = Files.walk(data)) {
            return files.filter(Files::isRegularFile).map(file -> data.relativize(file).toString())
                    .filter(name -> !name.endsWith(".lock")).collect(Collectors.toSet());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"persistent", "hybrid", "wal"})
    void clear_emptiesOpenStoresAndStoresNotOpenedSinceTheRestart(String mode) {
        start(mode, Map.of());
        store("mysql", "mysql-configurations.json").put("c", "saved");
        store("queue", "queue-queues.json").put("q", "saved");

        StorageReset reset = start(mode, Map.of());
        assertEquals("saved", store("queue", "queue-queues.json").get("q").orElseThrow());
        reset.clear();

        assertTrue(store("queue", "queue-queues.json").get("q").isEmpty());
        assertTrue(store("mysql", "mysql-configurations.json").get("c").isEmpty());
        start(mode, Map.of());
        assertTrue(store("queue", "queue-queues.json").get("q").isEmpty());
        assertTrue(store("mysql", "mysql-configurations.json").get("c").isEmpty());
    }

    @Test
    void clear_deletesOnlyTheFilesOfServicesStoredOnDisk() throws IOException {
        write("mysql-configurations.json", "mysql.json", "vault-secrets.wal", "vault-secrets-snapshot.json",
                "retrytokens-retrytokens.json", "workrequests.json", "identity-workrequests.json",
                "queue-queues.json", "queue-retrytokens.json", "identity-users.json",
                "mine.json", "mysqldump.json", "tls/floci-server.metadata.json", "mysql-data/mysql-options.json");

        start("persistent", Map.of("queue", "memory", "identity", "memory")).clear();

        assertEquals(Set.of("queue-queues.json", "queue-retrytokens.json", "identity-users.json", "mine.json",
                "mysqldump.json", "tls/floci-server.metadata.json", "mysql-data/mysql-options.json"), files());
    }

    @Test
    void clear_deletesTheFilesOfOneServiceStoredOnDisk() throws IOException {
        write("mysql-configurations.json", "queue-queues.json", "identity-workrequests.json");

        start("memory", Map.of("queue", "wal")).clear();

        assertEquals(Set.of("mysql-configurations.json", "identity-workrequests.json"), files());
    }

    @Test
    void memoryModeLeavesTheDataDirectoryAlone() throws IOException {
        write("mysql-configurations.json");
        Files.createFile(data.resolve(".floci-gcp.lock"));
        StorageReset reset = start("memory", Map.of());
        store("queue", "queue-queues.json").put("q", "v");

        assertDoesNotThrow(reset::requireAllowed);
        reset.clear();

        assertTrue(store("queue", "queue-queues.json").get("q").isEmpty());
        assertEquals(Set.of("mysql-configurations.json"), files());
        assertFalse(Files.exists(data.resolve(".floci-oci.lock")));
    }

    @Test
    void requireAllowed_refusesADirectoryAnotherEmulatorUses() throws IOException {
        StorageReset reset = start("persistent", Map.of());
        store("queue", "queue-queues.json").put("q", "v");
        assertTrue(Files.exists(data.resolve(".floci-oci.lock")));
        assertDoesNotThrow(reset::requireAllowed);

        for (String lock : List.of(".floci.lock", ".floci-gcp.lock")) {
            Path other = Files.createFile(data.resolve(lock));
            assertTrue(assertThrows(StorageException.class, reset::requireAllowed).getMessage().contains(lock));
            assertThrows(StorageException.class, reset::clear);
            Files.delete(other);
        }
        assertEquals("v", store("queue", "queue-queues.json").get("q").orElseThrow());
    }

    @Test
    void aMissingDataDirectoryIsNotCreated() throws IOException {
        StorageReset reset = start("persistent", Map.of());
        Files.delete(data);

        assertDoesNotThrow(reset::requireAllowed);
        reset.clear();

        assertFalse(Files.exists(data));
        Files.createDirectory(data);
    }
}
