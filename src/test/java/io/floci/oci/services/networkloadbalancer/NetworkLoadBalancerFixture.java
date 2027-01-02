package io.floci.oci.services.networkloadbalancer;

import io.floci.core.docker.PortAllocator;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.BackendTargets;
import io.floci.oci.core.common.NetworkReferences;
import io.floci.oci.core.common.OciContext;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.workrequest.WorkRequestService;
import io.floci.oci.services.networkloadbalancer.model.StoredNetworkLoadBalancer;
import io.floci.oci.testing.MutableClock;
import org.junit.jupiter.api.function.Executable;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A Network Load Balancer service without Quarkus or Docker, in mock mode or with its data plane. */
final class NetworkLoadBalancerFixture implements AutoCloseable {

    static final String COMPARTMENT = "ocid1.compartment.oc1..nlbtest";
    static final String SUBNET = "ocid1.subnet.oc1.iad.nlbtest";

    final StorageBackend<String, StoredNetworkLoadBalancer> storage;
    /** The addresses of the targets that exist. */
    final Map<String, String> targets = new ConcurrentHashMap<>();
    final PortAllocator ports = new PortAllocator();
    final NetworkLoadBalancerService service;
    final NetworkLoadBalancerDataPlane dataPlane;
    final MutableClock clock = new MutableClock();
    private final NetworkLoadBalancerHealthChecker healthChecker;

    private NetworkLoadBalancerFixture(StorageBackend<String, StoredNetworkLoadBalancer> storage, boolean live,
                                       int basePort, int maxPort) {
        this.storage = storage;
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.defaultTenancyId()).thenReturn("ocid1.tenancy.oc1..nlbtest");
        when(config.defaultRealm()).thenReturn("oc1");
        when(config.defaultRegion()).thenReturn("us-ashburn-1");
        when(config.hostname()).thenReturn(Optional.empty());
        when(config.services().networkloadbalancer().mock()).thenReturn(!live);
        when(config.services().networkloadbalancer().listenerBasePort()).thenReturn(basePort);
        when(config.services().networkloadbalancer().listenerMaxPort()).thenReturn(maxPort);
        BackendTargets backendTargets = new BackendTargets() {
            @Override
            public void requireTarget(String tenancyId, String region, String targetId) {
                if (!targets.containsKey(targetId)) {
                    throw OciException.relatedResourceNotAuthorizedOrNotFound(targetId);
                }
            }

            @Override
            public Optional<String> address(String tenancyId, String region, String targetId) {
                return Optional.ofNullable(targets.get(targetId));
            }
        };
        healthChecker = new NetworkLoadBalancerHealthChecker(backendTargets);
        dataPlane = new NetworkLoadBalancerDataPlane(config, ports, healthChecker);
        service = new NetworkLoadBalancerService(storage, config, null,
                new WorkRequestService(new InMemoryStorage<>(), config), OciContext.fromConfig(config),
                NetworkReferences.NONE, backendTargets, dataPlane, healthChecker, clock);
    }

    static NetworkLoadBalancerFixture mocked() {
        return new NetworkLoadBalancerFixture(new InMemoryStorage<>(), false, 0, 0);
    }

    static NetworkLoadBalancerFixture live(StorageBackend<String, StoredNetworkLoadBalancer> storage, int basePort,
                                           int maxPort) {
        return new NetworkLoadBalancerFixture(storage, true, basePort, maxPort);
    }

    /** Leaves the storage as a stop of floci-oci does. */
    @Override
    public void close() {
        dataPlane.clear();
        healthChecker.shutdown();
    }

    String create(Map<String, Object> changes) {
        Map<String, Object> details = new HashMap<>(Map.of("compartmentId", COMPARTMENT, "displayName", "nlb",
                "subnetId", SUBNET));
        details.putAll(changes);
        return service.create(details).networkLoadBalancer().getId();
    }

    void addBackendSet(String id, String name, Map<String, Object> changes) {
        Map<String, Object> details = new HashMap<>(Map.of("name", name, "policy", "FIVE_TUPLE", "healthChecker",
                Map.of("protocol", "TCP")));
        details.putAll(changes);
        service.createBackendSet(id, details, null);
    }

    void addBackend(String id, String backendSetName, String name, int port, Map<String, Object> changes) {
        Map<String, Object> details = new HashMap<>(Map.of("name", name, "ipAddress", "127.0.0.1", "port", port));
        details.putAll(changes);
        service.createBackend(id, backendSetName, details, null);
    }

    /** Returns the host port of the listener, or null when it has none. */
    Integer addListener(String id, String name, String backendSetName, String protocol, int port,
                        Map<String, Object> changes) {
        Map<String, Object> details = new HashMap<>(Map.of("name", name, "defaultBackendSetName", backendSetName,
                "protocol", protocol, "port", port));
        details.putAll(changes);
        service.createListener(id, details, null);
        return hostPort(id, name);
    }

    Integer hostPort(String id, String listenerName) {
        return service.get(id).getListeners().get(listenerName).hostPort();
    }

    static void assertRefused(int status, String code, Executable change) {
        OciException refused = assertThrows(OciException.class, change);
        assertEquals(code, refused.getCode(), refused.getMessage());
        assertEquals(status, refused.getHttpStatus(), refused.getMessage());
    }
}
