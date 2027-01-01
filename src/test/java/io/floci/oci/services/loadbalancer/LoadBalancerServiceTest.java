package io.floci.oci.services.loadbalancer;

import io.floci.core.storage.InMemoryStorage;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.NetworkReferences;
import io.floci.oci.core.common.OciContext;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.tls.CertificateGenerator.GeneratedCertificate;
import io.floci.oci.core.workrequest.WorkRequestService;
import io.floci.oci.services.loadbalancer.model.StoredBackend;
import io.floci.oci.services.loadbalancer.model.StoredCertificate;
import io.floci.oci.services.loadbalancer.model.StoredLoadBalancer;
import io.floci.oci.testing.MutableClock;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.time.Instant;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.IntStream;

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

    private static GeneratedCertificate authority;
    private static GeneratedCertificate server;

    private LoadBalancerService service;
    private WorkRequestService workRequests;

    @BeforeAll
    static void issueCertificates() {
        authority = LoadBalancerTestCertificates.authority("lb-ca");
        server = LoadBalancerTestCertificates.issue("lb-server", authority);
    }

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
        details.put("hostnames", Map.of("web", Map.of("name", "web", "hostname", "www.example.com")));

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

    /** A load balancer with backend set {@code bs} and certificate {@code cert}, which has a CA certificate. */
    private String createLoadBalancerWithCertificate() {
        String id = createLoadBalancer();
        service.createBackendSet(id, backendSetDetails("bs"), null);
        service.createCertificate(id, LoadBalancerTestCertificates.bundle("cert", server,
                authority.certificatePem()), null);
        return id;
    }

    private static Map<String, Object> sslListener(Map<String, Object> ssl) {
        Map<String, Object> details = listenerDetails("https", "bs", 443);
        details.put("sslConfiguration", ssl);
        return details;
    }

    private Map<String, Object> sslConfiguration(String id) {
        return service.getLoadBalancer(id).getListeners().get("https").getSslConfiguration();
    }

    private void assertRefused(int status, String code, Executable change) {
        OciException e = assertThrows(OciException.class, change);
        assertEquals(code, e.getCode(), e.getMessage());
        assertEquals(status, e.getHttpStatus());
    }

    @Test
    void certificatesNeverReadBackTheirPrivateKey() {
        String id = createLoadBalancerWithCertificate();

        StoredCertificate certificate = service.listCertificates(id).getFirst();
        assertEquals(Map.of("certificateName", "cert", "publicCertificate", server.certificatePem(),
                "caCertificate", authority.certificatePem()), certificate.toWire());
        assertEquals(Map.of("cert", certificate.toWire()), service.getLoadBalancer(id).toWire().get("certificates"));
    }

    /** The acceptance test of the OCI Terraform provider creates a certificate that has only a name. */
    @Test
    void aCertificateNeedsOnlyAName() {
        String id = createLoadBalancer();

        service.createCertificate(id, Map.of("certificateName", "only_a-name1"), null);

        assertEquals("only_a-name1", service.listCertificates(id).getFirst().getCertificateName());
        assertRefused(400, "MissingParameter", () -> service.createCertificate(id, Map.of(), null));
        assertRefused(400, "InvalidParameter",
                () -> service.createCertificate(id, Map.of("certificateName", "with space"), null));
        assertRefused(409, "Conflict",
                () -> service.createCertificate(id, Map.of("certificateName", "only_a-name1"), null));
    }

    @Test
    void aCertificateThatCannotBeUsedIsRefused() {
        String id = createLoadBalancer();
        Map<String, Object> otherKey = LoadBalancerTestCertificates.bundle("cert", server, null);
        otherKey.put("privateKey", LoadBalancerTestCertificates.issue("other", authority).privateKeyPem());
        Map<String, Object> badCertificate = LoadBalancerTestCertificates.bundle("cert", server, null);
        badCertificate.put("publicCertificate", "not a certificate");
        Map<String, Object> badCa = LoadBalancerTestCertificates.bundle("cert", server, "not a certificate");
        Map<String, Object> wrongPassphrase = LoadBalancerTestCertificates.bundle("cert", server, null);
        wrongPassphrase.put("privateKey", LoadBalancerTestCertificates.encrypted(server, "right"));
        wrongPassphrase.put("passphrase", "wrong");

        for (Map<String, Object> details : List.of(otherKey, badCertificate, badCa, wrongPassphrase)) {
            assertRefused(400, "InvalidParameter", () -> service.createCertificate(id, details, null));
        }
        assertEquals(List.of(), service.listCertificates(id));

        wrongPassphrase.put("passphrase", "right");
        service.createCertificate(id, wrongPassphrase, null);
        assertTrue(service.listCertificates(id).getFirst().getPrivateKey().startsWith("-----BEGIN PRIVATE KEY-----"));
    }

    @Test
    void aCertificateInUseCannotBeDeleted() {
        String id = createLoadBalancerWithCertificate();
        service.createListener(id, sslListener(Map.of("certificateName", "cert")), null);

        assertRefused(409, "Conflict", () -> service.deleteCertificate(id, "cert", null));
        assertEquals(1, service.listCertificates(id).size());

        service.updateListener(id, "https", listenerDetails("https", "bs", 80), null);
        assertNull(sslConfiguration(id), "an update without sslConfiguration turns SSL off");
        String workRequestId = service.deleteCertificate(id, "cert", null);
        assertEquals("DeleteCertificate", service.getWorkRequest(workRequestId).get("type"));
        assertEquals(List.of(), service.listCertificates(id));
        assertRefused(404, "NotAuthorizedOrNotFound", () -> service.deleteCertificate(id, "cert", null));
    }

    @Test
    void anSslConfigurationReadsBackWithItsDefaults() {
        String id = createLoadBalancerWithCertificate();

        service.createListener(id, sslListener(Map.of("certificateName", "cert")), null);
        assertEquals(Map.of("certificateName", "cert", "protocols", List.of("TLSv1.2"),
                "cipherSuiteName", "oci-default-ssl-cipher-suite-v1", "verifyPeerCertificate", false,
                "verifyDepth", 5), sslConfiguration(id));

        Map<String, Object> full = Map.of("certificateName", "cert", "protocols", List.of("TLSv1.3", "TLSv1.2"),
                "cipherSuiteName", "oci-tls-12-13-ssl-cipher-suite-v3", "verifyPeerCertificate", true,
                "verifyDepth", 2, "serverOrderPreference", "ENABLED", "hasSessionResumption", true);
        service.updateListener(id, "https", sslListener(full), null);
        assertEquals(full, sslConfiguration(id));
    }

    @Test
    void anSslConfigurationThatCannotBeServedIsRefused() {
        String id = createLoadBalancerWithCertificate();
        service.createCertificate(id, Map.of("certificateName", "public", "publicCertificate",
                server.certificatePem()), null);
        service.createCertificate(id, LoadBalancerTestCertificates.bundle("no-ca", server, null), null);

        assertRefused(400, "MissingParameter", () -> service.createListener(id, sslListener(Map.of()), null));
        List<Map<String, Object>> invalid = List.of(
                Map.of("certificateName", "missing"),
                Map.of("certificateName", "public"),
                Map.of("certificateName", "no-ca", "verifyPeerCertificate", true),
                Map.of("certificateName", "cert", "protocols", List.of("SSLv3")),
                Map.of("certificateName", "cert", "protocols", "TLSv1.2"),
                Map.of("certificateName", "cert", "cipherSuiteName", "oci-customized-ssl-cipher-suite"),
                Map.of("certificateName", "cert", "serverOrderPreference", "SOMETIMES"),
                Map.of("certificateName", "cert", "verifyDepth", -1),
                Map.of("certificateName", "cert", "protocols", List.of("TLSv1.3"),
                        "cipherSuiteName", "oci-wider-compatible-ssl-cipher-suite-v1"));
        for (Map<String, Object> ssl : invalid) {
            assertRefused(400, "InvalidParameter", () -> service.createListener(id, sslListener(ssl), null));
        }
        for (String field : List.of("certificateIds", "trustedCertificateAuthorityIds")) {
            assertRefused(501, "MethodNotImplemented", () -> service.createListener(id, sslListener(
                    Map.of("certificateName", "cert", field, List.of("ocid1.certificate.oc1.iad.x"))), null));
        }
        assertEquals(Map.of(), service.getLoadBalancer(id).getListeners());
    }

    @Test
    void certificatesAreCreatedWithTheLoadBalancerThatUsesThem() {
        Map<String, Object> details = createDetails();
        details.put("certificates", Map.of("cert", LoadBalancerTestCertificates.bundle("cert", server, null)));
        details.put("backendSets", Map.of("bs", backendSetDetails("bs")));
        details.put("listeners", Map.of("https", sslListener(Map.of("certificateName", "cert"))));

        String id = (String) service.getWorkRequest(service.createLoadBalancer(details)).get("loadBalancerId");

        assertEquals("cert", sslConfiguration(id).get("certificateName"));
        assertEquals(1, service.listCertificates(id).size());
    }

    @Test
    void anHttpListenerWithSslTakesASecureCookie() {
        String id = createLoadBalancerWithCertificate();
        Map<String, Object> secure = backendSetDetails("bs");
        secure.put("lbCookieSessionPersistenceConfiguration", Map.of("isSecure", true));
        service.updateBackendSet(id, "bs", secure, null);

        service.createListener(id, sslListener(Map.of("certificateName", "cert")), null);

        service.updateBackendSet(id, "bs", secure, null);
        assertRefused(400, "InvalidParameter",
                () -> service.updateListener(id, "https", listenerDetails("https", "bs", 80), null));
    }

    @Test
    void sslToABackendSetIsNotImplemented() {
        String id = createLoadBalancerWithCertificate();
        Map<String, Object> details = backendSetDetails("ssl");
        details.put("sslConfiguration", Map.of("certificateName", "cert"));

        assertRefused(501, "MethodNotImplemented", () -> service.createBackendSet(id, details, null));
    }

    // ── Rule sets ──────────────────────────────────────────────────────────────

    private static Map<String, Object> ruleSet(String name, Object... rules) {
        return Map.of("name", name, "items", List.of(rules));
    }

    private static Map<String, Object> addHeader(String header) {
        return Map.of("action", "ADD_HTTP_REQUEST_HEADER", "header", header, "value", "x");
    }

    private static Map<String, Object> redirect(String path) {
        return Map.of("action", "REDIRECT", "redirectUri", Map.of("protocol", "HTTPS"), "conditions",
                List.of(Map.of("attributeName", "PATH", "attributeValue", path, "operator", "EXACT_MATCH")));
    }

    private static Map<String, Object> methods(String... methods) {
        return Map.of("action", "CONTROL_ACCESS_USING_HTTP_METHODS", "allowedMethods", List.of(methods));
    }

    private static Map<String, Object> withRuleSets(String protocol, String... names) {
        return Map.of("name", "l", "defaultBackendSetName", "bs", "port", 80, "protocol", protocol,
                "ruleSetNames", List.of(names));
    }

    @Test
    void aRuleSetComesWithTheLoadBalancerThatUsesIt() {
        Map<String, Object> details = createDetails();
        details.put("backendSets", Map.of("bs", backendSetDetails("bs")));
        details.put("ruleSets", Map.of("rs", Map.of("items", List.of(methods("GET")))));
        details.put("listeners", Map.of("l", withRuleSets("HTTP", "rs")));

        String id = (String) service.getWorkRequest(service.createLoadBalancer(details)).get("loadBalancerId");

        assertEquals(List.of(Map.of("ruleSetName", "rs", "rule", Map.of("action", "CONTROL_ACCESS_USING_HTTP_METHODS",
                "allowedMethods", List.of("GET"), "statusCode", 405))), service.listListenerRules(id, "l"));
    }

    @Test
    void aListenerHasToFitItsRuleSets() {
        String id = createLoadBalancer();
        service.createBackendSet(id, backendSetDetails("bs"), null);
        service.createRuleSet(id, ruleSet("get", methods("GET"), redirect("/a")), null);
        service.createRuleSet(id, ruleSet("post", methods("POST")), null);
        service.createRuleSet(id, ruleSet("path", redirect("/a")), null);

        assertRefused(400, "InvalidParameter", () -> service.createListener(id, withRuleSets("HTTP", "none"), null));
        assertRefused(400, "InvalidParameter", () -> service.createListener(id, withRuleSets("TCP", "get"), null));
        assertRefused(400, "InvalidParameter",
                () -> service.createListener(id, withRuleSets("HTTP", "get", "get"), null));
        assertRefused(400, "InvalidParameter",
                () -> service.createListener(id, withRuleSets("HTTP", "get", "post"), null));
        assertRefused(400, "InvalidParameter",
                () -> service.createListener(id, withRuleSets("HTTP", "get", "path"), null));

        service.updateRuleSet(id, "path", Map.of("items", List.of(redirect("/b"))), null);
        service.createListener(id, withRuleSets("HTTP", "get", "path"), null);
        assertRefused(400, "InvalidParameter",
                () -> service.updateRuleSet(id, "path", Map.of("items", List.of(redirect("/a"))), null));
        assertEquals(List.of("get", "path"), service.getLoadBalancer(id).getListeners().get("l").getRuleSetNames());
    }

    @Test
    void aRuleSetHasUpTo20RulesAndALoadBalancer50() {
        String id = createLoadBalancer();
        Object[] twenty = IntStream.range(0, 20).mapToObj(i -> addHeader("h" + i)).toArray();
        assertRefused(400, "LimitExceeded", () -> service.createRuleSet(id, Map.of("name", "a", "items",
                Collections.nCopies(21, addHeader("h"))), null));
        service.createRuleSet(id, ruleSet("a", twenty), null);
        service.createRuleSet(id, ruleSet("b", twenty), null);

        assertRefused(400, "LimitExceeded", () -> service.createRuleSet(id, ruleSet("c", twenty), null));
        assertRefused(409, "Conflict", () -> service.createRuleSet(id, ruleSet("a"), null));
        assertEquals(2, service.listRuleSets(id).size());
    }

    @Test
    void invalidRulesAreRefused() {
        String id = createLoadBalancer();
        Map<String, Object> ip = Map.of("attributeName", "SOURCE_IP_ADDRESS", "attributeValue", "10.0.0.0/8");
        Map<String, Object> path = Map.of("attributeName", "PATH", "attributeValue", "/", "operator", "EXACT_MATCH");
        List<Map<String, Object>> invalid = List.of(
                Map.of("action", "DENY"),
                Map.of("action", "ADD_HTTP_REQUEST_HEADER", "header", "a b", "value", "x"),
                Map.of("action", "ADD_HTTP_REQUEST_HEADER", "header", "a", "value", "$x"),
                Map.of("action", "ADD_HTTP_RESPONSE_HEADER", "header", "a", "value", "{host}"),
                Map.of("action", "ADD_HTTP_RESPONSE_HEADER", "header", "a", "value", "x\r\nb: y"),
                Map.of("action", "EXTEND_HTTP_REQUEST_HEADER_VALUE", "header", "a"),
                Map.of("action", "ALLOW", "conditions", List.of(ip, ip)),
                Map.of("action", "ALLOW", "conditions", List.of(path)),
                Map.of("action", "ALLOW", "conditions", List.of(Map.of("attributeName", "SOURCE_IP_ADDRESS",
                        "attributeValue", "10.0.0.1"))),
                Map.of("action", "ALLOW", "conditions", List.of(Map.of("attributeName", "SOURCE_IP_ADDRESS",
                        "attributeValue", "10.0.0.0/33"))),
                methods("GET", "FETCH"),
                Map.of("action", "REDIRECT", "conditions", List.of(ip), "redirectUri", Map.of()),
                Map.of("action", "REDIRECT", "conditions", List.of(path), "redirectUri", Map.of(), "responseCode", 200),
                Map.of("action", "REDIRECT", "conditions", List.of(path), "redirectUri", Map.of("host", "{HOST}")),
                Map.of("action", "REDIRECT", "conditions", List.of(path), "redirectUri", Map.of("path", "new")),
                Map.of("action", "REDIRECT", "conditions", List.of(path), "redirectUri", Map.of("query", "?a={b")),
                Map.of("action", "REDIRECT", "conditions", List.of(path), "redirectUri", Map.of("protocol", "ftp")),
                Map.of("action", "HTTP_HEADER", "httpLargeHeaderSizeInKB", 12),
                Map.of("action", "IP_BASED_MAX_CONNECTIONS"),
                Map.of("action", "IP_BASED_MAX_CONNECTIONS", "defaultMaxConnections", 0));
        for (Map<String, Object> rule : invalid) {
            assertRefused(400, "InvalidParameter", () -> service.createRuleSet(id, ruleSet("rs", rule), null));
        }
        for (String attribute : List.of("SOURCE_VCN_ID", "SOURCE_VCN_IP_ADDRESS")) {
            assertRefused(501, "MethodNotImplemented", () -> service.createRuleSet(id, ruleSet("rs", Map.of("action",
                    "ALLOW", "conditions", List.of(Map.of("attributeName", attribute, "attributeValue", "x")))), null));
        }
        assertRefused(400, "MissingParameter", () -> service.createRuleSet(id, Map.of("name", "rs"), null));
        assertEquals(List.of(), service.listRuleSets(id));
    }

    private static Map<String, Object> routingRule(String name, String condition, String backendSetName) {
        return Map.of("name", name, "condition", condition, "actions",
                List.of(Map.of("name", "FORWARD_TO_BACKENDSET", "backendSetName", backendSetName)));
    }

    private static Map<String, Object> pathRoute(String path, String matchType, String backendSetName) {
        return Map.of("path", path, "pathMatchType", Map.of("matchType", matchType),
                "backendSetName", backendSetName);
    }

    @Test
    void aListenerNamesItsRoutingPolicyAndPathRouteSetUntilAnUpdateLeavesThemOut() {
        Map<String, Object> details = createDetails();
        details.put("backendSets", Map.of("web", backendSetDetails("web"), "api", backendSetDetails("api"),
                "static", backendSetDetails("static")));
        details.put("pathRouteSets", Map.of("prs", Map.of("pathRoutes",
                List.of(pathRoute("/static", "PREFIX_MATCH", "static")))));
        details.put("listeners", Map.of("http", Map.of("defaultBackendSetName", "web", "port", 80, "protocol", "HTTP",
                "pathRouteSetName", "prs")));

        String id = (String) service.getWorkRequest(service.createLoadBalancer(details)).get("loadBalancerId");

        service.createRoutingPolicy(id, Map.of("name", "rp", "conditionLanguageVersion", "V1",
                "rules", List.of(routingRule("apiRule", "http.request.url.path sw '/api'", "api"))), null);
        Map<String, Object> routed = listenerDetails("http", "web", 80);
        routed.put("routingPolicyName", "rp");
        routed.put("pathRouteSetName", "prs");
        service.updateListener(id, "http", routed, null);

        Map<String, Object> wire = service.getLoadBalancer(id).toWire();
        @SuppressWarnings("unchecked")
        Map<String, Object> listenerWire = (Map<String, Object>) ((Map<String, Object>) wire.get("listeners"))
                .get("http");
        assertEquals("rp", listenerWire.get("routingPolicyName"));
        assertEquals("prs", listenerWire.get("pathRouteSetName"));
        assertTrue(((Map<?, ?>) wire.get("routingPolicies")).containsKey("rp"));
        assertTrue(((Map<?, ?>) wire.get("pathRouteSets")).containsKey("prs"));

        service.updateListener(id, "http", listenerDetails("http", "web", 80), null);
        Map<String, Object> updatedListenerWire = service.getLoadBalancer(id).getListeners().get("http").toWire();
        assertFalse(updatedListenerWire.containsKey("routingPolicyName"));
        assertFalse(updatedListenerWire.containsKey("pathRouteSetName"));
    }

    @Test
    void routingPolicyValidationAndConflictsAreEnforced() {
        String id = createLoadBalancer();
        service.createBackendSet(id, backendSetDetails("web"), null);
        service.createBackendSet(id, backendSetDetails("api"), null);

        assertRefused(400, "MissingParameter", () -> service.createRoutingPolicy(id,
                Map.of("name", "rp", "rules", List.of()), null));
        assertRefused(400, "InvalidParameter", () -> service.createRoutingPolicy(id,
                Map.of("name", "rp", "conditionLanguageVersion", "V2", "rules", List.of()), null));
        assertRefused(400, "InvalidParameter", () -> service.createRoutingPolicy(id,
                Map.of("name", "rp", "conditionLanguageVersion", "V1", "rules",
                        List.of(routingRule("r1", "http.request.url.path eq '/a'", "missing"))), null));
        assertRefused(400, "InvalidParameter", () -> service.createRoutingPolicy(id,
                Map.of("name", "rp", "conditionLanguageVersion", "V1", "rules",
                        List.of(routingRule("dup", "http.request.url.path eq '/a'", "api"),
                                routingRule("dup", "http.request.url.path eq '/b'", "api"))), null));
        assertRefused(400, "InvalidParameter", () -> service.createRoutingPolicy(id,
                Map.of("name", "rp", "conditionLanguageVersion", "V1", "rules",
                        List.of(Map.of("name", "r1", "condition", "http.request.url.path eq '/a'", "actions",
                                List.of(Map.of("name", "REDIRECT", "backendSetName", "api"))))), null));
        OciException badCond = assertThrows(OciException.class, () -> service.createRoutingPolicy(id,
                Map.of("name", "rp", "conditionLanguageVersion", "V1", "rules",
                        List.of(routingRule("r1", "http.request.headers['Host'] eq 'x'", "api"))), null));
        assertEquals("InvalidParameter", badCond.getCode());
        assertTrue(badCond.getMessage().contains("at position "), badCond.getMessage());

        service.createRoutingPolicy(id, Map.of("name", "rp", "conditionLanguageVersion", "V1",
                "rules", List.of(routingRule("r1", "http.request.url.path sw '/api'", "api"))), null);
        assertRefused(409, "Conflict", () -> service.createRoutingPolicy(id,
                Map.of("name", "rp", "conditionLanguageVersion", "V1", "rules", List.of()), null));
        assertRefused(409, "Conflict", () -> service.deleteBackendSet(id, "api", null));

        assertRefused(400, "InvalidParameter", () -> service.createListener(id,
                Map.of("name", "bad", "defaultBackendSetName", "web", "port", 80, "protocol", "HTTP",
                        "routingPolicyName", "unknown"), null));
        assertRefused(400, "InvalidParameter", () -> service.createListener(id,
                Map.of("name", "tcp", "defaultBackendSetName", "web", "port", 80, "protocol", "TCP",
                        "routingPolicyName", "rp"), null));

        service.createListener(id, Map.of("name", "http", "defaultBackendSetName", "web", "port", 80,
                "protocol", "HTTP", "routingPolicyName", "rp"), null);
        assertRefused(409, "Conflict", () -> service.deleteRoutingPolicy(id, "rp", null));

        service.updateRoutingPolicy(id, "rp", Map.of("rules",
                List.of(routingRule("r2", "http.request.url.path sw '/v2'", "web"))), null);
        service.deleteBackendSet(id, "api", null);
        service.updateListener(id, "http", listenerDetails("http", "web", 80), null);
        service.deleteRoutingPolicy(id, "rp", null);
        assertRefused(404, "NotAuthorizedOrNotFound", () -> service.getRoutingPolicy(id, "rp"));
    }

    @Test
    void pathRouteSetValidationAndConflictsAreEnforced() {
        String id = createLoadBalancer();
        service.createBackendSet(id, backendSetDetails("web"), null);
        service.createBackendSet(id, backendSetDetails("static"), null);

        assertRefused(400, "InvalidParameter", () -> service.createPathRouteSet(id,
                Map.of("name", "prs", "pathRoutes", List.of(pathRoute("/a*", "PREFIX_MATCH", "static"))), null));
        assertRefused(400, "InvalidParameter", () -> service.createPathRouteSet(id,
                Map.of("name", "prs", "pathRoutes", List.of(pathRoute("/a", "PREFIX_MATCH", "missing"))), null));
        assertRefused(400, "LimitExceeded", () -> service.createPathRouteSet(id,
                Map.of("name", "prs", "pathRoutes",
                        Collections.nCopies(21, pathRoute("/a", "PREFIX_MATCH", "static"))), null));

        service.createPathRouteSet(id, Map.of("name", "prs", "pathRoutes",
                List.of(pathRoute("/static", "PREFIX_MATCH", "static"))), null);
        assertRefused(409, "Conflict", () -> service.createPathRouteSet(id,
                Map.of("name", "prs", "pathRoutes", List.of()), null));
        assertRefused(409, "Conflict", () -> service.deleteBackendSet(id, "static", null));

        assertRefused(400, "InvalidParameter", () -> service.createListener(id,
                Map.of("name", "bad", "defaultBackendSetName", "web", "port", 80, "protocol", "HTTP",
                        "pathRouteSetName", "unknown"), null));
        assertRefused(400, "InvalidParameter", () -> service.createListener(id,
                Map.of("name", "tcp", "defaultBackendSetName", "web", "port", 80, "protocol", "TCP",
                        "pathRouteSetName", "prs"), null));

        service.createListener(id, Map.of("name", "http", "defaultBackendSetName", "web", "port", 80,
                "protocol", "HTTP", "pathRouteSetName", "prs"), null);
        assertRefused(409, "Conflict", () -> service.deletePathRouteSet(id, "prs", null));

        service.updatePathRouteSet(id, "prs", Map.of("pathRoutes", List.of()), null);
        service.deleteBackendSet(id, "static", null);
        service.updateListener(id, "http", listenerDetails("http", "web", 80), null);
        service.deletePathRouteSet(id, "prs", null);
        assertRefused(404, "NotAuthorizedOrNotFound", () -> service.getPathRouteSet(id, "prs"));
    }

    @Test
    void healthRollUpTreatsBackendSetsUsedThroughPolicyOrPathRouteSetAsUsed() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        lenient().when(config.defaultTenancyId()).thenReturn(TENANCY);
        lenient().when(config.defaultRealm()).thenReturn("oc1");
        lenient().when(config.defaultRegion()).thenReturn("us-ashburn-1");
        lenient().when(config.hostname()).thenReturn(Optional.empty());
        lenient().when(config.services().loadbalancer().mock()).thenReturn(false);
        LoadBalancerDataPlane dataPlane = mock(LoadBalancerDataPlane.class);
        LoadBalancerHealthChecker checker = mock(LoadBalancerHealthChecker.class);
        LoadBalancerService liveService = new LoadBalancerService(new InMemoryStorage<>(), config, null,
                new WorkRequestService(new InMemoryStorage<>(), config), OciContext.fromConfig(config), ONE_SUBNET,
                dataPlane, checker, new MutableClock());

        String id = (String) liveService.getWorkRequest(liveService.createLoadBalancer(createDetails()))
                .get("loadBalancerId");
        for (String name : List.of("web", "api", "static", "unused")) {
            Map<String, Object> set = backendSetDetails(name);
            set.put("backends", List.of(Map.of("ipAddress", "10.0.0.1", "port", 8080)));
            liveService.createBackendSet(id, set, null);
            lenient().when(checker.health(id, name, "10.0.0.1:8080")).thenReturn(Optional.of(
                    new LoadBalancerHealthChecker.BackendHealth("OK", "OK", Instant.EPOCH)));
        }
        liveService.createRoutingPolicy(id, Map.of("name", "rp", "conditionLanguageVersion", "V1",
                "rules", List.of(routingRule("r1", "http.request.url.path sw '/api'", "api"))), null);
        liveService.createPathRouteSet(id, Map.of("name", "prs", "pathRoutes",
                List.of(pathRoute("/static", "PREFIX_MATCH", "static"))), null);
        liveService.createRoutingPolicy(id, Map.of("name", "unattached", "conditionLanguageVersion", "V1",
                "rules", List.of(routingRule("r1", "http.request.url.path sw '/unused'", "unused"))), null);
        liveService.createListener(id, Map.of("name", "http", "defaultBackendSetName", "web", "port", 80,
                "protocol", "HTTP", "routingPolicyName", "rp", "pathRouteSetName", "prs"), null);

        assertEquals("OK", liveService.backendSetHealth(id, "web").get("status"));
        assertEquals("OK", liveService.backendSetHealth(id, "api").get("status"));
        assertEquals("OK", liveService.backendSetHealth(id, "static").get("status"));
        assertEquals("UNKNOWN", liveService.backendSetHealth(id, "unused").get("status"));
    }
}
