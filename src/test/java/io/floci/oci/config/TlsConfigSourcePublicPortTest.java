package io.floci.oci.config;

import io.smallrye.config.WithDefault;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class TlsConfigSourcePublicPortTest {

    private static final String PORT_PROPERTY = "floci-oci.port";

    private String callerPort;

    @BeforeEach
    void clearCallerPort() {
        callerPort = System.getProperty(PORT_PROPERTY);
        System.clearProperty(PORT_PROPERTY);
    }

    @AfterEach
    void restoreCallerPort() {
        if (callerPort == null) {
            System.clearProperty(PORT_PROPERTY);
        } else {
            System.setProperty(PORT_PROPERTY, callerPort);
        }
    }

    @Test
    void anUnconfiguredPortIsFlociOcisDefault() {
        assumeTrue(System.getenv("FLOCI_OCI_PORT") == null, "FLOCI_OCI_PORT is set in this environment");

        assertEquals("4599", TlsConfigSource.publicPort());
    }

    @Test
    void aConfiguredPortWins() {
        System.setProperty(PORT_PROPERTY, "4600");

        assertEquals("4600", TlsConfigSource.publicPort());
    }

    @Test
    void theFallbackMatchesTheConfigMappingDefault() throws NoSuchMethodException {
        String mappingDefault = EmulatorConfig.class.getMethod("port").getAnnotation(WithDefault.class).value();

        assertEquals(mappingDefault, TlsConfigSource.DEFAULT_PORT);
    }
}
