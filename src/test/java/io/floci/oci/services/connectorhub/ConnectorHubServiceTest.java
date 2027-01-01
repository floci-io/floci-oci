package io.floci.oci.services.connectorhub;

import io.floci.core.storage.InMemoryStorage;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.OciContext;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.workrequest.StoredWorkRequest;
import io.floci.oci.core.workrequest.WorkRequestService;
import io.floci.oci.services.connectorhub.model.StoredServiceConnector;
import io.floci.oci.testing.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;

class ConnectorHubServiceTest {

    private static final String TENANCY = "ocid1.tenancy.oc1..schtest";
    private static final String COMPARTMENT = "ocid1.compartment.oc1..schtest";
    private static final Map<String, Object> STREAM = Map.of("kind", "streaming", "streamId", "ocid1.stream.oc1.iad.in");
    private static final Map<String, Object> LOGS = Map.of("kind", "logging",
            "logSources", List.of(Map.of("compartmentId", COMPARTMENT)));
    private static final Map<String, Object> BUCKET = Map.of("kind", "objectStorage", "bucketName", "archive");

    private ConnectorHubService service;
    private WorkRequestService workRequests;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        lenient().when(config.defaultRealm()).thenReturn("oc1");
        lenient().when(config.defaultRegion()).thenReturn("us-ashburn-1");
        lenient().when(config.defaultTenancyId()).thenReturn(TENANCY);
        workRequests = new WorkRequestService(new InMemoryStorage<>(), config);
        service = new ConnectorHubService(new InMemoryStorage<>(), config, null, workRequests,
                OciContext.fromConfig(config), () -> "test-namespace", new MutableClock());
    }

    @SafeVarargs
    private static Map<String, Object> details(Map<String, Object> source, Map<String, Object> target,
                                               Map<String, Object>... tasks) {
        Map<String, Object> details = new HashMap<>();
        details.put("compartmentId", COMPARTMENT);
        details.put("displayName", "archive");
        details.put("source", source);
        details.put("target", target);
        details.put("tasks", List.of(tasks));
        return details;
    }

    private String create(Map<String, Object> details) {
        return finished(service.create(details), "CREATE_SERVICE_CONNECTOR", "CREATED");
    }

    private String finished(String workRequestId, String operation, String action) {
        StoredWorkRequest workRequest = workRequests.get(ConnectorHubService.WR_SERVICE, workRequestId);
        assertEquals("SUCCEEDED", workRequest.getStatus());
        assertEquals(operation, workRequest.getOperationType());
        StoredWorkRequest.Resource resource = workRequest.getResources().getFirst();
        assertEquals("serviceConnector", resource.getEntityType());
        assertEquals(action, resource.getActionType());
        return resource.getIdentifier();
    }

    @Test
    void createKeepsTheConfigurationAndAddsTheNamespace() {
        StoredServiceConnector connector = service.get(create(details(STREAM, BUCKET)));

        assertTrue(connector.getId().startsWith("ocid1.serviceconnector.oc1.iad."), connector.getId());
        assertEquals("ACTIVE", connector.getLifecycleState());
        assertEquals(STREAM, connector.toWire().get("source"));
        assertEquals(Map.of("kind", "objectStorage", "namespace", "test-namespace", "bucketName", "archive"),
                connector.toWire().get("target"));
        assertFalse(connector.toSummaryWire().containsKey("source"));
        assertFalse(connector.toWire().containsKey("positions"));
    }

    static Stream<Arguments> refused() {
        Map<String, Object> filter = Map.of("kind", "logRule", "condition", "data.level = 'ERROR'");
        return Stream.of(
                Arguments.of(400, "MissingParameter", details(null, BUCKET)),
                Arguments.of(400, "MissingParameter", details(STREAM, null)),
                Arguments.of(400, "MissingParameter", details(Map.of("kind", "streaming"), BUCKET)),
                Arguments.of(400, "MissingParameter", details(Map.of("kind", "logging"), BUCKET)),
                Arguments.of(400, "MissingParameter", details(STREAM, Map.of("kind", "objectStorage"))),
                Arguments.of(400, "InvalidParameter", details(Map.of("kind", "kafka"), BUCKET)),
                Arguments.of(400, "InvalidParameter", details(Map.of("kind", "streaming", "streamId", "s",
                        "cursor", Map.of("kind", "AT_TIME")), BUCKET)),
                Arguments.of(400, "InvalidParameter", details(STREAM, BUCKET, filter)),
                Arguments.of(400, "InvalidParameter", details(LOGS, BUCKET,
                        Map.of("kind", "logRule", "condition", "data.level = 'ERROR' | count"))),
                Arguments.of(400, "InvalidParameter", details(STREAM, Map.of("kind", "functions", "functionId", "f",
                        "batchSizeInKbs", 10, "batchSizeInNum", 10))),
                Arguments.of(400, "InvalidParameter", details(STREAM, Map.of("kind", "functions", "functionId", "f",
                        "batchTimeInSec", -1))),
                Arguments.of(501, "MethodNotImplemented", details(Map.of("kind", "monitoring"), BUCKET)),
                Arguments.of(501, "MethodNotImplemented", details(STREAM, Map.of("kind", "notifications"))),
                Arguments.of(501, "MethodNotImplemented", details(STREAM, BUCKET,
                        Map.of("kind", "function", "functionId", "f"))),
                Arguments.of(501, "MethodNotImplemented", details(Map.of("kind", "logging", "logSources",
                        List.of(Map.of("compartmentId", COMPARTMENT, "logGroupId", "_Audit"))), BUCKET)));
    }

    @ParameterizedTest
    @MethodSource
    void refused(int status, String code, Map<String, Object> details) {
        OciException refused = assertThrows(OciException.class, () -> service.create(details));

        assertEquals(status, refused.getHttpStatus());
        assertEquals(code, refused.getCode());
        assertTrue(service.list(COMPARTMENT, null, null, null, null).isEmpty());
    }

    @Test
    void updateResetsTheConnectorOnlyWhenItsConfigurationChanges() {
        String id = create(details(STREAM, BUCKET));
        String generation = service.get(id).getGeneration();
        service.delivered(id, generation, Map.of("0", 7L));

        // Terraform sends the whole configuration for a new name, with 0 for the limits it does not set.
        Map<String, Object> renamed = details(STREAM, Map.of("kind", "objectStorage", "bucketName", "archive",
                "batchRolloverSizeInMBs", 0, "batchRolloverTimeInMs", 0));
        renamed.put("displayName", "renamed");
        finished(service.update(id, renamed, null), "UPDATE_SERVICE_CONNECTOR", "UPDATED");
        assertEquals("renamed", service.get(id).getDisplayName());
        assertEquals(Map.of("0", 7L), service.get(id).getPositions());

        service.update(id, Map.of("target", Map.of("kind", "objectStorage", "bucketName", "other")), null);
        assertEquals(Map.of(), service.get(id).getPositions());
        service.delivered(id, generation, Map.of("0", 9L));
        assertEquals(Map.of(), service.get(id).getPositions(), "a batch of the old configuration moves nothing");
    }

    @Test
    void updateChecksTheTasksAgainstTheNewSource() {
        String id = create(details(LOGS, BUCKET, Map.of("kind", "logRule", "condition", "type = 'app'")));

        assertThrows(OciException.class, () -> service.update(id, Map.of("source", STREAM), null));

        assertEquals("logging", service.get(id).getSource().get("kind"));
        service.update(id, Map.of("source", STREAM, "tasks", List.of()), null);
        assertEquals(List.of(), service.get(id).getTasks());
    }

    @Test
    void deactivateKeepsThePositionAndActivateNeedsAnInactiveConnector() {
        String id = create(details(STREAM, BUCKET));
        service.delivered(id, service.get(id).getGeneration(), Map.of("0", 7L));

        assertEquals(409, assertThrows(OciException.class, () -> service.activate(id, null)).getHttpStatus());
        finished(service.deactivate(id, null), "DEACTIVATE_SERVICE_CONNECTOR", "UPDATED");
        assertEquals("INACTIVE", service.get(id).getLifecycleState());
        assertTrue(service.active().isEmpty());
        finished(service.activate(id, null), "ACTIVATE_SERVICE_CONNECTOR", "UPDATED");
        assertEquals(1, service.active().size());
        assertEquals(Map.of("0", 7L), service.get(id).getPositions());
    }

    @Test
    void aDeletedConnectorIsReadableButCannotChange() {
        String id = create(details(STREAM, BUCKET));
        assertEquals(List.of("connector " + id), service.resourcesIn(TENANCY, COMPARTMENT));

        finished(service.delete(id, null), "DELETE_SERVICE_CONNECTOR", "DELETED");

        assertEquals("DELETED", service.get(id).getLifecycleState());
        assertEquals(404, assertThrows(OciException.class, () -> service.delete(id, null)).getHttpStatus());
        assertEquals(List.of(), service.resourcesIn(TENANCY, COMPARTMENT));
    }

    @Test
    void aStaleEtagIsRefused() {
        String id = create(details(STREAM, BUCKET));
        String etag = service.get(id).getEtag();
        service.update(id, Map.of("displayName", "renamed"), etag);

        assertEquals(412, assertThrows(OciException.class, () -> service.delete(id, etag)).getHttpStatus());
    }

    @Test
    void listFiltersAndSortsNewestFirst() {
        String first = create(details(STREAM, BUCKET));
        Map<String, Object> named = details(STREAM, BUCKET);
        named.put("displayName", "zeta");
        String second = create(named);
        service.deactivate(first, null);

        assertEquals(List.of(second, first), ids(null, null, null));
        assertEquals(List.of(first, second), ids(null, null, "displayName"));
        assertEquals(List.of(first), ids("INACTIVE", null, null));
        assertEquals(List.of(second), ids(null, "zeta", null));
    }

    private List<String> ids(String lifecycleState, String displayName, String sortBy) {
        return service.list(COMPARTMENT, lifecycleState, displayName, sortBy, null).stream()
                .map(StoredServiceConnector::getId).toList();
    }
}
