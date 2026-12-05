package io.floci.oci.core.storage;

import io.floci.core.storage.StorageSettings;
import io.floci.core.storage.WalDialect;
import io.floci.oci.config.EmulatorConfig;

import java.time.Duration;
import java.util.Optional;

/** floci-core's {@link StorageSettings}, read from floci-oci's {@code floci-oci.storage.*} configuration. */
final class EmulatorStorageSettings implements StorageSettings {

    static final String CONFIG_PREFIX = "floci-oci";

    private final EmulatorConfig config;

    EmulatorStorageSettings(EmulatorConfig config) {
        this.config = config;
    }

    @Override
    public String persistentPath() {
        return config.storage().persistentPath();
    }

    @Override
    public String mode() {
        return config.storage().mode();
    }

    @Override
    public Optional<String> serviceMode(String service) {
        return serviceStorage(service).flatMap(EmulatorConfig.ServiceStorageConfig::mode);
    }

    @Override
    public Optional<Duration> serviceFlushInterval(String service) {
        return serviceStorage(service).map(storage -> Duration.ofMillis(storage.flushIntervalMs()));
    }

    @Override
    public long walCompactionIntervalMs() {
        return config.storage().wal().compactionIntervalMs();
    }

    @Override
    public WalDialect walDialect() {
        return WalDialect.PUT_DELETE;
    }

    @Override
    public String configPrefix() {
        return CONFIG_PREFIX;
    }

    private Optional<EmulatorConfig.ServiceStorageConfig> serviceStorage(String service) {
        return Optional.ofNullable(config.storage().services().get(service));
    }
}
