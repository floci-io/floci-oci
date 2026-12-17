package io.floci.oci.config;

import io.floci.core.config.LegacyKey;
import io.floci.core.identity.EmulatorIdentity;
import io.floci.core.storage.WalDialect;

import java.nio.file.Path;
import java.util.List;

/** floci-oci as floci-core sees it. Listed in {@code META-INF/services/io.floci.core.identity.EmulatorIdentity}. */
public final class OciIdentity implements EmulatorIdentity {

    @Override
    public String configPrefix() {
        return "floci-oci";
    }

    @Override
    public Path defaultInitHookRoot() {
        return Path.of("/etc/floci-oci/init");
    }

    @Override
    public WalDialect walDialect() {
        return WalDialect.PUT_DELETE;
    }

    @Override
    public List<LegacyKey> legacyKeys() {
        return List.of(new LegacyKey("storage.services.*.flush-interval-ms", "storage.services.*.flush-interval",
                LegacyKey.Conversion.MILLIS_TO_DURATION));
    }
}
