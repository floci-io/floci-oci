package io.floci.oci.config;

import io.smallrye.config.WithDefault;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class TlsConfigSourcePublicPortTest {

    @AfterEach
    void clearPort() {
        System.clearProperty("floci-oci.port");
    }

    @Test
    void anUnconfiguredPortIsFlociOcisDefault() {
        assumeTrue(System.getenv("FLOCI_OCI_PORT") == null, "FLOCI_OCI_PORT is set in this environment");

        assertEquals("4599", TlsConfigSource.publicPort());
    }

    @Test
    void aConfiguredPortWins() {
        System.setProperty("floci-oci.port", "4600");

        assertEquals("4600", TlsConfigSource.publicPort());
    }

    @Test
    void theFallbackMatchesTheConfigMappingDefault() throws NoSuchMethodException {
        String mappingDefault = EmulatorConfig.class.getMethod("port").getAnnotation(WithDefault.class).value();

        assertEquals(mappingDefault, TlsConfigSource.DEFAULT_PORT);
    }
}
