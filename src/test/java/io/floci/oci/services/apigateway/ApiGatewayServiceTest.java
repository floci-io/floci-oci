package io.floci.oci.services.apigateway;

import io.floci.core.storage.InMemoryStorage;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.NetworkReferences;
import io.floci.oci.core.common.OciContext;
import io.floci.oci.core.common.OciEvents;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.workrequest.StoredWorkRequest;
import io.floci.oci.core.workrequest.WorkRequestService;
import io.floci.oci.services.apigateway.model.StoredDeployment;
import io.floci.oci.services.apigateway.model.StoredGateway;
import io.floci.oci.testing.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class ApiGatewayServiceTest {

    private static final String TENANCY = "ocid1.tenancy.oc1..apigwtesttenancy";
    private static final String COMPARTMENT = "ocid1.compartment.oc1..apigwtestcompartment";
    private static final String SUBNET = "ocid1.subnet.oc1.iad.apigwtestsubnet";
    private static final ApiGatewayService.ListFilter NO_FILTER =
            new ApiGatewayService.ListFilter(null, null, null, null, null, null);

    private final List<OciEvents.Event> events = new ArrayList<>();
    private WorkRequestService workRequests;
    private NetworkReferences networkReferences;
    private ApiGatewayService service;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        lenient().when(config.defaultTenancyId()).thenReturn(TENANCY);
        lenient().when(config.defaultRealm()).thenReturn("oc1");
        lenient().when(config.defaultRegion()).thenReturn("us-ashburn-1");
        lenient().when(config.hostname()).thenReturn(Optional.empty());
        lenient().when(config.effectiveBaseUrl()).thenReturn("http://localhost:4599");
        workRequests = new WorkRequestService(new InMemoryStorage<>(), config);
        networkReferences = mock(NetworkReferences.class);
        service = new ApiGatewayService(new InMemoryStorage<>(), new InMemoryStorage<>(), config, null, workRequests,
                OciContext.fromConfig(config), networkReferences, new MutableClock(),
                events::add);
    }

    private static Map<String, Object> gatewayDetails() {
        Map<String, Object> details = new HashMap<>();
        details.put("compartmentId", COMPARTMENT);
        details.put("endpointType", "PUBLIC");
        details.put("subnetId", SUBNET);
        return details;
    }

    private StoredGateway gateway() {
        return service.createGateway(gatewayDetails()).resource();
    }

    private static Map<String, Object> stockSpec(int status, String body) {
        Map<String, Object> backend = new LinkedHashMap<>();
        backend.put("type", "STOCK_RESPONSE_BACKEND");
        backend.put("status", status);
        backend.put("body", body);
        Map<String, Object> route = new LinkedHashMap<>();
        route.put("path", "/hello");
        route.put("methods", List.of("GET"));
        route.put("backend", backend);
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("routes", List.of(route));
        return spec;
    }

    private static Map<String, Object> deploymentDetails(String gatewayId, String pathPrefix,
                                                         Map<String, Object> spec) {
        Map<String, Object> details = new HashMap<>();
        details.put("gatewayId", gatewayId);
        details.put("compartmentId", COMPARTMENT);
        details.put("pathPrefix", pathPrefix);
        details.put("specification", spec);
        return details;
    }

    @Test
    void createGatewayIsActiveWithAHostnameAndChecksItsSubnet() {
        StoredGateway gateway = gateway();

        assertEquals("ACTIVE", gateway.getLifecycleState());
        assertTrue(gateway.getId().startsWith("ocid1.apigateway.oc1.iad."));
        assertTrue(gateway.getLabel().matches("[a-z2-7]{26}"), gateway.getLabel());
        assertEquals(gateway.getLabel() + ".apigateway.us-ashburn-1.oci.localhost.floci.io", gateway.getHostname());
        assertEquals(TENANCY, gateway.getTenancyId());
        verify(networkReferences).requireSubnet(SUBNET);
        Map<String, Object> wire = ApiGatewayWire.gateway(gateway, false);
        assertEquals(List.of(Map.of("ipAddress", "127.0.0.1")), wire.get("ipAddresses"));
        assertEquals("IPV4", wire.get("ipMode"));
        assertFalse(ApiGatewayWire.gateway(gateway, true).containsKey("ipAddresses"),
                "GatewaySummary has no ipAddresses");
    }

    @Test
    void createGatewayRequiresASubnetAndAKnownEndpointType() {
        Map<String, Object> noSubnet = gatewayDetails();
        noSubnet.remove("subnetId");
        OciException missing = assertThrows(OciException.class, () -> service.createGateway(noSubnet));
        assertEquals("MissingParameter", missing.getCode());

        Map<String, Object> badType = gatewayDetails();
        badType.put("endpointType", "INTERNAL");
        OciException invalid = assertThrows(OciException.class, () -> service.createGateway(badType));
        assertEquals(400, invalid.getHttpStatus());
        assertEquals("InvalidParameter", invalid.getCode());
    }

    @Test
    void anUnknownSubnetIsRejectedAndNothingIsStored() {
        doThrow(OciException.relatedResourceNotAuthorizedOrNotFound("no subnet"))
                .when(networkReferences).requireSubnet(SUBNET);

        OciException e = assertThrows(OciException.class, () -> service.createGateway(gatewayDetails()));

        assertEquals("RelatedResourceNotAuthorizedOrNotFound", e.getCode());
        assertTrue(service.listGateways(COMPARTMENT, NO_FILTER).isEmpty());
    }

    @Test
    void writesRecordSucceededWorkRequestsTerraformCanMatch() {
        ApiGatewayService.Result<StoredGateway> created = service.createGateway(gatewayDetails());

        StoredWorkRequest workRequest = workRequests.get(ApiGatewayService.SERVICE, created.workRequestId());
        assertEquals("CREATE_GATEWAY", workRequest.getOperationType());
        assertEquals("SUCCEEDED", workRequest.getStatus());
        assertNotNull(workRequest.getTimeFinished());
        StoredWorkRequest.Resource resource = workRequest.getResources().getFirst();
        assertEquals("gateway", resource.getEntityType());
        assertEquals("CREATED", resource.getActionType());
        assertEquals(created.resource().getId(), resource.getIdentifier());

        String deleted = service.deleteGateway(created.resource().getId(), null, null);
        StoredWorkRequest.Resource gone = workRequests.get(ApiGatewayService.SERVICE, deleted).getResources()
                .getFirst();
        assertEquals("DELETED", gone.getActionType());
        assertEquals("DELETED", service.getGateway(created.resource().getId()).getLifecycleState());
        assertTrue(service.listGateways(COMPARTMENT, NO_FILTER).isEmpty(), "a deleted gateway leaves the list");
    }

    @Test
    void theSpecificationRoundTripsVerbatim() {
        StoredGateway gateway = gateway();
        Map<String, Object> spec = stockSpec(200, "hi");
        spec.put("requestPolicies", Map.of(
                "authentication", Map.of("type", "JWT_AUTHENTICATION", "tokenHeader", "Authorization",
                        "issuers", List.of("https://issuer.example"), "audiences", List.of("api"),
                        "publicKeys", Map.of("type", "REMOTE_JWKS", "uri", "https://issuer.example/jwks")),
                "rateLimiting", Map.of("rateInRequestsPerSecond", 10, "rateKey", "CLIENT_IP")));
        spec.put("loggingPolicies", Map.of("executionLog", Map.of("logLevel", "INFO")));

        StoredDeployment deployment = service.createDeployment(deploymentDetails(gateway.getId(), "/v1", spec))
                .resource();

        assertEquals(spec, ApiGatewayWire.deployment(service.getDeployment(deployment.getId()), false)
                .get("specification"));
        assertEquals("http://" + gateway.getHostname() + ":4599/v1", deployment.getEndpoint());
        assertFalse(ApiGatewayWire.deployment(deployment, true).containsKey("specification"),
                "DeploymentSummary has no specification");
    }

    @Test
    void anUnknownBackendTypeIsA400() {
        StoredGateway gateway = gateway();
        Map<String, Object> spec = stockSpec(200, "hi");
        @SuppressWarnings("unchecked")
        Map<String, Object> route = (Map<String, Object>) ((List<?>) spec.get("routes")).getFirst();
        route.put("backend", Map.of("type", "LAMBDA_BACKEND"));

        OciException e = assertThrows(OciException.class,
                () -> service.createDeployment(deploymentDetails(gateway.getId(), "/v1", spec)));

        assertEquals(400, e.getHttpStatus());
        assertEquals("InvalidParameter", e.getCode());
    }

    @Test
    void aDuplicatePathPrefixOnTheSameGatewayIsAConflict() {
        StoredGateway gateway = gateway();
        service.createDeployment(deploymentDetails(gateway.getId(), "/v1", stockSpec(200, "a")));

        OciException e = assertThrows(OciException.class,
                () -> service.createDeployment(deploymentDetails(gateway.getId(), "/v1", stockSpec(200, "b"))));

        assertEquals(409, e.getHttpStatus());
        assertEquals("Conflict", e.getCode());
        StoredGateway other = gateway();
        assertNotNull(service.createDeployment(deploymentDetails(other.getId(), "/v1", stockSpec(200, "c"))),
                "the same prefix on another gateway is fine");
    }

    @Test
    void aDeploymentNeedsALiveGateway() {
        StoredGateway gateway = gateway();
        service.deleteGateway(gateway.getId(), null, null);

        OciException e = assertThrows(OciException.class,
                () -> service.createDeployment(deploymentDetails(gateway.getId(), "/v1", stockSpec(200, "a"))));

        assertEquals(400, e.getHttpStatus());
        assertEquals("RelatedResourceNotAuthorizedOrNotFound", e.getCode());
    }

    @Test
    void deletingAGatewayWithDeploymentsIsAConflictUntilTheyAreDeleted() {
        StoredGateway gateway = gateway();
        StoredDeployment deployment = service.createDeployment(
                deploymentDetails(gateway.getId(), "/v1", stockSpec(200, "a"))).resource();

        OciException e = assertThrows(OciException.class,
                () -> service.deleteGateway(gateway.getId(), null, null));
        assertEquals(409, e.getHttpStatus());
        assertEquals("Conflict", e.getCode());

        service.deleteDeployment(deployment.getId(), null, null);
        service.deleteGateway(gateway.getId(), null, null);
        assertEquals("DELETED", service.getGateway(gateway.getId()).getLifecycleState());
    }

    @Test
    void locksRefuseChangesUnlessOverridden() {
        Map<String, Object> details = gatewayDetails();
        details.put("locks", List.of(Map.of("type", "DELETE", "message", "keep")));
        StoredGateway gateway = service.createGateway(details).resource();

        service.updateGateway(gateway.getId(), Map.of("displayName", "renamed"), null, null);
        OciException delete = assertThrows(OciException.class,
                () -> service.deleteGateway(gateway.getId(), null, null));
        assertEquals("ResourceLocked", delete.getCode());
        assertEquals(409, delete.getHttpStatus());

        service.addGatewayLock(gateway.getId(), Map.of("type", "FULL"), null);
        OciException update = assertThrows(OciException.class,
                () -> service.updateGateway(gateway.getId(), Map.of("displayName", "again"), null, null));
        assertEquals("ResourceLocked", update.getCode());

        service.updateGateway(gateway.getId(), Map.of("displayName", "forced"), null, true);
        assertEquals("forced", service.getGateway(gateway.getId()).getDisplayName());
        service.removeGatewayLock(gateway.getId(), Map.of("type", "FULL"), null);
        service.removeGatewayLock(gateway.getId(), Map.of("type", "DELETE"), null);
        service.deleteGateway(gateway.getId(), null, null);
    }

    @Test
    void ifMatchIsChecked() {
        StoredGateway gateway = gateway();

        OciException e = assertThrows(OciException.class,
                () -> service.updateGateway(gateway.getId(), Map.of("displayName", "x"), "stale", null));

        assertEquals(412, e.getHttpStatus());
        service.updateGateway(gateway.getId(), Map.of("displayName", "x"), gateway.getEtag(), null);
    }

    @Test
    void theGatewayHoldsItsSubnetAndNsgsUntilDeleted() {
        Map<String, Object> details = gatewayDetails();
        details.put("networkSecurityGroupIds", List.of("ocid1.networksecuritygroup.oc1.iad.nsg1"));
        StoredGateway gateway = service.createGateway(details).resource();

        assertEquals(List.of("API gateway " + gateway.getId()), service.resourcesUsing(SUBNET));
        assertEquals(1, service.resourcesUsing("ocid1.networksecuritygroup.oc1.iad.nsg1").size());
        assertEquals(List.of("API gateway " + gateway.getId()), service.resourcesIn(TENANCY, COMPARTMENT));

        service.deleteGateway(gateway.getId(), null, null);
        assertTrue(service.resourcesUsing(SUBNET).isEmpty());
        assertTrue(service.resourcesIn(TENANCY, COMPARTMENT).isEmpty());
    }

    @Test
    void theDataPlaneFindsAGatewayByLabelAndOnlyItsActiveDeployments() {
        StoredGateway gateway = gateway();
        StoredDeployment kept = service.createDeployment(
                deploymentDetails(gateway.getId(), "/v1", stockSpec(200, "a"))).resource();
        StoredDeployment dropped = service.createDeployment(
                deploymentDetails(gateway.getId(), "/v2", stockSpec(200, "b"))).resource();
        service.deleteDeployment(dropped.getId(), null, null);

        StoredGateway found = service.gatewayByLabel(gateway.getLabel()).orElseThrow();

        assertEquals(gateway.getId(), found.getId());
        assertEquals(List.of(kept.getId()),
                service.activeDeployments(found).stream().map(StoredDeployment::getId).toList());
        assertTrue(service.gatewayByLabel("aaaaaaaaaaaaaaaaaaaaaaaaaa").isEmpty());
    }

    @Test
    void updateDeploymentReplacesTheSpecificationAfterCheckingIt() {
        StoredGateway gateway = gateway();
        StoredDeployment deployment = service.createDeployment(
                deploymentDetails(gateway.getId(), "/v1", stockSpec(200, "a"))).resource();

        assertThrows(OciException.class, () -> service.updateDeployment(deployment.getId(),
                Map.of("specification", Map.of("routes", List.of(Map.of("path", "/x")))), null, null));
        service.updateDeployment(deployment.getId(), Map.of("specification", stockSpec(201, "b")), null, null);

        assertEquals(stockSpec(201, "b"), service.getDeployment(deployment.getId()).getSpecification());
    }

    @Test
    void aRejectedUpdateChangesNothing() {
        StoredGateway gateway = gateway();
        String gatewayEtag = service.getGateway(gateway.getId()).getEtag();
        String gatewayName = service.getGateway(gateway.getId()).getDisplayName();
        Map<String, Object> gatewayUpdate = new HashMap<>();
        gatewayUpdate.put("displayName", "renamed");
        gatewayUpdate.put("networkSecurityGroupIds", List.of("ocid1.networksecuritygroup.oc1.iad.nsg1"));
        gatewayUpdate.put("freeformTags", "not an object");
        assertThrows(OciException.class, () -> service.updateGateway(gateway.getId(), gatewayUpdate, null, null));
        StoredGateway unchangedGateway = service.getGateway(gateway.getId());
        assertEquals(gatewayName, unchangedGateway.getDisplayName());
        assertEquals(gatewayEtag, unchangedGateway.getEtag());
        assertTrue(unchangedGateway.getNetworkSecurityGroupIds().isEmpty());

        StoredDeployment deployment = service.createDeployment(
                deploymentDetails(gateway.getId(), "/v1", stockSpec(200, "a"))).resource();
        String deploymentEtag = service.getDeployment(deployment.getId()).getEtag();
        Map<String, Object> deploymentUpdate = new HashMap<>();
        deploymentUpdate.put("specification", stockSpec(201, "b"));
        deploymentUpdate.put("displayName", 123);
        assertThrows(OciException.class,
                () -> service.updateDeployment(deployment.getId(), deploymentUpdate, null, null));
        StoredDeployment unchangedDeployment = service.getDeployment(deployment.getId());
        assertEquals(stockSpec(200, "a"), unchangedDeployment.getSpecification());
        assertEquals(deploymentEtag, unchangedDeployment.getEtag());

        service.addDeploymentLock(deployment.getId(), Map.of("type", "DELETE", "message", "keep"), null);
        String lockedEtag = service.getDeployment(deployment.getId()).getEtag();
        assertThrows(OciException.class, () -> service.addDeploymentLock(deployment.getId(),
                Map.of("type", "DELETE", "message", 123), null));
        StoredDeployment stillLocked = service.getDeployment(deployment.getId());
        assertEquals(1, stillLocked.getLocks().size());
        assertEquals("keep", stillLocked.getLocks().getFirst().get("message"));
        assertEquals(lockedEtag, stillLocked.getEtag());
    }

    @Test
    void everyOperationEmitsItsBeginAndItsEnd() {
        StoredGateway gateway = gateway();
        String deployment = service.createDeployment(
                deploymentDetails(gateway.getId(), "/v1", stockSpec(200, "a"))).resource().getId();
        service.updateDeployment(deployment, Map.of("displayName", "shop"), null, null);
        service.changeDeploymentCompartment(deployment, "other", null, null);
        service.addDeploymentLock(deployment, Map.of("type", "DELETE"), null);
        service.removeDeploymentLock(deployment, Map.of("type", "DELETE"), null);
        assertThrows(OciException.class, () -> service.deleteGateway(gateway.getId(), null, null));
        service.deleteDeployment(deployment, null, null);
        service.updateGateway(gateway.getId(), Map.of("displayName", "edge"), null, null);
        service.changeGatewayCompartment(gateway.getId(), "other", null, null);
        service.deleteGateway(gateway.getId(), null, null);

        List<String> expected = new ArrayList<>();
        for (String operation : List.of("creategateway", "createdeployment", "updatedeployment",
                "changedeploymentcompartment", "deletedeployment", "updategateway", "changegatewaycompartment",
                "deletegateway")) {
            expected.add("com.oraclecloud.apigateway." + operation + ".begin");
            expected.add("com.oraclecloud.apigateway." + operation + ".end");
        }
        assertEquals(expected, events.stream().map(OciEvents.Event::eventType).toList());
        assertEquals(new OciEvents.Event("com.oraclecloud.apigateway.updategateway.end", "apigateway", COMPARTMENT,
                "edge", gateway.getId(), null, Map.of(), Map.of(), null), events.get(11));
        assertEquals(List.of(COMPARTMENT, "other"),
                List.of(events.get(6).compartmentId(), events.get(7).compartmentId()));
        assertEquals(List.of(COMPARTMENT, "other"),
                List.of(events.get(12).compartmentId(), events.get(13).compartmentId()));
    }

    @Test
    void labelsAreStableBase32() {
        assertEquals(ApiGatewayService.label("ocid1.apigateway.oc1.iad.x"),
                ApiGatewayService.label("ocid1.apigateway.oc1.iad.x"));
        assertNotEquals(ApiGatewayService.label("ocid1.apigateway.oc1.iad.x"),
                ApiGatewayService.label("ocid1.apigateway.oc1.iad.y"));
        assertTrue(ApiGatewayService.label("ocid1.apigateway.oc1.iad.x").matches("[a-z2-7]{26}"));
    }

    @Test
    void anInvalidStoredPolicyIsLoggedOncePerSpecification() {
        StoredDeployment deployment = new StoredDeployment();
        deployment.setId("ocid1.apideployment.oc1.iad.storedinvalid");
        deployment.setSpecification(Map.of("requestPolicies", Map.of("rateLimiting",
                Map.of("rateKey", "CLIENT_IP", "rateInRequestsPerSecond", 0))));
        List<LogRecord> logged = new ArrayList<>();
        Handler handler = new Handler() {
            @Override
            public void publish(LogRecord logRecord) {
                logged.add(logRecord);
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        Logger logger = Logger.getLogger(ApiGatewayService.class.getName());
        logger.addHandler(handler);
        try {
            service.specificationOf(deployment);
            service.specificationOf(deployment);
            assertEquals(1, logged.size());
            deployment.setSpecification(Map.of("requestPolicies", Map.of("rateLimiting",
                    Map.of("rateKey", "OTHER", "rateInRequestsPerSecond", 1))));
            service.specificationOf(deployment);
            service.specificationOf(deployment);
        } finally {
            logger.removeHandler(handler);
        }

        assertEquals(2, logged.size());
        assertEquals(Level.WARNING.intValue(), logged.getFirst().getLevel().intValue());
    }
}
