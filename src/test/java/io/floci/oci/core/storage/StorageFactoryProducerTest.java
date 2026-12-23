package io.floci.oci.core.storage;

import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageFactory;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.OciContext;
import io.floci.oci.core.tenancy.TenancyRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class StorageFactoryProducerTest {

    private static final TypeReference<Map<String, String>> STRINGS = new TypeReference<>() {
    };

    @TempDir
    Path data;

    private final StorageFactoryProducer producer = new StorageFactoryProducer();

    /** The emulator's storage as a start with {@code defaultRegion} opens it, for requests of my-tenancy. */
    private StorageFactory start(String defaultRegion, String requestRegion) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.defaultTenancyId()).thenReturn("ocid1.tenancy.oc1..default");
        when(config.defaultRegion()).thenReturn(defaultRegion);
        when(config.storage().mode()).thenReturn("persistent");
        when(config.storage().persistentPath()).thenReturn(data.toString());
        when(config.storage().services()).thenReturn(Map.of());
        when(config.storage().hybrid().flushInterval()).thenReturn(Duration.ofSeconds(5));
        OciContext context = mock(OciContext.class);
        when(context.tenancyId()).thenReturn("my-tenancy");
        when(context.region()).thenReturn(requestRegion);
        StorageFactory factory = producer.storageFactory(config, context);
        new TenancyRegistry(factory, config, context).get("my-tenancy");
        return factory;
    }

    @Test
    void entriesInAnEarlierDefaultRegion_stayWhenTheDefaultChanges() {
        StorageFactory first = start("local-region-1", "local-region-1");
        first.create("queue", "queues.json", STRINGS).put("q1", "saved");
        first.shutdownAll();
        producer.releaseDataDirectory(first);

        StorageFactory second = start("us-ashburn-1", "local-region-1");
        StorageBackend<String, String> queues = second.create("queue", "queues.json", STRINGS);
        second.loadAll();

        assertEquals("saved", queues.get("q1").orElseThrow());
        second.shutdownAll();
        producer.releaseDataDirectory(second);
    }
}
