package io.floci.oci.lifecycle;

import io.floci.core.lifecycle.InitLifecycleState;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.StorageException;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.ServiceRegistry;
import io.floci.oci.core.storage.StorageReset;
import io.floci.oci.core.tls.SidecarCertificates;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EmulatorInfoControllerTest {

    private static final String CERT = "-----BEGIN CERTIFICATE-----\nMIIBszCCAVmgAwIBAgIUQ0==\n-----END CERTIFICATE-----";
    private static final String KEY = "-----BEGIN PRIVATE KEY-----\nMIGHAgEAMBMGByqGSM49==\n-----END PRIVATE KEY-----";

    @Test
    void certificatesOnly_keepsEveryCertificateAndDropsTheKey() {
        Optional<String> pem = EmulatorInfoController.certificatesOnly(KEY + "\n" + CERT + "\n" + CERT + "\n");

        assertTrue(pem.isPresent());
        assertFalse(pem.get().contains("PRIVATE KEY"));
        assertEquals(2, pem.get().split("BEGIN CERTIFICATE", -1).length - 1);
    }

    @Test
    void certificatesOnly_isEmptyWithoutACertificate() {
        assertTrue(EmulatorInfoController.certificatesOnly(KEY).isEmpty());
    }

    @Test
    void manifestServices_mapsHealthStatesToEnabledAndDisabled() {
        Map<String, String> services = EmulatorInfoController.manifestServices(
                Map.of("queue", "available", "identity", "running"));

        assertEquals(Map.of("identity", "enabled", "queue", "disabled"), services);
        assertEquals("identity", services.keySet().iterator().next());
    }

    @Test
    void healthBody_carriesTheRequiredFieldsFirst() {
        Map<String, Object> body = EmulatorInfoController.healthBody(Map.of("identity", "running"), "1.2.3");

        assertEquals("UP", body.get("status"));
        assertEquals("oci", body.get("cloud"));
        assertEquals("1.2.3", body.get("version"));
        assertEquals(Map.of("identity", "running"), body.get("services"));
    }

    @Test
    void reset_checksTheDataDirectoryThenClearsServicesThenStores() {
        StorageReset storage = mock(StorageReset.class);
        Resettable service = mock(Resettable.class);

        assertEquals(Map.of("status", "OK"), controller(storage, service).reset().getEntity());

        InOrder order = inOrder(storage, service);
        order.verify(storage).requireAllowed();
        order.verify(service).clear();
        order.verify(storage).clear();
    }

    @Test
    void reset_refusedForTheDataDirectoryClearsNothing() {
        StorageReset storage = mock(StorageReset.class);
        Resettable service = mock(Resettable.class);
        doThrow(new StorageException("shared")).when(storage).requireAllowed();

        assertThrows(StorageException.class, () -> controller(storage, service).reset());

        verify(service, never()).clear();
        verify(storage, never()).clear();
    }

    @SuppressWarnings("unchecked")
    private static EmulatorInfoController controller(StorageReset storage, Resettable service) {
        Instance<Resettable> services = mock(Instance.class);
        when(services.iterator()).thenReturn(List.of(service).iterator());
        return new EmulatorInfoController(mock(ServiceRegistry.class), mock(InitLifecycleState.class), storage, services,
                mock(EmulatorConfig.class), mock(SidecarCertificates.class));
    }
}
