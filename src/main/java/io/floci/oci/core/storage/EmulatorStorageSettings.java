package io.floci.oci.core.storage;

import io.floci.core.config.ConfigStorageSettings;
import io.floci.core.storage.StorageSettings;
import io.floci.oci.config.EmulatorConfig;

import java.time.Duration;
import java.util.Optional;

/**
 * floci-core's {@link StorageSettings}: core's storage keys, plus floci-oci's per-service overrides
 * ({@code floci-oci.storage.services.<key>.*}).
 */
final class EmulatorStorageSettings extends ConfigStorageSettings {

    private final EmulatorConfig config;

    EmulatorStorageSettings(EmulatorConfig config) {
        super(config);
        this.config = config;
    }

    @Override
    public Optional<String> serviceMode(String service) {
        return serviceStorage(service).flatMap(EmulatorConfig.ServiceStorageConfig::mode);
    }

    @Override
    public Optional<Duration> serviceFlushInterval(String service) {
        return serviceStorage(service).map(EmulatorConfig.ServiceStorageConfig::flushInterval);
    }

    private Optional<EmulatorConfig.ServiceStorageConfig> serviceStorage(String service) {
        return Optional.ofNullable(config.storage().services().get(service));
    }
}
