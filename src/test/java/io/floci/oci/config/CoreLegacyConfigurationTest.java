package io.floci.oci.config;

import io.floci.core.config.CoreDockerConfig;
import io.floci.core.config.LegacyKeysInterceptor;
import io.smallrye.config.ConfigMapping;
import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfig;
import io.smallrye.config.SmallRyeConfigBuilder;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CoreLegacyConfigurationTest {
    @ConfigMapping(prefix = "floci-oci")
    interface Settings {
        CoreDockerConfig docker();
        EmulatorConfig.StorageConfig storage();
    }

    private SmallRyeConfig config(Map<String, String> values) {
        return new SmallRyeConfigBuilder().addDefaultInterceptors()
                .withInterceptors(new LegacyKeysInterceptor())
                .withDefaultValue("floci-oci.storage.host-persistent-path", "./data")
                .withDefaultValue("floci-oci.docker.network", "bundled-network")
                .withMapping(Settings.class)
                .withSources(new PropertiesConfigSource(values, "test", 250)).build();
    }

    @Test
    void legacyNetworkOverridesBundledDefault() {
        assertEquals("legacy-network", config(Map.of("floci-oci.services.docker-network", "legacy-network"))
                .getConfigMapping(Settings.class).docker().network().orElseThrow());
    }

    @Test
    void canonicalNetworkWins() {
        assertEquals("canonical-network", config(Map.of("floci-oci.services.docker-network", "legacy-network",
                "floci-oci.docker.network", "canonical-network"))
                .getConfigMapping(Settings.class).docker().network().orElseThrow());
    }

    @Test
    void legacyStorageKeysConvertThroughRealMappings() {
        SmallRyeConfig config = config(Map.of(
                "floci-oci.storage.services.objectstorage.flush-interval-ms", "7312"));
        assertEquals(Duration.ofMillis(7312), config.getConfigMapping(Settings.class).storage().services().get("objectstorage").flushInterval());
    }

    @Test
    void canonicalStorageIntervalWins() {
        SmallRyeConfig config = config(Map.of(
                "floci-oci.storage.services.objectstorage.flush-interval-ms", "7312",
                "floci-oci.storage.services.objectstorage.flush-interval", "PT11S"));
        assertEquals(Duration.ofSeconds(11), config.getValue("floci-oci.storage.services.objectstorage.flush-interval", Duration.class));
    }
}
