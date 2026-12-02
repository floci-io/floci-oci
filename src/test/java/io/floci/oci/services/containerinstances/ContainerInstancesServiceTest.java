package io.floci.oci.services.containerinstances;

import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.NetworkReferences;
import io.floci.oci.core.common.OciContext;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.storage.InMemoryStorage;
import io.floci.oci.core.storage.TenancyAwareStorageBackend;
import io.floci.oci.core.workrequest.StoredWorkRequest;
import io.floci.oci.core.workrequest.WorkRequestService;
import io.floci.oci.services.containerinstances.model.StoredContainer;
import io.floci.oci.services.containerinstances.model.StoredContainerInstance;
import io.floci.oci.testing.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class ContainerInstancesServiceTest {

    private static final String TENANCY = "ocid1.tenancy.oc1..unittesttenancy";
    private static final String COMPARTMENT = "ocid1.compartment.oc1..unittestcompartment";
    private static final String AD = "Floc:US-ASHBURN-AD-1";
    private static final String SUBNET = "ocid1.subnet.oc1.iad.unittestsubnet";
    private static final String VNIC = "ocid1.vnic.oc1.iad.unittestvnic";

    private EmulatorConfig config;
    private WorkRequestService workRequests;
    private NetworkReferences network;
    private ContainerInstanceManager manager;
    private InMemoryStorage<String, StoredContainerInstance> instances;
    private InMemoryStorage<String, StoredContainer> containers;
    private ContainerInstancesService mock;
    private ContainerInstancesService real;
    private MutableClock clock;

    @BeforeEach
    void setUp() {
        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        lenient().when(config.defaultTenancyId()).thenReturn(TENANCY);
        lenient().when(config.defaultRealm()).thenReturn("oc1");
        lenient().when(config.defaultRegion()).thenReturn("us-ashburn-1");
        lenient().when(config.hostname()).thenReturn(Optional.empty());
        lenient().when(config.services().containerinstances().mock()).thenReturn(false);
        workRequests = new WorkRequestService(new InMemoryStorage<>(), config);
        network = mock(NetworkReferences.class);
        lenient().when(network.attachVnic(any())).thenReturn(VNIC);
        manager = mock(ContainerInstanceManager.class);
        lenient().when(manager.containerName(any())).thenAnswer(call ->
                "floci-oci-ci-" + ((StoredContainer) call.getArgument(0)).getId());
        lenient().when(manager.startPod(any(), anyList(), any())).thenReturn("172.18.0.9");
        instances = new InMemoryStorage<>();
        containers = new InMemoryStorage<>();
        clock = new MutableClock();
        mock = service(null);
        real = service(manager);
    }

    private ContainerInstancesService service(ContainerInstanceManager withManager) {
        return new ContainerInstancesService(instances, containers, config, null, workRequests, withManager,
                OciContext.fromConfig(config), network, UnaryOperator.identity(), ad -> ad.equalsIgnoreCase(AD), null,
                (tenancy, region, task) -> task.run(), clock, Runnable::run);
    }

    private static Map<String, Object> details() {
        Map<String, Object> details = new HashMap<>();
        details.put("compartmentId", COMPARTMENT);
        details.put("availabilityDomain", AD);
        details.put("displayName", "web");
        details.put("shape", "CI.Standard.E4.Flex");
        details.put("shapeConfig", Map.of("ocpus", 1));
        details.put("containers", List.of(Map.of("imageUrl", "busybox:1.36",
                "command", List.of("httpd", "-f"), "environmentVariables", Map.of("MODE", "test"))));
        details.put("vnics", List.of(Map.of("subnetId", SUBNET)));
        return details;
    }

    @Test
    void list_timeCreatedWithMixedFractionWidths_ordersByInstantNotText() {
        instances.put("later", seededInstance("later", "2026-01-01T00:00:00.001Z"));
        instances.put("earlier", seededInstance("earlier", "2026-01-01T00:00:00Z"));

        assertEquals(List.of("later", "earlier"), mock.list(COMPARTMENT, null, null, null, null, null).stream()
                .map(StoredContainerInstance::getId).toList());
        assertEquals(List.of("earlier", "later"), mock.list(COMPARTMENT, null, null, null, null, "ASC").stream()
                .map(StoredContainerInstance::getId).toList());
    }

    private static StoredContainerInstance seededInstance(String id, String timeCreated) {
        StoredContainerInstance instance = new StoredContainerInstance();
        instance.setId(id);
        instance.setCompartmentId(COMPARTMENT);
        instance.setDisplayName(id);
        instance.setAvailabilityDomain(AD);
        instance.setLifecycleState("ACTIVE");
        instance.setTimeCreated(timeCreated);
        return instance;
    }

    private StoredWorkRequest workRequest(String id) {
        return workRequests.get(ContainerInstancesService.WR_SERVICE, id);
    }

    @Test
    void mockModeCreatesAnActiveInstanceWithASucceededWorkRequest() {
        ContainerInstancesService.Created created = mock.create(details());

        StoredContainerInstance instance = created.instance();
        assertEquals("ACTIVE", instance.getLifecycleState());
        assertTrue(instance.getId().startsWith("ocid1.computecontainerinstance.oc1.iad."));
        assertEquals(List.of(VNIC), instance.getVnicIds());
        StoredContainer container = mock.containersOf(instance).get(0);
        assertEquals("ACTIVE", container.getLifecycleState());
        assertEquals("web-container-1", container.getDisplayName());
        assertEquals(List.of("httpd", "-f"), container.getAttributes().get("command"));

        StoredWorkRequest wr = workRequest(created.workRequestId());
        assertEquals("SUCCEEDED", wr.getStatus());
        assertEquals("CREATE_CONTAINER_INSTANCE", wr.getOperationType());
        assertEquals("containerInstance", wr.getResources().get(0).getEntityType());
        assertEquals("CREATED", wr.getResources().get(0).getActionType());
        assertEquals(instance.getId(), wr.getResources().get(0).getIdentifier());

        ArgumentCaptor<NetworkReferences.VnicRequest> vnic = ArgumentCaptor.forClass(NetworkReferences.VnicRequest.class);
        verify(network).attachVnic(vnic.capture());
        assertEquals(SUBNET, vnic.getValue().subnetId());
        assertEquals(instance.getId(), vnic.getValue().resourceId());
        assertTrue(vnic.getValue().allocatePrivateIp(), "mock mode takes an address from the subnet");
        verifyNoInteractions(manager);
    }

    @Test
    void theShapeConfigDefaultsTheMemoryAndAddsTheComputedFields() {
        Map<String, Object> shapeConfig = mock.create(details()).instance().getAttributes().entrySet().stream()
                .filter(e -> e.getKey().equals("shapeConfig")).findFirst().map(e -> asMap(e.getValue())).orElseThrow();
        assertEquals(1.0, shapeConfig.get("ocpus"));
        assertEquals(16.0, shapeConfig.get("memoryInGBs"));
        assertEquals(1.0, shapeConfig.get("networkingBandwidthInGbps"));
        assertNotNull(shapeConfig.get("processorDescription"));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return (Map<String, Object>) value;
    }

    @Test
    void createRejectsWhatOciRejects() {
        assertRejected("MissingParameter", d -> d.remove("containers"));
        assertRejected("MissingParameter", d -> d.remove("vnics"));
        assertRejected("InvalidParameter", d -> d.put("shape", "CI.Standard.X9.Flex"));
        assertRejected("InvalidParameter", d -> d.put("shape", "CI.Standard.E5.Flex"));
        assertRejected("InvalidParameter", d -> d.put("shapeConfig", Map.of("ocpus", 65)));
        assertRejected("InvalidParameter", d -> d.put("shapeConfig", Map.of("ocpus", 2, "memoryInGBs", 1)));
        assertRejected("InvalidParameter", d -> d.put("availabilityDomain", "Floc:US-ASHBURN-AD-9"));
        assertRejected("InvalidParameter", d -> d.put("containerRestartPolicy", "SOMETIMES"));
        assertRejected("InvalidParameter", d -> d.put("vnics", List.of(Map.of("subnetId", SUBNET),
                Map.of("subnetId", SUBNET))));
        assertRejected("MissingParameter", d -> d.put("volumes", List.of(Map.of("name", "fss",
                "volumeType", "OCI_FSS_FILE_SYSTEM"))));
        assertRejected("InvalidParameter", d -> d.put("containers", List.of(Map.of("imageUrl", "busybox",
                "volumeMounts", List.of(Map.of("volumeName", "missing", "mountPath", "/data"))))));
        assertRejected("InvalidParameter", d -> d.put("imagePullSecrets", List.of(Map.of("secretType", "OTHER",
                "registryEndpoint", "iad.ocir.io"))));
        assertEquals(0, instances.scan(k -> true).size(), "nothing is stored for a rejected create");
    }

    @Test
    void securityContextsAndDnsConfigAreValidatedAndReadBack() {
        assertRejected("InvalidParameter", d -> d.put("containers", List.of(Map.of("imageUrl", "busybox",
                "securityContext", Map.of("securityContextType", "LINUX", "runAsGroup", 10)))));
        assertRejected("InvalidParameter", d -> d.put("containers", List.of(Map.of("imageUrl", "busybox",
                "securityContext", Map.of("securityContextType", "LINUX", "runAsUser", -1)))));
        assertRejected("InvalidParameter", d -> d.put("containers", List.of(Map.of("imageUrl", "busybox",
                "securityContext", Map.of("securityContextType", "LINUX",
                        "capabilities", Map.of("addCapabilities", List.of("CAP_SYS_ADMIN")))))));
        assertRejected("InvalidParameter", d -> d.put("containers", List.of(Map.of("imageUrl", "busybox",
                "securityContext", Map.of("securityContextType", "LINUX", "isRootFileSystemReadonly", "yes")))));
        assertRejected("MissingParameter", d -> d.put("securityContext", Map.of("fsGroup", 10)));
        assertRejected("InvalidParameter", d -> d.put("securityContext", Map.of("securityContextType", "LINUX",
                "fsGroupChangePolicy", "SOMETIMES")));
        assertRejected("InvalidParameter", d -> d.put("dnsConfig", Map.of("nameservers", List.of("dns.example"))));
        assertRejected("InvalidParameter", d -> d.put("dnsConfig", Map.of("options", List.of("ndots: 2"))));

        Map<String, Object> d = details();
        d.put("securityContext", Map.of("securityContextType", "LINUX", "fsGroup", 3000,
                "fsGroupChangePolicy", "ON_ROOT_MISMATCH"));
        d.put("dnsConfig", Map.of("nameservers", List.of("10.0.0.2", "fd00::53"), "searches", List.of("corp.example"),
                "options", List.of("ndots:2", "edns0")));
        d.put("containers", List.of(Map.of("imageUrl", "busybox:1.36", "securityContext", Map.of(
                "securityContextType", "LINUX", "runAsUser", 1000, "runAsGroup", 2000,
                "isNonRootUserCheckEnabled", true, "isRootFileSystemReadonly", true,
                "capabilities", Map.of("dropCapabilities", List.of("ALL"),
                        "addCapabilities", List.of("CAP_NET_BIND_SERVICE"))))));
        StoredContainerInstance instance = mock.create(d).instance();

        assertEquals(Map.of("securityContextType", "LINUX", "fsGroup", 3000L, "fsGroupChangePolicy", "ON_ROOT_MISMATCH"),
                instance.getAttributes().get("securityContext"));
        assertEquals(Map.of("nameservers", List.of("10.0.0.2", "fd00::53"), "searches", List.of("corp.example"),
                "options", List.of("ndots:2", "edns0")), instance.getAttributes().get("dnsConfig"));
        assertEquals(Map.of("securityContextType", "LINUX", "runAsUser", 1000L, "runAsGroup", 2000L,
                        "isNonRootUserCheckEnabled", true, "isRootFileSystemReadonly", true,
                        "capabilities", Map.of("dropCapabilities", List.of("ALL"),
                                "addCapabilities", List.of("CAP_NET_BIND_SERVICE"))),
                mock.containersOf(instance).get(0).getAttributes().get("securityContext"));
    }

    private void assertRejected(String code, Consumer<Map<String, Object>> change) {
        Map<String, Object> d = details();
        change.accept(d);
        OciException e = assertThrows(OciException.class, () -> mock.create(d));
        assertEquals(code, e.getCode(), e.getMessage());
    }

    @Test
    void anUnknownSubnetIsRejectedBeforeAnythingIsStored() {
        doThrow(OciException.relatedResourceNotAuthorizedOrNotFound("subnet")).when(network).requireSubnet(SUBNET);
        OciException e = assertThrows(OciException.class, () -> mock.create(details()));
        assertEquals("RelatedResourceNotAuthorizedOrNotFound", e.getCode());
        assertEquals(0, instances.scan(k -> true).size());
        verify(network, never()).attachVnic(any());
    }

    @Test
    void volumesAndPullSecretsAreReadBackWithoutCredentials() {
        Map<String, Object> d = details();
        String data = Base64.getEncoder().encodeToString("hello".getBytes(StandardCharsets.UTF_8));
        d.put("volumes", List.of(Map.of("name", "scratch", "volumeType", "EMPTYDIR"),
                Map.of("name", "conf", "volumeType", "CONFIGFILE",
                        "configs", List.of(Map.of("fileName", "app.conf", "data", data)))));
        d.put("imagePullSecrets", List.of(Map.of("secretType", "BASIC", "registryEndpoint", "iad.ocir.io",
                "username", Base64.getEncoder().encodeToString("user".getBytes(StandardCharsets.UTF_8)),
                "password", Base64.getEncoder().encodeToString("secret".getBytes(StandardCharsets.UTF_8)))));
        StoredContainerInstance instance = mock.create(d).instance();

        List<Map<String, Object>> volumes = ContainerInstanceManager.mapList(instance.getAttributes().get("volumes"));
        assertEquals("EPHEMERAL_STORAGE", volumes.get(0).get("backingStore"));
        assertEquals("CONFIGFILE", volumes.get(1).get("volumeType"));
        assertEquals(List.of(Map.of("secretType", "BASIC", "registryEndpoint", "iad.ocir.io")),
                instance.getAttributes().get("imagePullSecrets"));
        assertEquals(List.of(new StoredContainerInstance.PullCredential("iad.ocir.io", "user", "secret")),
                instance.getPullCredentials());
    }

    @Test
    void realModeStartsThePodAndRecordsItsAddressOnTheVnic() {
        ContainerInstancesService.Created created = real.create(details());

        StoredContainerInstance instance = real.get(created.instance().getId());
        assertEquals("ACTIVE", instance.getLifecycleState());
        assertEquals("ACTIVE", real.containersOf(instance).get(0).getLifecycleState());
        assertEquals("SUCCEEDED", workRequest(created.workRequestId()).getStatus());
        verify(manager).startPod(any(), anyList(), any());
        verify(network).setVnicPrivateIp(VNIC, "172.18.0.9");
        ArgumentCaptor<NetworkReferences.VnicRequest> vnic = ArgumentCaptor.forClass(NetworkReferences.VnicRequest.class);
        verify(network).attachVnic(vnic.capture());
        assertFalse(vnic.getValue().allocatePrivateIp(), "real mode takes the pod's address");
    }

    @Test
    void aRequestedPrivateIpIsKeptInRealMode() {
        Map<String, Object> d = details();
        d.put("vnics", List.of(Map.of("subnetId", SUBNET, "privateIp", "10.0.0.20")));
        real.create(d);
        verify(network, never()).setVnicPrivateIp(any(), any());
    }

    @Test
    void aPodThatCannotStartFailsTheInstanceAndItsWorkRequest() {
        when(manager.startPod(any(), anyList(), any())).thenThrow(new IllegalStateException("pull failed: nope"));

        ContainerInstancesService.Created created = real.create(details());

        StoredContainerInstance instance = real.get(created.instance().getId());
        assertEquals("FAILED", instance.getLifecycleState());
        assertEquals("pull failed: nope", instance.getLifecycleDetails());
        StoredWorkRequest wr = workRequest(created.workRequestId());
        assertEquals("FAILED", wr.getStatus());
        assertEquals("InternalServerError", wr.getErrors().get(0).getCode());
    }

    @Test
    void stopStartAndDeleteGoThroughTheManager() {
        String id = real.create(details()).instance().getId();

        String stop = real.stop(id, null);
        assertEquals("INACTIVE", real.get(id).getLifecycleState());
        assertEquals("SUCCEEDED", workRequest(stop).getStatus());
        verify(manager).stopPod(any(), anyList());

        when(manager.restartPod(any(), anyList(), any())).thenReturn("172.18.0.10");
        real.start(id, null);
        assertEquals("ACTIVE", real.get(id).getLifecycleState());
        verify(network).setVnicPrivateIp(VNIC, "172.18.0.10");

        String delete = real.delete(id, null);
        assertEquals("DELETED", real.get(id).getLifecycleState());
        assertEquals("DELETED", real.containersOf(real.get(id)).get(0).getLifecycleState());
        assertEquals("SUCCEEDED", workRequest(delete).getStatus());
        assertEquals("DELETED", workRequest(delete).getResources().get(0).getActionType());
        verify(manager).removePod(any(), anyList());
        verify(network).detachVnic(VNIC);
    }

    @Test
    void actionsInTheWrongStateAreIncorrectState() {
        String id = mock.create(details()).instance().getId();
        OciException e = assertThrows(OciException.class, () -> mock.start(id, null));
        assertEquals("IncorrectState", e.getCode());
        assertEquals(409, e.getHttpStatus());
        mock.delete(id, null);
        assertEquals("IncorrectState", assertThrows(OciException.class, () -> mock.delete(id, null)).getCode());
    }

    @Test
    void ifMatchIsChecked() {
        String id = mock.create(details()).instance().getId();
        assertEquals(412, assertThrows(OciException.class, () -> mock.update(id, Map.of("displayName", "x"), "stale"))
                .getHttpStatus());
    }

    @Test
    void anExitedContainerUnderNeverBecomesInactiveAndSoDoesTheInstance() {
        Map<String, Object> d = details();
        d.put("containerRestartPolicy", "NEVER");
        String id = real.create(d).instance().getId();
        when(manager.state(any())).thenReturn(Optional.of(
                new ContainerInstanceManager.ContainerState(false, 3, Instant.parse("2026-11-22T10:00:00Z"))));

        real.refreshActive();

        StoredContainer container = real.containersOf(real.get(id)).get(0);
        assertEquals("INACTIVE", container.getLifecycleState());
        assertEquals(3, container.getExitCode());
        assertEquals("2026-11-22T10:00:00Z", container.getTimeTerminated());
        assertEquals("INACTIVE", real.get(id).getLifecycleState());
        verify(manager, never()).restartContainer(any(), any());
    }

    @Test
    void anExitedContainerUnderAlwaysIsRestartedAndCounted() {
        String id = real.create(details()).instance().getId();
        when(manager.state(any())).thenReturn(Optional.of(new ContainerInstanceManager.ContainerState(false, 0, null)));

        real.refreshActive();

        StoredContainer container = real.containersOf(real.get(id)).get(0);
        assertEquals("ACTIVE", container.getLifecycleState());
        assertEquals(1, container.getContainerRestartAttemptCount());
        assertEquals("ACTIVE", real.get(id).getLifecycleState());
        verify(manager).restartContainer(any(), any());
    }

    private static final Instant STARTED = Instant.parse("2026-01-01T00:00:00Z");

    private static ContainerInstanceManager.ContainerState running() {
        return new ContainerInstanceManager.ContainerState(true, null, null, STARTED);
    }

    private String createWithHealthCheck(Map<String, Object> check) {
        Map<String, Object> d = details();
        d.put("containers", List.of(Map.of("imageUrl", "busybox:1.36", "healthChecks", List.of(check))));
        return real.create(d).instance().getId();
    }

    @Test
    void aHealthCheckThatFailsUnderKillStopsTheContainerAndTheRestartPolicyRestartsIt() {
        String id = createWithHealthCheck(Map.of("healthCheckType", "HTTP", "name", "ready", "path", "/healthz",
                "port", 8080, "intervalInSeconds", 1, "failureThreshold", 2));
        when(manager.state(any())).thenReturn(Optional.of(running()), Optional.of(running()),
                Optional.of(new ContainerInstanceManager.ContainerState(false, 143, null)));
        when(manager.probe(any(), any(), any())).thenReturn(new ContainerHealthChecks.Result(false, "ready: 503"));

        real.refreshActive();
        StoredContainer container = real.containersOf(real.get(id)).get(0);
        assertEquals("UNKNOWN", container.getHealthStates().get(0).getStatus(), "one failure is below the threshold");
        verify(manager, never()).killContainer(any(), any());

        clock.advance(Duration.ofSeconds(2));
        real.refreshActive();

        container = real.containersOf(real.get(id)).get(0);
        verify(manager).killContainer(any(), any());
        verify(manager).restartContainer(any(), any());
        assertEquals(1, container.getContainerRestartAttemptCount());
        assertEquals("ACTIVE", container.getLifecycleState());
        StoredContainer.HealthState health = container.getHealthStates().get(0);
        assertEquals("UNHEALTHY", health.getStatus());
        assertEquals("ready: 503", health.getStatusDetails());
        assertEquals(0, health.getFailures(), "the streak starts again after the restart");
        assertEquals("Health check failed: ready: 503", container.getLifecycleDetails());
        Map<String, Object> wire = ContainerInstancesController.containerWire(container);
        assertEquals("UNHEALTHY", ContainerInstanceManager.mapList(wire.get("healthChecks")).get(0).get("status"));
        assertEquals("ready: 503", ContainerInstanceManager.mapList(wire.get("healthChecks")).get(0).get("statusDetails"));
    }

    @Test
    void aKillThatDockerRefusesIsTriedAgainAtTheNextFailingRun() {
        String id = createWithHealthCheck(Map.of("healthCheckType", "TCP", "port", 5432, "intervalInSeconds", 1,
                "failureThreshold", 1));
        when(manager.state(any())).thenReturn(Optional.of(running()), Optional.of(running()),
                Optional.of(new ContainerInstanceManager.ContainerState(false, 143, null)));
        when(manager.probe(any(), any(), any())).thenReturn(new ContainerHealthChecks.Result(false, "refused"));
        doThrow(new IllegalStateException("daemon busy")).doNothing().when(manager).killContainer(any(), any());

        real.refreshActive();
        assertEquals(0, real.containersOf(real.get(id)).get(0).getContainerRestartAttemptCount());
        assertEquals(1, real.containersOf(real.get(id)).get(0).getHealthStates().get(0).getFailures());

        clock.advance(Duration.ofSeconds(2));
        real.refreshActive();

        verify(manager, times(2)).killContainer(any(), any());
        verify(manager).restartContainer(any(), any());
        assertEquals(1, real.containersOf(real.get(id)).get(0).getContainerRestartAttemptCount());
    }

    @Test
    void aKilledContainerUnderNeverBecomesInactive() {
        Map<String, Object> d = details();
        d.put("containerRestartPolicy", "NEVER");
        d.put("containers", List.of(Map.of("imageUrl", "busybox:1.36", "healthChecks", List.of(Map.of(
                "healthCheckType", "TCP", "port", 5432, "failureThreshold", 1)))));
        String id = real.create(d).instance().getId();
        when(manager.state(any())).thenReturn(Optional.of(running()),
                Optional.of(new ContainerInstanceManager.ContainerState(false, 137, null)));
        when(manager.probe(any(), any(), any())).thenReturn(new ContainerHealthChecks.Result(false, "refused"));

        real.refreshActive();

        assertEquals("INACTIVE", real.containersOf(real.get(id)).get(0).getLifecycleState());
        assertEquals(137, real.containersOf(real.get(id)).get(0).getExitCode());
        verify(manager, never()).restartContainer(any(), any());
    }

    @Test
    void underNoneAFailingCheckIsOnlyReportedAndRecoversAfterTheSuccessThreshold() {
        String id = createWithHealthCheck(Map.of("healthCheckType", "TCP", "port", 5432, "failureAction", "NONE",
                "failureThreshold", 1, "successThreshold", 2, "intervalInSeconds", 1));
        when(manager.state(any())).thenReturn(Optional.of(running()));
        when(manager.probe(any(), any(), any())).thenReturn(new ContainerHealthChecks.Result(false, "refused"),
                new ContainerHealthChecks.Result(true, null));

        real.refreshActive();
        assertEquals("UNHEALTHY", real.containersOf(real.get(id)).get(0).getHealthStates().get(0).getStatus());
        clock.advance(Duration.ofSeconds(2));
        real.refreshActive();
        assertEquals("UNHEALTHY", real.containersOf(real.get(id)).get(0).getHealthStates().get(0).getStatus(),
                "one success is below the success threshold");
        clock.advance(Duration.ofSeconds(2));
        real.refreshActive();

        StoredContainer container = real.containersOf(real.get(id)).get(0);
        assertEquals("HEALTHY", container.getHealthStates().get(0).getStatus());
        assertNull(container.getHealthStates().get(0).getStatusDetails());
        assertNull(container.getLifecycleDetails());
        verify(manager, never()).killContainer(any(), any());
        verify(manager, never()).restartContainer(any(), any());
    }

    @Test
    void aCheckRunsAfterItsInitialDelayAndThenEveryInterval() {
        String id = createWithHealthCheck(Map.of("healthCheckType", "TCP", "port", 5432,
                "initialDelayInSeconds", 30, "intervalInSeconds", 20));
        when(manager.state(any())).thenReturn(Optional.of(running()));
        when(manager.probe(any(), any(), any())).thenReturn(new ContainerHealthChecks.Result(true, null));

        real.refreshActive();
        verify(manager, never()).probe(any(), any(), any());

        clock.advance(Duration.ofSeconds(30));
        real.refreshActive();
        verify(manager, times(1)).probe(any(), any(), any());
        assertEquals("HEALTHY", real.containersOf(real.get(id)).get(0).getHealthStates().get(0).getStatus(),
                "the first success makes an UNKNOWN check HEALTHY");

        clock.advance(Duration.ofSeconds(10));
        real.refreshActive();
        verify(manager, times(1)).probe(any(), any(), any());

        clock.advance(Duration.ofSeconds(10));
        real.refreshActive();
        verify(manager, times(2)).probe(any(), any(), any());
    }

    @Test
    void healthCheckSettingsAreValidatedAndFailureActionDefaultsToKill() {
        assertRejected("InvalidParameter", d -> d.put("containers", List.of(Map.of("imageUrl", "busybox",
                "healthChecks", List.of(Map.of("healthCheckType", "TCP", "port", 80, "intervalInSeconds", 0))))));
        assertRejected("InvalidParameter", d -> d.put("containers", List.of(Map.of("imageUrl", "busybox",
                "healthChecks", List.of(Map.of("healthCheckType", "TCP", "port", 80, "failureThreshold", 1.5))))));
        assertRejected("InvalidParameter", d -> d.put("containers", List.of(Map.of("imageUrl", "busybox",
                "healthChecks", List.of(Map.of("healthCheckType", "COMMAND", "port", 80))))));
        assertRejected("InvalidParameter", d -> d.put("containers", List.of(Map.of("imageUrl", "busybox",
                "healthChecks", List.of(Map.of("healthCheckType", "HTTP", "path", "/", "port", 80,
                        "headers", List.of(Map.of("name", "Bad Header", "value", "x"))))))));

        Map<String, Object> d = details();
        d.put("containers", List.of(Map.of("imageUrl", "busybox:1.36", "healthChecks", List.of(Map.of(
                "healthCheckType", "HTTP", "path", "/", "port", 80,
                "headers", List.of(Map.of("name", "X-Probe", "value", "1")))))));
        StoredContainer container = mock.containersOf(mock.create(d).instance()).get(0);
        assertEquals(List.of(Map.of("healthCheckType", "HTTP", "path", "/", "port", 80,
                        "headers", List.of(Map.of("name", "X-Probe", "value", "1")), "failureAction", "KILL")),
                container.getAttributes().get("healthChecks"));
    }

    @Test
    void startingTheInstanceAgainClearsTheHealthStates() {
        String id = createWithHealthCheck(Map.of("healthCheckType", "TCP", "port", 5432, "failureAction", "NONE",
                "failureThreshold", 1));
        when(manager.state(any())).thenReturn(Optional.of(running()));
        when(manager.probe(any(), any(), any())).thenReturn(new ContainerHealthChecks.Result(false, "refused"));
        real.refreshActive();
        assertEquals("UNHEALTHY", real.containersOf(real.get(id)).get(0).getHealthStates().get(0).getStatus());

        real.stop(id, null);
        real.start(id, null);

        StoredContainer container = real.containersOf(real.get(id)).get(0);
        assertTrue(container.getHealthStates().isEmpty());
        assertNull(container.getLifecycleDetails());
        assertEquals("UNKNOWN", ContainerInstanceManager.mapList(
                ContainerInstancesController.containerWire(container).get("healthChecks")).get(0).get("status"));
    }

    @Test
    void onFailureRestartsOnlyANonZeroExit() {
        Map<String, Object> d = details();
        d.put("containerRestartPolicy", "ON_FAILURE");
        String id = real.create(d).instance().getId();
        when(manager.state(any())).thenReturn(Optional.of(new ContainerInstanceManager.ContainerState(false, 0, null)));

        real.refreshActive();

        assertEquals("INACTIVE", real.containersOf(real.get(id)).get(0).getLifecycleState());
        verify(manager, never()).restartContainer(any(), any());
    }

    @Test
    void changeCompartmentMovesTheContainersToo() {
        String id = mock.create(details()).instance().getId();
        String other = "ocid1.compartment.oc1..othercompartment";
        mock.changeCompartment(id, other, null);
        assertEquals(other, mock.get(id).getCompartmentId());
        assertEquals(other, mock.containersOf(mock.get(id)).get(0).getCompartmentId());
        assertEquals(1, mock.listContainers(other, id, null, null, null, null, null).size());
    }

    private static final String EXPORT = "ocid1.export.oc1.iad.unittestexport";
    private static final String MOUNT_TARGET = "ocid1.mounttarget.oc1.iad.unittestmounttarget";

    private static Map<String, Object> fssVolume() {
        return Map.of("name", "shared", "volumeType", "OCI_FSS_FILE_SYSTEM",
                "mountTarget", Map.of("ociFssMountTargetType", "OCID", "id", MOUNT_TARGET),
                "export", Map.of("ociFssExportType", "OCID", "id", EXPORT));
    }

    @Test
    void fileStorageVolumesAreValidatedAndReadBack() {
        assertRejected("InvalidParameter", d -> d.put("volumes", List.of(Map.of("name", "fss",
                "volumeType", "OCI_FSS_FILE_SYSTEM",
                "mountTarget", Map.of("ociFssMountTargetType", "IP", "id", MOUNT_TARGET),
                "export", Map.of("ociFssExportType", "OCID", "id", EXPORT)))));
        assertRejected("MissingParameter", d -> d.put("volumes", List.of(Map.of("name", "fss",
                "volumeType", "OCI_FSS_FILE_SYSTEM",
                "mountTarget", Map.of("ociFssMountTargetType", "OCID", "id", MOUNT_TARGET),
                "export", Map.of("ociFssExportType", "OCID")))));
        assertRejected("InvalidParameter", d -> {
            Map<String, Object> volume = new HashMap<>(fssVolume());
            volume.put("security", Map.of("auth", "KERBEROS"));
            d.put("volumes", List.of(volume));
        });

        Map<String, Object> volume = new HashMap<>(fssVolume());
        volume.put("security", Map.of("auth", "SYS", "isEncryptedInTransit", true));
        volume.put("mountCommand", Map.of("mountOptions", List.of(Map.of("option", "nfsvers", "value", "3"))));
        volume.put("subnetId", SUBNET);
        Map<String, Object> d = details();
        d.put("volumes", List.of(volume));
        d.put("containers", List.of(Map.of("imageUrl", "busybox:1.36",
                "volumeMounts", List.of(Map.of("volumeName", "shared", "mountPath", "/mnt/fss")))));
        StoredContainerInstance instance = mock.create(d).instance();

        Map<String, Object> read = ContainerInstanceManager.mapList(instance.getAttributes().get("volumes")).get(0);
        assertEquals(Map.of("ociFssMountTargetType", "OCID", "id", MOUNT_TARGET), read.get("mountTarget"));
        assertEquals(Map.of("ociFssExportType", "OCID", "id", EXPORT), read.get("export"));
        assertEquals(Map.of("auth", "SYS", "isEncryptedInTransit", true), read.get("security"));
        assertEquals(Map.of("mountOptions", List.of(Map.of("option", "nfsvers", "value", "3"))),
                read.get("mountCommand"));
        assertEquals(SUBNET, read.get("subnetId"));
        verify(network, atLeast(2)).requireSubnet(SUBNET);
    }

    @Test
    void aFileStorageVolumeOnAnUnknownSubnetIsRejected() {
        String other = "ocid1.subnet.oc1.iad.unknown";
        doThrow(OciException.relatedResourceNotAuthorizedOrNotFound("subnet")).when(network).requireSubnet(other);
        Map<String, Object> volume = new HashMap<>(fssVolume());
        volume.put("subnetId", other);
        assertRejected("RelatedResourceNotAuthorizedOrNotFound", d -> d.put("volumes", List.of(volume)));
    }

    @Test
    void clearRemovesTheFileStorageVolumesToo() {
        Map<String, Object> d = details();
        d.put("volumes", List.of(fssVolume()));
        real.create(d);
        when(manager.fssVolumeNames(any())).thenReturn(List.of("floci-oci-ci-fss-0011"));

        real.clear();

        verify(manager).removeFssVolume("floci-oci-ci-fss-0011");
    }

    @Test
    void clearRemovesEveryPod() {
        real.create(details());
        real.clear();
        verify(manager).removePod(any(), anyList());
        assertTrue(instances.scan(k -> true).isEmpty());
        assertTrue(containers.scan(k -> true).isEmpty());
    }

    @Test
    void aDeleteThatDockerCannotFinishFailsTheInstanceAndKeepsItsVnic() {
        String id = real.create(details()).instance().getId();
        doThrow(new IllegalStateException("volume in use")).when(manager).removePod(any(), anyList());

        String delete = real.delete(id, null);

        assertEquals("FAILED", real.get(id).getLifecycleState());
        assertEquals("volume in use", real.get(id).getLifecycleDetails());
        StoredWorkRequest wr = workRequest(delete);
        assertEquals("FAILED", wr.getStatus());
        assertEquals("volume in use", wr.getErrors().get(0).getMessage());
        verify(network, never()).detachVnic(any());

        doNothing().when(manager).removePod(any(), anyList());
        assertEquals("SUCCEEDED", workRequest(real.delete(id, null)).getStatus());
        assertEquals("DELETED", real.get(id).getLifecycleState());
    }

    @Test
    void aStopThatDockerCannotFinishFailsItsWorkRequest() {
        String id = real.create(details()).instance().getId();
        doThrow(new IllegalStateException("daemon error")).when(manager).stopPod(any(), anyList());

        StoredWorkRequest wr = workRequest(real.stop(id, null));

        assertEquals("FAILED", wr.getStatus());
        assertEquals("daemon error", real.get(id).getLifecycleDetails());
    }

    @Test
    void aStopThatLandsWhileThePolicyCheckRunsIsNotUndone() {
        String id = real.create(details()).instance().getId();
        when(manager.state(any())).thenAnswer(call -> {
            real.stop(id, null);
            return Optional.of(new ContainerInstanceManager.ContainerState(false, 137, null));
        });

        real.refreshActive();

        verify(manager, never()).restartContainer(any(), any());
        assertEquals("INACTIVE", real.get(id).getLifecycleState());
    }

    @Test
    void aSlowStartOfOneInstanceDoesNotHoldUpThePolicyCheckOfAnother() throws Exception {
        ExecutorService pool = Executors.newCachedThreadPool();
        CountDownLatch pulling = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            ContainerInstancesService pooled = new ContainerInstancesService(instances, containers, config, null,
                    workRequests, manager, OciContext.fromConfig(config), network, UnaryOperator.identity(),
                    ad -> ad.equalsIgnoreCase(AD), null, (tenancy, region, task) -> task.run(), new MutableClock(),
                    pool);
            when(manager.startPod(any(), anyList(), any())).thenAnswer(call -> {
                if ("slow".equals(call.getArgument(0, StoredContainerInstance.class).getDisplayName())) {
                    pulling.countDown();
                    release.await(30, TimeUnit.SECONDS);
                }
                return "172.18.0.9";
            });
            String fast = pooled.create(details()).instance().getId();
            awaitState(pooled, fast, "ACTIVE");
            Map<String, Object> slowDetails = details();
            slowDetails.put("displayName", "slow");
            String slow = pooled.create(slowDetails).instance().getId();
            assertTrue(pulling.await(10, TimeUnit.SECONDS));
            when(manager.state(any())).thenReturn(Optional.of(new ContainerInstanceManager.ContainerState(false, 1, null)));

            pooled.pollSafely();

            verify(manager, timeout(10_000)).restartContainer(argThat(i -> fast.equals(i.getId())), any());
            assertEquals("CREATING", pooled.get(slow).getLifecycleState());
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    private static void awaitState(ContainerInstancesService service, String id, String state) throws InterruptedException {
        for (int i = 0; i < 200 && !state.equals(service.get(id).getLifecycleState()); i++) {
            Thread.sleep(50);
        }
        assertEquals(state, service.get(id).getLifecycleState());
    }

    @Test
    void theRestartPolicyAndRestartActionPassTheInstanceForItsShutdownTimeout() {
        Map<String, Object> d = details();
        d.put("gracefulShutdownTimeoutInSeconds", 42);
        String id = real.create(d).instance().getId();
        real.restart(id, null);
        ArgumentCaptor<StoredContainerInstance> instance = ArgumentCaptor.forClass(StoredContainerInstance.class);
        verify(manager).restartContainer(instance.capture(), any());
        assertEquals(42L, instance.getValue().getAttributes().get("gracefulShutdownTimeoutInSeconds"));
    }

    @Test
    void anInstanceForgottenByAResetWhileStartingHasItsPodRemoved() {
        when(manager.startPod(any(), anyList(), any())).thenAnswer(call -> {
            real.clear();
            return "172.18.0.9";
        });

        real.create(details());

        ArgumentCaptor<List<StoredContainer>> removed = listCaptor();
        verify(manager, times(2)).removePod(any(), removed.capture());
        assertEquals(1, removed.getAllValues().get(1).size(),
                "the reset wiped the stored containers, so the orphan removal must get the started ones");
        verify(network, never()).setVnicPrivateIp(any(), any());
    }

    @Test
    void aStartThatFinishesAfterAResetRemovesTheExportVolumeItRecreated() {
        when(manager.startPod(any(), anyList(), any())).thenAnswer(call -> {
            real.clear();
            return "172.18.0.9";
        });
        when(manager.fssVolumeNames(any())).thenReturn(List.of("floci-oci-ci-fss-0011"));
        Map<String, Object> d = details();
        d.put("volumes", List.of(fssVolume()));

        real.create(d);

        verify(manager, times(2)).removeFssVolume("floci-oci-ci-fss-0011");
    }

    @Test
    void anExportVolumeThatALiveInstanceMountsSurvivesTheOrphanRemoval() {
        Map<String, Object> d = details();
        d.put("volumes", List.of(fssVolume()));
        when(manager.fssVolumeNames(any())).thenReturn(List.of("floci-oci-ci-fss-0011"));
        when(manager.startPod(any(), anyList(), any())).thenAnswer(call -> {
            real.clear();
            mock.create(d);
            return "172.18.0.9";
        });

        real.create(d);

        verify(manager, times(1)).removeFssVolume("floci-oci-ci-fss-0011");
    }

    @Test
    void aCreateForTheSameExportDuringTheOrphanCleanupNeverHasItsVolumeRemoved() throws Exception {
        ExecutorService pool = Executors.newCachedThreadPool();
        try {
            ContainerInstancesService pooled = new ContainerInstancesService(instances, containers, config, null,
                    workRequests, manager, OciContext.fromConfig(config), network, UnaryOperator.identity(),
                    ad -> ad.equalsIgnoreCase(AD), null, (tenancy, region, task) -> task.run(), new MutableClock(),
                    pool);
            Map<String, Object> d = details();
            d.put("volumes", List.of(fssVolume()));
            AtomicInteger starts = new AtomicInteger();
            AtomicReference<String> forgottenId = new AtomicReference<>();
            when(manager.startPod(any(), anyList(), any())).thenAnswer(call -> {
                if (starts.getAndIncrement() == 0) {
                    forgottenId.set(call.getArgument(0, StoredContainerInstance.class).getId());
                    pooled.clear();
                }
                return "172.18.0.9";
            });
            AtomicInteger forgottenLookups = new AtomicInteger();
            AtomicReference<String> second = new AtomicReference<>();
            when(manager.fssVolumeNames(any())).thenAnswer(call -> {
                StoredContainerInstance instance = call.getArgument(0);
                if (instance.getId().equals(forgottenId.get()) && forgottenLookups.incrementAndGet() == 2) {
                    Thread create = new Thread(() -> second.set(pooled.create(d).instance().getId()));
                    create.start();
                    create.join(300);
                }
                return List.of("floci-oci-ci-fss-0011");
            });
            AtomicReference<String> removedWhileInUse = new AtomicReference<>();
            doAnswer(call -> {
                instances.scan(k -> true).stream()
                        .filter(i -> !i.getId().equals(forgottenId.get()))
                        .findFirst()
                        .ifPresent(i -> removedWhileInUse.set(i.getId()));
                return null;
            }).when(manager).removeFssVolume("floci-oci-ci-fss-0011");

            pooled.create(d);

            for (int i = 0; i < 200 && second.get() == null; i++) {
                Thread.sleep(50);
            }
            assertNotNull(second.get(), "the create for the same export went through");
            awaitState(pooled, second.get(), "ACTIVE");
            assertNull(removedWhileInUse.get(), "the export volume was removed while an instance mounting it was stored");
            verify(manager, times(2)).removeFssVolume("floci-oci-ci-fss-0011");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void resetAndShutdownFindTheContainersOfEveryPartition() {
        AtomicReference<String> partition = new AtomicReference<>("tenancy-a");
        TenancyAwareStorageBackend<StoredContainerInstance> partitionedInstances =
                new TenancyAwareStorageBackend<>(new InMemoryStorage<>(), partition::get);
        TenancyAwareStorageBackend<StoredContainer> partitionedContainers =
                new TenancyAwareStorageBackend<>(new InMemoryStorage<>(), partition::get);
        ContainerInstancesService partitioned = new ContainerInstancesService(partitionedInstances,
                partitionedContainers, config, null, workRequests, manager, OciContext.fromConfig(config), network,
                UnaryOperator.identity(), ad -> ad.equalsIgnoreCase(AD), null, (tenancy, region, task) -> task.run(),
                new MutableClock(), Runnable::run);
        partitioned.create(details());
        partition.set("tenancy-b");

        partitioned.shutdown();
        partitioned.clear();

        ArgumentCaptor<List<StoredContainer>> stopped = listCaptor();
        verify(manager).stopPod(any(), stopped.capture());
        assertEquals(1, stopped.getValue().size());
        ArgumentCaptor<List<StoredContainer>> removed = listCaptor();
        verify(manager).removePod(any(), removed.capture());
        assertEquals(1, removed.getValue().size());
        assertTrue(TenancyAwareStorageBackend.scanAll(partitionedInstances).isEmpty());
    }

    @SuppressWarnings("unchecked")
    private static ArgumentCaptor<List<StoredContainer>> listCaptor() {
        return ArgumentCaptor.forClass(List.class);
    }

    @Test
    void listsFilterAndSort() {
        mock.create(details());
        Map<String, Object> second = details();
        second.put("displayName", "api");
        mock.create(second);
        assertEquals(List.of("api", "web"), mock.list(COMPARTMENT, null, null, null, "displayName", null).stream()
                .map(StoredContainerInstance::getDisplayName).toList());
        assertEquals(1, mock.list(COMPARTMENT, null, "web", null, null, null).size());
        assertEquals("InvalidParameter", assertThrows(OciException.class,
                () -> mock.list(COMPARTMENT, null, null, null, "name", null)).getCode());
        assertEquals("MissingParameter", assertThrows(OciException.class,
                () -> mock.list(null, null, null, null, null, null)).getCode());
        verify(network, times(2)).attachVnic(any());
        verify(network, never()).detachVnic(eq(VNIC));
    }
}
