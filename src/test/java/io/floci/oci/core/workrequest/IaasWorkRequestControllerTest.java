package io.floci.oci.core.workrequest;

import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.common.ServiceDescriptor;
import io.floci.oci.core.common.ServiceRegistry;
import io.floci.oci.core.storage.InMemoryStorage;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class IaasWorkRequestControllerTest {

    private WorkRequestService workRequests;
    private IaasWorkRequestController controller;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        lenient().when(config.defaultTenancyId()).thenReturn("ocid1.tenancy.oc1..unit");
        lenient().when(config.defaultRealm()).thenReturn("oc1");
        lenient().when(config.defaultRegion()).thenReturn("us-ashburn-1");
        lenient().when(config.hostname()).thenReturn(Optional.empty());
        workRequests = new WorkRequestService(new InMemoryStorage<>(), config);
        ServiceRegistry registry = new ServiceRegistry();
        registry.register(ServiceDescriptor.builder("compute").enabled(true).build());
        registry.register(ServiceDescriptor.builder("queue").enabled(true).build());
        controller = new IaasWorkRequestController(workRequests, registry);
    }

    private String failedLaunch() {
        return workRequests.failed("compute", "LaunchInstance", "ocid1.compartment.oc1..unit", List.of(),
                List.of(new StoredWorkRequest.ErrorEntry("InternalServerError", "pull failed"),
                        new StoredWorkRequest.ErrorEntry("InternalServerError", "start failed")));
    }

    @Test
    void listWorkRequestErrorsIsABareArrayOfCodeMessageAndTimestamp() {
        String id = failedLaunch();
        Response response = controller.listWorkRequestErrors(id, null, null, null);

        List<?> errors = assertInstanceOf(List.class, response.getEntity());
        assertEquals(2, errors.size());
        Map<?, ?> first = assertInstanceOf(Map.class, errors.get(0));
        assertEquals("InternalServerError", first.get("code"));
        assertEquals("pull failed", first.get("message"));
        assertEquals(workRequests.get(id).getTimeFinished(), first.get("timestamp"));
        assertNull(response.getHeaderString("opc-next-page"));
    }

    @Test
    void listWorkRequestErrorsPagesAndSorts() {
        String id = failedLaunch();
        Response firstPage = controller.listWorkRequestErrors(id, 1, null, "DESC");
        assertEquals("start failed", ((Map<?, ?>) ((List<?>) firstPage.getEntity()).get(0)).get("message"));
        String next = firstPage.getHeaderString("opc-next-page");
        assertNotNull(next);
        Response secondPage = controller.listWorkRequestErrors(id, 1, next, "DESC");
        assertEquals("pull failed", ((Map<?, ?>) ((List<?>) secondPage.getEntity()).get(0)).get("message"));
        assertNull(secondPage.getHeaderString("opc-next-page"));
        assertEquals("InvalidParameter", assertThrows(OciException.class,
                () -> controller.listWorkRequestErrors(id, null, null, "UP")).getCode());
    }

    @Test
    void listWorkRequestLogsIsAnEmptyArray() {
        Response response = controller.listWorkRequestLogs(failedLaunch(), null, null, null);
        assertEquals(List.of(), response.getEntity());
    }

    @Test
    void errorsAndLogsHaveTheSameChecksAsGetWorkRequest() {
        String queued = workRequests.succeeded("queue", "CreateQueue", "ocid1.compartment.oc1..unit", List.of());
        assertEquals("NotAuthorizedOrNotFound", assertThrows(OciException.class,
                () -> controller.listWorkRequestErrors(queued, null, null, null)).getCode());
        assertEquals("NotAuthorizedOrNotFound", assertThrows(OciException.class,
                () -> controller.listWorkRequestLogs(queued, null, null, null)).getCode());

        String id = failedLaunch();
        ServiceRegistry disabled = new ServiceRegistry();
        disabled.register(ServiceDescriptor.builder("compute").enabled(false).build());
        IaasWorkRequestController computeDisabled = new IaasWorkRequestController(workRequests, disabled);
        assertEquals(503, assertThrows(OciException.class,
                () -> computeDisabled.listWorkRequestErrors(id, null, null, null)).getHttpStatus());
        assertEquals(503, assertThrows(OciException.class,
                () -> computeDisabled.listWorkRequestLogs(id, null, null, null)).getHttpStatus());
    }
}
