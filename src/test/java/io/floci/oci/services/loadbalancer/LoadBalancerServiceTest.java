package io.floci.oci.services.loadbalancer;

import io.floci.core.storage.InMemoryStorage;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.NetworkReferences;
import io.floci.oci.core.common.OciContext;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.workrequest.WorkRequestService;
import io.floci.oci.services.loadbalancer.model.StoredBackend;
import io.floci.oci.services.loadbalancer.model.StoredLoadBalancer;
import io.floci.oci.testing.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;

class LoadBalancerServiceTest {

    private static final String TENANCY = "ocid1.tenancy.oc1..lbtesttenancy";
    private static final String COMPARTMENT = "ocid1.compartment.oc1..lbtestcompartment";
    private static final String SUBNET = "ocid1.subnet.oc1.iad.lbtestsubnet";
    private static final String NSG = "ocid1.networksecuritygroup.oc1.iad.lbtestnsg";

    /** Knows {@link #SUBNET} and {@link #NSG} and nothing else. */
    private static final NetworkReferences ONE_SUBNET = new NetworkReferences() {
        @Override
        public void requireVcn(String vcnId) {
        }

        @Override
        public void requireSubnets(Collection<String> subnetIds) {
            for (String id : subnetIds) {
                if (!SUBNET.equals(id)) {
                    throw OciException.relatedResourceNotAuthorizedOrNotFound(
                            "Authorization failed or requested resource not found: subnet " + id);
                }
            }
        }

        @Override
        public void requireNsgs(Collection<String> nsgIds) {
            for (String id : nsgIds) {
                if (!NSG.equals(id)) {
                    throw OciException.relatedResourceNotAuthorizedOrNotFound(
                            "Authorization failed or requested resource not found: networksecuritygroup " + id);
                }
            }
        }

        @Override
        public String attachVnic(VnicRequest request) {
            throw new UnsupportedOperationException("Load balancers attach no VNICs");
        }

        @Override
        public void setVnicPrivateIp(String vnicId, String privateIp) {
            throw new UnsupportedOperationException("Load balancers attach no VNICs");
        }

        @Override
        public void detachVnic(String vnicId) {
            throw new UnsupportedOperationException("Load balancers attach no VNICs");
        }
    };

    private LoadBalancerService service;
    private WorkRequestService workRequests;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        lenient().when(config.defaultTenancyId()).thenReturn(TENANCY);
        lenient().when(config.defaultRealm()).thenReturn("oc1");
        lenient().when(config.defaultRegion()).thenReturn("us-ashburn-1");
        lenient().when(config.hostname()).thenReturn(Optional.empty());
        lenient().when(config.services().loadbalancer().mock()).thenReturn(true);
        workRequests = new WorkRequestService(new InMemoryStorage<>(), config);
        service = new LoadBalancerService(new InMemoryStorage<>(), config, null, workRequests,
                OciContext.fromConfig(config), ONE_SUBNET, null, null, new MutableClock());
    }

    private static Map<String, Object> createDetails() {
        Map<String, Object> details = new HashMap<>();
        details.put("compartmentId", COMPARTMENT);
        details.put("displayName", "web-lb");
        details.put("shapeName", "flexible");
        details.put("shapeDetails", Map.of("minimumBandwidthInMbps", 10, "maximumBandwidthInMbps", 100));
        details.put("subnetIds", List.of(SUBNET));
        return details;
    }

    private String createLoadBalancer() {
        String workRequestId = service.createLoadBalancer(createDetails());
        return (String) service.getWorkRequest(workRequestId).get("loadBalancerId");
    }

    private static Map<String, Object> backendSetDetails(String name) {
        Map<String, Object> details = new HashMap<>();
        details.put("name", name);
        details.put("policy", "ROUND_ROBIN");
        details.put("healthChecker", Map.of("protocol", "HTTP"));
        return details;
    }

    private static Map<String, Object> listenerDetails(String name, String backendSet, int port) {
        Map<String, Object> details = new HashMap<>();
        details.put("name", name);
        details.put("defaultBackendSetName", backendSet);
        details.put("port", port);
        details.put("protocol", "HTTP");
        return details;
    }

    @Test
    void createRecordsASucceededWorkRequestCarryingTheLoadBalancerId() {
        String workRequestId = service.createLoadBalancer(createDetails());

        Map<String, Object> workRequest = service.getWorkRequest(workRequestId);
        assertEquals("SUCCEEDED", workRequest.get("lifecycleState"));
        assertEquals("CreateLoadBalancer", workRequest.get("type"));
        assertEquals(List.of(), workRequest.get("errorDetails"));
        String id = (String) workRequest.get("loadBalancerId");
        assertTrue(id.startsWith("ocid1.loadbalancer.oc1.iad."), id);
        StoredLoadBalancer lb = service.getLoadBalancer(id);
        assertEquals("ACTIVE", lb.getLifecycleState());
        assertEquals(List.of("127.0.0.1"), lb.getIpAddresses());
    }

    @Test
    void everyMutationsWorkRequestCarriesTheLoadBalancerId() {
        String id = createLoadBalancer();
        List<String> workRequestIds = List.of(
                service.createBackendSet(id, backendSetDetails("bs"), null),
                service.createBackend(id, "bs", Map.of("ipAddress", "10.0.0.3", "port", 8080), null),
                service.createListener(id, listenerDetails("http", "bs", 80), null),
                service.updateLoadBalancer(id, Map.of("displayName", "renamed"), null),
                service.updateHealthChecker(id, "bs", Map.of("protocol", "TCP", "port", 8080), null),
                service.deleteListener(id, "http", null),
                service.deleteBackend(id, "bs", "10.0.0.3:8080", null),
                service.deleteBackendSet(id, "bs", null),
                service.deleteLoadBalancer(id, null));
        for (String workRequestId : workRequestIds) {
            assertEquals(id, service.getWorkRequest(workRequestId).get("loadBalancerId"));
        }
        assertEquals(workRequestIds.size() + 1, service.listWorkRequests(id).size());
    }

    @Test
    void flexibleWithoutShapeDetailsIsRejected() {
        Map<String, Object> details = createDetails();
        details.remove("shapeDetails");

        OciException e = assertThrows(OciException.class, () -> service.createLoadBalancer(details));
        assertEquals(400, e.getHttpStatus());
        assertEquals("InvalidParameter", e.getCode());
    }

    @Test
    void flexibleBandwidthOutsideItsBoundsIsRejected() {
        Map<String, Object> details = createDetails();
        details.put("shapeDetails", Map.of("minimumBandwidthInMbps", 5, "maximumBandwidthInMbps", 100));

        OciException e = assertThrows(OciException.class, () -> service.createLoadBalancer(details));
        assertEquals("InvalidParameter", e.getCode());
    }

    @Test
    void unknownSubnetIsARelatedResourceError() {
        Map<String, Object> details = createDetails();
        details.put("subnetIds", List.of("ocid1.subnet.oc1.iad.missing"));

        OciException e = assertThrows(OciException.class, () -> service.createLoadBalancer(details));
        assertEquals(400, e.getHttpStatus());
        assertEquals("RelatedResourceNotAuthorizedOrNotFound", e.getCode());
    }

    @Test
    void backendsAreNamedByAddressAndPort() {
        String id = createLoadBalancer();
        service.createBackendSet(id, backendSetDetails("bs"), null);

        service.createBackend(id, "bs", Map.of("ipAddress", "10.0.0.3", "port", 8080), null);

        StoredBackend backend = service.getBackend(id, "bs", "10.0.0.3:8080");
        Map<String, Object> wire = backend.toWire();
        assertEquals("10.0.0.3:8080", wire.get("name"));
        assertEquals(1, wire.get("weight"));
        assertEquals(false, wire.get("drain"));
        assertEquals(false, wire.get("backup"));
        assertEquals(false, wire.get("offline"));
    }

    @Test
    void aPortBeyondTheIntegerRangeIsRejectedNotWrapped() {
        String id = createLoadBalancer();
        service.createBackendSet(id, backendSetDetails("bs"), null);

        // 4294967376 is 2^32 + 80: a plain intValue() would save it as port 80.
        OciException e = assertThrows(OciException.class,
                () -> service.createBackend(id, "bs", Map.of("ipAddress", "10.0.0.3", "port", 4294967376L), null));
        assertEquals(400, e.getHttpStatus());
        assertEquals(List.of(), service.listBackends(id, "bs"));
        assertEquals(Integer.MAX_VALUE, LoadBalancerService.integer(Map.of("n", (long) Integer.MAX_VALUE), "n"));
        assertEquals(80, LoadBalancerService.integer(Map.of("n", 80.0), "n"));
        assertThrows(OciException.class, () -> LoadBalancerService.integer(Map.of("n", Integer.MAX_VALUE + 1L), "n"));
        assertThrows(OciException.class, () -> LoadBalancerService.integer(Map.of("n", 1.5), "n"));
    }

    @Test
    void aReadAndItsEtagComeFromTheSameVersion() {
        String id = createLoadBalancer();
        service.createBackendSet(id, backendSetDetails("bs"), null);

        LoadBalancerService.Versioned<Map<String, Object>> read = service.withEtag(id,
                () -> service.getBackendSet(id, "bs").toWire());

        assertEquals("bs", read.body().get("name"));
        assertEquals(service.getLoadBalancer(id).getEtag(), read.etag());
    }

    @Test
    void duplicateBackendIsAConflict() {
        String id = createLoadBalancer();
        service.createBackendSet(id, backendSetDetails("bs"), null);
        service.createBackend(id, "bs", Map.of("ipAddress", "10.0.0.3", "port", 8080), null);

        OciException e = assertThrows(OciException.class,
                () -> service.createBackend(id, "bs", Map.of("ipAddress", "10.0.0.3", "port", 8080), null));
        assertEquals(409, e.getHttpStatus());
    }

    @Test
    void healthCheckerOptionalFieldsGetDefaults() {
        Map<String, Object> checker = LoadBalancerService.healthChecker(Map.of("protocol", "HTTP"), "");

        assertEquals("HTTP", checker.get("protocol"));
        assertEquals("/", checker.get("urlPath"));
        assertEquals(0, checker.get("port"));
        assertEquals(200, checker.get("returnCode"));
        assertEquals(3, checker.get("retries"));
        assertEquals(3000, checker.get("timeoutInMillis"));
        assertEquals(10000, checker.get("intervalInMillis"));
        assertEquals(".*", checker.get("responseBodyRegex"));
    }

    @Test
    void healthCheckerNeedsHttpOrTcp() {
        OciException e = assertThrows(OciException.class,
                () -> LoadBalancerService.healthChecker(Map.of("protocol", "UDP"), ""));
        assertEquals("InvalidParameter", e.getCode());
    }

    @Test
    void listenerNeedsAnExistingBackendSet() {
        String id = createLoadBalancer();

        OciException e = assertThrows(OciException.class,
                () -> service.createListener(id, listenerDetails("http", "missing", 80), null));
        assertEquals(400, e.getHttpStatus());
    }

    @Test
    void backendSetInUseByAListenerCannotBeDeleted() {
        String id = createLoadBalancer();
        service.createBackendSet(id, backendSetDetails("bs"), null);
        service.createListener(id, listenerDetails("http", "bs", 80), null);

        OciException e = assertThrows(OciException.class, () -> service.deleteBackendSet(id, "bs", null));
        assertEquals(409, e.getHttpStatus());
        assertNotNull(service.getBackendSet(id, "bs"));
    }

    @Test
    void twoListenersCannotShareAPort() {
        String id = createLoadBalancer();
        service.createBackendSet(id, backendSetDetails("bs"), null);
        service.createListener(id, listenerDetails("http", "bs", 80), null);

        OciException e = assertThrows(OciException.class,
                () -> service.createListener(id, listenerDetails("other", "bs", 80), null));
        assertEquals(409, e.getHttpStatus());
    }

    @Test
    void badPolicyOrProtocolIsRejected() {
        String id = createLoadBalancer();
        Map<String, Object> badPolicy = backendSetDetails("bs");
        badPolicy.put("policy", "RANDOM");
        assertEquals("InvalidParameter", assertThrows(OciException.class,
                () -> service.createBackendSet(id, badPolicy, null)).getCode());

        service.createBackendSet(id, backendSetDetails("bs"), null);
        Map<String, Object> badProtocol = listenerDetails("http", "bs", 80);
        badProtocol.put("protocol", "UDP");
        assertEquals("InvalidParameter", assertThrows(OciException.class,
                () -> service.createListener(id, badProtocol, null)).getCode());
    }

    @Test
    void embeddedBackendSetsAndListenersAreCreatedWithTheLoadBalancer() {
        Map<String, Object> details = createDetails();
        details.put("backendSets", Map.of("bs", Map.of("policy", "LEAST_CONNECTIONS",
                "healthChecker", Map.of("protocol", "TCP"),
                "backends", List.of(Map.of("ipAddress", "10.0.0.4", "port", 80)))));
        details.put("listeners", Map.of("tcp", Map.of("defaultBackendSetName", "bs", "port", 443,
                "protocol", "TCP")));
        String workRequestId = service.createLoadBalancer(details);
        String id = (String) service.getWorkRequest(workRequestId).get("loadBalancerId");

        Map<String, Object> wire = service.getLoadBalancer(id).toWire();
        assertTrue(((Map<?, ?>) wire.get("listeners")).containsKey("tcp"));
        assertEquals("10.0.0.4:80", service.listBackends(id, "bs").getFirst().name());
    }

    @Test
    void unemulatedEmbeddedResourcesAreNotImplemented() {
        Map<String, Object> details = createDetails();
        details.put("certificates", Map.of("cert", Map.of("certificateName", "cert")));

        OciException e = assertThrows(OciException.class, () -> service.createLoadBalancer(details));
        assertEquals(501, e.getHttpStatus());
        assertEquals("MethodNotImplemented", e.getCode());
    }

    @Test
    void ifMatchMismatchIsRejected() {
        String id = createLoadBalancer();

        OciException e = assertThrows(OciException.class,
                () -> service.updateLoadBalancer(id, Map.of("displayName", "x"), "stale"));
        assertEquals(412, e.getHttpStatus());
    }

    @Test
    void deleteProtectionBlocksDelete() {
        Map<String, Object> details = createDetails();
        details.put("isDeleteProtectionEnabled", true);
        String id = (String) service.getWorkRequest(service.createLoadBalancer(details)).get("loadBalancerId");

        assertEquals(409, assertThrows(OciException.class, () -> service.deleteLoadBalancer(id, null)).getHttpStatus());
    }

    @Test
    void deletedLoadBalancerReadsDeletedAndItsSubResourcesAreGone() {
        String id = createLoadBalancer();
        service.createBackendSet(id, backendSetDetails("bs"), null);
        service.deleteLoadBalancer(id, null);

        assertEquals("DELETED", service.getLoadBalancer(id).getLifecycleState());
        assertEquals(404, assertThrows(OciException.class, () -> service.getBackendSet(id, "bs")).getHttpStatus());
        assertEquals(List.of(), service.resourcesIn(TENANCY, COMPARTMENT));
    }

    @Test
    void subnetsAndNsgsInUseAreReported() {
        Map<String, Object> details = createDetails();
        details.put("networkSecurityGroupIds", List.of(NSG));
        String id = (String) service.getWorkRequest(service.createLoadBalancer(details)).get("loadBalancerId");

        assertEquals(List.of("load balancer " + id), service.resourcesUsing(SUBNET));
        assertEquals(List.of("load balancer " + id), service.resourcesUsing(NSG));
        service.updateNetworkSecurityGroups(id, Map.of("networkSecurityGroupIds", List.of()), null);
        assertEquals(List.of(), service.resourcesUsing(NSG));
    }

    @Test
    void updateShapeToAFixedShapeDropsShapeDetails() {
        String id = createLoadBalancer();

        service.updateShape(id, Map.of("shapeName", "100Mbps"), null);

        StoredLoadBalancer lb = service.getLoadBalancer(id);
        assertEquals("100Mbps", lb.getShapeName());
        assertNull(lb.getShapeDetails());
    }

    @Test
    void healthIsUnknownWithoutADataPlane() {
        String id = createLoadBalancer();
        service.createBackendSet(id, backendSetDetails("bs"), null);

        Map<String, Object> health = service.loadBalancerHealth(id);
        assertEquals("UNKNOWN", health.get("status"));
        assertEquals(List.of("bs"), health.get("unknownStateBackendSetNames"));
        assertEquals(1, health.get("totalBackendSetCount"));
    }

    // ── Session persistence ────────────────────────────────────────────────────

    private OciException refusedBackendSet(String field, Map<String, Object> configuration) {
        String lbId = createLoadBalancer();
        Map<String, Object> details = backendSetDetails("sticky");
        details.put(field, configuration);
        return assertThrows(OciException.class, () -> service.createBackendSet(lbId, details, null));
    }

    @Test
    void sessionPersistenceConfigurationsAreValidated() {
        String lbId = createLoadBalancer();
        Map<String, Object> both = backendSetDetails("sticky");
        both.put("sessionPersistenceConfiguration", Map.of("cookieName", "*"));
        both.put("lbCookieSessionPersistenceConfiguration", Map.of());
        assertEquals(400, assertThrows(OciException.class,
                () -> service.createBackendSet(lbId, both, null)).getHttpStatus());

        String own = "lbCookieSessionPersistenceConfiguration";
        assertEquals("InvalidParameter", refusedBackendSet(own, Map.of("maxAgeInSeconds", 0)).getCode());
        assertEquals("InvalidParameter", refusedBackendSet(own, Map.of("path", "/\r\nX-Evil: 1")).getCode());
        assertEquals("InvalidParameter", refusedBackendSet(own, Map.of("domain", "a.com; Secure")).getCode());
        assertEquals("InvalidParameter", refusedBackendSet(own, Map.of("cookieName", "a b")).getCode());
        assertEquals("InvalidParameter", refusedBackendSet("sessionPersistenceConfiguration",
                Map.of("cookieName", "a=b")).getCode());
    }

    @Test
    void anHttpListenerCannotUseABackendSetWithASecureCookie() {
        String lbId = createLoadBalancer();
        Map<String, Object> secure = backendSetDetails("sticky");
        secure.put("lbCookieSessionPersistenceConfiguration", Map.of("isSecure", true));
        service.createBackendSet(lbId, secure, null);
        Map<String, Object> listener = Map.of("name", "http", "defaultBackendSetName", "sticky", "port", 80,
                "protocol", "HTTP");
        assertEquals("InvalidParameter", assertThrows(OciException.class,
                () -> service.createListener(lbId, listener, null)).getCode());

        service.updateBackendSet(lbId, "sticky", backendSetDetails("sticky"), null);
        service.createListener(lbId, listener, null);
        assertEquals("InvalidParameter", assertThrows(OciException.class,
                () -> service.updateBackendSet(lbId, "sticky", secure, null)).getCode());
    }

    @Test
    void aBackupBackendIsRefusedWithIpHashOnly() {
        String id = createLoadBalancer();
        Map<String, Object> backup = Map.of("ipAddress", "10.0.0.9", "port", 80, "backup", true);
        Map<String, Object> plain = Map.of("ipAddress", "10.0.0.8", "port", 80);
        Map<String, Object> hashed = new HashMap<>(backendSetDetails("hashed"));
        hashed.put("policy", "IP_HASH");
        hashed.put("backends", List.of(plain));
        service.createBackendSet(id, hashed, null);
        Map<String, Object> robin = new HashMap<>(backendSetDetails("robin"));
        robin.put("policy", "ROUND_ROBIN");
        robin.put("backends", List.of(backup));
        service.createBackendSet(id, robin, null);
        assertTrue(service.getBackend(id, "robin", "10.0.0.9:80").isBackup());

        Map<String, Object> both = new HashMap<>(hashed);
        both.put("name", "both");
        both.put("backends", List.of(plain, backup));
        Map<String, Object> embedded = createDetails();
        embedded.put("backendSets", Map.of("both", both));
        List<Executable> refused = List.of(
                () -> service.createLoadBalancer(embedded),
                () -> service.createBackendSet(id, both, null),
                () -> service.updateBackendSet(id, "robin", both, null),
                () -> service.createBackend(id, "hashed", backup, null),
                () -> service.updateBackend(id, "hashed", "10.0.0.8:80", Map.of("backup", true), null));
        for (Executable change : refused) {
            OciException e = assertThrows(OciException.class, change);
            assertEquals(400, e.getHttpStatus());
            assertEquals("InvalidParameter", e.getCode());
        }
        assertFalse(service.getBackend(id, "hashed", "10.0.0.8:80").isBackup());
        assertEquals("ROUND_ROBIN", service.getBackendSet(id, "robin").getPolicy());
    }
}
