package io.floci.oci.config;

import io.floci.core.config.CoreStorageConfig;
import io.floci.core.config.CoreTlsConfig;
import io.quarkus.test.junit.QuarkusTest;
import io.smallrye.config.WithDefault;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Guards against the sibling-repo failure mode where {@code @WithDefault} annotations and
 * {@code application.yml} silently disagree, so code readers and the running emulator see
 * different defaults. The yml is the effective source of truth; the annotations must match it.
 */
@QuarkusTest
class ApplicationDefaultsTest {

    @Inject
    EmulatorConfig config;

    @Test
    void effectiveDefaultsMatchAnnotationDefaults() throws Exception {
        assertEquals(annotationDefault(EmulatorConfig.class, "port"), String.valueOf(config.port()));
        assertEquals(annotationDefault(EmulatorConfig.class, "defaultRegion"), config.defaultRegion());
        assertEquals(annotationDefault(EmulatorConfig.class, "defaultRealm"), config.defaultRealm());
        assertEquals(annotationDefault(EmulatorConfig.class, "defaultNamespace"), "floci-local");
        assertEquals(annotationDefault(CoreStorageConfig.class, "mode"),
                config.storage().mode());
        assertEquals(annotationDefault(EmulatorConfig.AuthConfig.class, "requireSignature"),
                String.valueOf(config.auth().requireSignature()));
        assertEquals(annotationDefault(EmulatorConfig.AuthConfig.class, "signatureVerification"),
                config.auth().signatureVerification().name().toLowerCase(Locale.ROOT).replace('_', '-'));
        assertEquals(annotationDefault(CoreTlsConfig.class, "enabled"),
                String.valueOf(config.tls().enabled()));
        assertEquals(annotationDefault(EmulatorConfig.ServicesConfig.OkeServiceConfig.class, "kubeconfigAuth"),
                config.services().oke().kubeconfigAuth());
        assertEquals(annotationDefault(EmulatorConfig.ServicesConfig.OkeServiceConfig.class, "readyTimeoutSeconds"),
                String.valueOf(config.services().oke().readyTimeoutSeconds()));
        assertEquals(annotationDefault(EmulatorConfig.ServicesConfig.PsqlServiceConfig.class, "image"),
                config.services().psql().image());
        assertEquals(annotationDefault(EmulatorConfig.ServicesConfig.PsqlServiceConfig.class, "basePort"),
                String.valueOf(config.services().psql().basePort()));
        assertEquals(annotationDefault(EmulatorConfig.ServicesConfig.PsqlServiceConfig.class, "readyTimeoutSeconds"),
                String.valueOf(config.services().psql().readyTimeoutSeconds()));
        assertEquals(annotationDefault(EmulatorConfig.ServicesConfig.StreamingServiceConfig.class, "kafkaImage"),
                config.services().streaming().kafkaImage());
        assertEquals(annotationDefault(EmulatorConfig.ServicesConfig.StreamingServiceConfig.class, "kafkaBasePort"),
                String.valueOf(config.services().streaming().kafkaBasePort()));
        assertEquals(annotationDefault(EmulatorConfig.ServicesConfig.StreamingServiceConfig.class, "kafkaMaxPort"),
                String.valueOf(config.services().streaming().kafkaMaxPort()));
        assertEquals(annotationDefault(EmulatorConfig.ServicesConfig.StreamingServiceConfig.class,
                "readyTimeoutSeconds"), String.valueOf(config.services().streaming().readyTimeoutSeconds()));
        assertEquals(annotationDefault(EmulatorConfig.ServicesConfig.FunctionsServiceConfig.class, "serverImage"),
                config.services().functions().serverImage());
        assertEquals(annotationDefault(EmulatorConfig.ServicesConfig.DatabaseServiceConfig.class, "image"),
                config.services().database().image());
        assertEquals(annotationDefault(EmulatorConfig.ServicesConfig.DatabaseServiceConfig.class, "basePort"),
                String.valueOf(config.services().database().basePort()));
        assertEquals(annotationDefault(EmulatorConfig.ServicesConfig.DatabaseServiceConfig.class, "maxPort"),
                String.valueOf(config.services().database().maxPort()));
        assertEquals(annotationDefault(EmulatorConfig.ServicesConfig.DatabaseServiceConfig.class,
                "readyTimeoutSeconds"), String.valueOf(config.services().database().readyTimeoutSeconds()));
        assertEquals(annotationDefault(EmulatorConfig.DockerConfig.class, "endpointMode"),
                config.docker().endpointMode().name().toLowerCase(Locale.ROOT));
        assertEquals(annotationDefault(EmulatorConfig.DockerConfig.class, "imagePullTimeoutSeconds"),
                String.valueOf(config.docker().imagePullTimeoutSeconds()));
    }

    @Test
    void pilotServicesAreEnabledByDefault() {
        assertTrue(config.services().identity().enabled());
        assertTrue(config.services().objectstorage().enabled());
    }

    @Test
    void signatureIsNotRequiredByDefault() {
        assertFalse(config.auth().requireSignature());
    }

    @Test
    void signaturesAreNotVerifiedByDefault() {
        assertEquals(EmulatorConfig.SignatureVerificationMode.OFF, config.auth().signatureVerification());
        assertTrue(config.auth().trustedPublicKeys().isEmpty());
    }

    private static String annotationDefault(Class<?> iface, String method) throws Exception {
        Method m = iface.getDeclaredMethod(method);
        WithDefault annotation = m.getAnnotation(WithDefault.class);
        return annotation.value();
    }
}
