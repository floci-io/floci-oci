package io.floci.oci.lifecycle;

import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class LegacyPrefixDeprecationFilterTest {

    private final Logger logger = Logger.getLogger(LegacyPrefixDeprecationFilter.class.getName());
    private final List<LogRecord> warnings = new CopyOnWriteArrayList<>();
    private final Handler capture = new Handler() {
        @Override
        public void publish(LogRecord record) {
            if (record.getLevel().intValue() >= Level.WARNING.intValue()) {
                warnings.add(record);
            }
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    };

    @BeforeEach
    void captureWarnings() {
        logger.addHandler(capture);
    }

    @AfterEach
    void releaseWarnings() {
        logger.removeHandler(capture);
    }

    @Test
    void replacementNamesTheSamePathUnderTheSharedPrefix() {
        assertEquals(Optional.of("/_floci/health"), LegacyPrefixDeprecationFilter.replacement("/_floci-oci/health"));
        assertEquals(Optional.of("/_floci/state/reset"), LegacyPrefixDeprecationFilter.replacement("_floci-oci/state/reset"));
        assertEquals(Optional.of("/_floci/notifications/messages"),
                LegacyPrefixDeprecationFilter.replacement("/_floci-oci/notifications/messages"));
        assertEquals(Optional.of("/_floci"), LegacyPrefixDeprecationFilter.replacement("/_floci-oci"));
    }

    @Test
    void theSharedPrefixTheOkeWebhookAndOtherPathsAreNotDeprecated() {
        assertEquals(Optional.empty(), LegacyPrefixDeprecationFilter.replacement("/_floci/health"));
        assertEquals(Optional.empty(), LegacyPrefixDeprecationFilter.replacement("/health"));
        assertEquals(Optional.empty(), LegacyPrefixDeprecationFilter.replacement("/_floci-ociX"));
        assertEquals(Optional.empty(), LegacyPrefixDeprecationFilter.replacement("/20160918/compartments"));
        assertEquals(Optional.empty(), LegacyPrefixDeprecationFilter.replacement(
                "/_floci-oci/oke/token-webhook/ocid1.tenancy.oc1..t/ocid1.cluster.oc1.iad.c"));
    }

    @Test
    void aLegacyPathWarnsOncePerProcessNamingItsReplacement() {
        LegacyPrefixDeprecationFilter filter = new LegacyPrefixDeprecationFilter();

        filter.filter(request("/_floci-oci/health"));
        filter.filter(request("/_floci-oci/health"));
        filter.filter(request("/_floci-oci/health"));

        assertEquals(1, warnings.size(), warnings.toString());
        String message = formatted(warnings.get(0));
        assertTrue(message.contains("/_floci-oci/health"), message);
        assertTrue(message.contains("/_floci/health"), message);

        filter.filter(request("/_floci-oci/info"));
        assertEquals(2, warnings.size(), "each legacy path warns once");
    }

    @Test
    void matrixParametersAndEmptySegmentsAreStrippedFromThePath() {
        assertEquals("/_floci-oci/health", LegacyPrefixDeprecationFilter.normalize("/_floci-oci/health;x=1"));
        assertEquals("/_floci-oci/state/reset",
                LegacyPrefixDeprecationFilter.normalize("_floci-oci;a=b//state;c=d/reset/"));
        assertEquals("/_floci-oci", LegacyPrefixDeprecationFilter.normalize("/_floci-oci"));
    }

    @Test
    void requestsThatDifferOnlyInMatrixParametersWarnOnce() {
        LegacyPrefixDeprecationFilter filter = new LegacyPrefixDeprecationFilter();

        filter.filter(request("/_floci-oci/health;x=1"));
        filter.filter(request("/_floci-oci/health;x=2"));
        filter.filter(request("/_floci-oci/health"));

        assertEquals(1, warnings.size(), warnings.toString());
        String message = formatted(warnings.get(0));
        assertFalse(message.contains(";x="), message);
        assertTrue(message.contains("/_floci/health"), message);
    }

    @Test
    void requestsMatchingTheSameRouteWarnOnceWhateverTheirRawPath() throws NoSuchMethodException {
        LegacyPrefixDeprecationFilter filter = new LegacyPrefixDeprecationFilter();
        ResourceInfo resourceInfo = mock(ResourceInfo.class);
        doReturn(EmulatorInfoController.class).when(resourceInfo).getResourceClass();
        doReturn(EmulatorInfoController.class.getMethod("health")).when(resourceInfo).getResourceMethod();
        filter.resourceInfo = resourceInfo;

        filter.filter(request("/_floci-oci/health;x=1"));
        filter.filter(request("/_floci-oci/health;y=2"));
        filter.filter(request("/_floci-oci//health/"));

        assertEquals(1, warnings.size(), "the key is the route template, not the raw path: " + warnings);
    }

    @Test
    void theOkeWebhookAndTheSharedPrefixNeverWarn() {
        LegacyPrefixDeprecationFilter filter = new LegacyPrefixDeprecationFilter();

        filter.filter(request("/_floci-oci/oke/token-webhook/ocid1.tenancy.oc1..t/ocid1.cluster.oc1.iad.c"));
        filter.filter(request("/_floci/oke/token-webhook/ocid1.tenancy.oc1..t/ocid1.cluster.oc1.iad.c"));
        filter.filter(request("/_floci/health"));

        assertEquals(List.of(), warnings);
    }

    private static ContainerRequestContext request(String path) {
        ContainerRequestContext context = mock(ContainerRequestContext.class);
        UriInfo uriInfo = mock(UriInfo.class);
        when(context.getUriInfo()).thenReturn(uriInfo);
        when(uriInfo.getPath()).thenReturn(path);
        return context;
    }

    private static String formatted(LogRecord record) {
        Object[] parameters = record.getParameters();
        String message = record.getMessage();
        if (parameters != null) {
            for (Object parameter : parameters) {
                message = message + " " + parameter;
            }
        }
        return message;
    }
}
