package io.floci.oci.services.redis;

import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.NetworkReferences;
import io.floci.oci.core.common.OciContext;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.oci.core.storage.InMemoryStorage;
import io.floci.oci.core.workrequest.StoredWorkRequest;
import io.floci.oci.core.workrequest.WorkRequestService;
import io.floci.oci.services.redis.model.StoredRedisCluster;
import io.floci.oci.testing.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RedisServiceTest {

    private static final String TENANCY = "ocid1.tenancy.oc1..redistesttenancy";
    private static final String COMPARTMENT = "ocid1.compartment.oc1..redistestcompartment";
    private static final String SUBNET = "ocid1.subnet.oc1.iad.redistestsubnet";
    private static final String NSG = "ocid1.networksecuritygroup.oc1.iad.redistestnsg";

    /** Knows {@link #SUBNET} and {@link #NSG} and nothing else, like Networking with one subnet. */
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
            for (String id : nsgIds != null ? nsgIds : List.<String>of()) {
                if (!NSG.equals(id)) {
                    throw OciException.relatedResourceNotAuthorizedOrNotFound(
                            "Authorization failed or requested resource not found: networksecuritygroup " + id);
                }
            }
        }

        @Override
        public String attachVnic(VnicRequest request) {
            throw new UnsupportedOperationException("OCI Cache attaches no VNICs");
        }

        @Override
        public void setVnicPrivateIp(String vnicId, String privateIp) {
            throw new UnsupportedOperationException("OCI Cache attaches no VNICs");
        }

        @Override
        public void detachVnic(String vnicId) {
            throw new UnsupportedOperationException("OCI Cache attaches no VNICs");
        }
    };

    private EmulatorConfig config;
    private InMemoryStorage<String, StoredRedisCluster> clusters;
    private WorkRequestService workRequests;
    private RedisContainerManager containers;
    private MutableClock clock;
    private RedisService mock;
    private RedisService real;

    @BeforeEach
    void setUp() {
        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        lenient().when(config.defaultTenancyId()).thenReturn(TENANCY);
        lenient().when(config.defaultRealm()).thenReturn("oc1");
        lenient().when(config.defaultRegion()).thenReturn("us-ashburn-1");
        lenient().when(config.hostname()).thenReturn(Optional.empty());
        lenient().when(config.services().redis().readyTimeoutSeconds()).thenReturn(60);
        clusters = new InMemoryStorage<>();
        workRequests = new WorkRequestService(new InMemoryStorage<>(), config);
        clock = new MutableClock();
        containers = mock(RedisContainerManager.class);
        lenient().when(containers.containerName(any())).thenAnswer(call -> "floci-oci-redis-" + call.getArgument(0));
        lenient().when(containers.clientEndpoint(any())).thenReturn(new EndpointInfo("localhost", 6379));
        lenient().when(containers.isRunning(any())).thenReturn(true);

        mock = service(null);
        real = service(containers);
    }

    private RedisService service(RedisContainerManager manager) {
        return new RedisService(clusters, config, null, workRequests, manager, OciContext.fromConfig(config),
                ONE_SUBNET, clock, Runnable::run);
    }

    private static Map<String, Object> createDetails() {
        Map<String, Object> details = new HashMap<>();
        details.put("displayName", "sessions");
        details.put("compartmentId", COMPARTMENT);
        details.put("nodeCount", 3);
        details.put("softwareVersion", "VALKEY_7_2");
        details.put("nodeMemoryInGBs", 2.5);
        details.put("subnetId", SUBNET);
        return details;
    }

    private StoredWorkRequest workRequest(String id) {
        return workRequests.get(RedisService.WR_SERVICE, id);
    }

    private StoredRedisCluster activeRealCluster() {
        RedisService.Created created = real.createCluster(createDetails());
        when(containers.probeReady(any())).thenReturn(true);
        real.pollReadiness();
        return real.getCluster(created.cluster().getId());
    }

    // ── Mock mode ──────────────────────────────────────────────────────────────

    @Test
    void createInMockModeIsActiveAtOnceWithEveryMandatoryField() {
        RedisService.Created created = mock.createCluster(createDetails());
        Map<String, Object> wire = created.cluster().toWire();

        assertEquals("ACTIVE", wire.get("lifecycleState"));
        assertTrue(((String) wire.get("id")).startsWith("ocid1.rediscluster.oc1.iad."));
        for (String field : List.of("id", "displayName", "compartmentId", "nodeCount", "nodeMemoryInGBs",
                "primaryFqdn", "primaryEndpointIpAddress", "replicasFqdn", "replicasEndpointIpAddress",
                "softwareVersion", "subnetId", "nodeCollection")) {
            assertNotNull(wire.get(field), field);
        }
        assertEquals("NONSHARDED", wire.get("clusterMode"));
        assertFalse(wire.containsKey("shardCount"));
        assertEquals(2.5, wire.get("nodeMemoryInGBs"));
        assertTrue(((String) wire.get("primaryFqdn")).endsWith("-p.redis.us-ashburn-1.oci.oraclecloud.com"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> nodes = (List<Map<String, Object>>) ((Map<String, Object>) wire.get("nodeCollection"))
                .get("items");
        assertEquals(3, nodes.size());
        assertEquals(List.of("privateEndpointFqdn", "privateEndpointIpAddress", "displayName"),
                List.copyOf(nodes.getFirst().keySet()));

        StoredWorkRequest workRequest = workRequest(created.workRequestId());
        assertEquals("SUCCEEDED", workRequest.getStatus());
        assertEquals("CREATE_REDIS_CLUSTER", workRequest.getOperationType());
        assertEquals("redisCluster", workRequest.getResources().getFirst().getEntityType());
        assertEquals("CREATED", workRequest.getResources().getFirst().getActionType());
        assertEquals(created.cluster().getId(), workRequest.getResources().getFirst().getIdentifier());
    }

    @Test
    void createValidatesRequiredFieldsEnumsAndNetwork() {
        for (String field : List.of("displayName", "compartmentId", "nodeCount", "softwareVersion",
                "nodeMemoryInGBs", "subnetId")) {
            Map<String, Object> details = createDetails();
            details.remove(field);
            OciException error = assertThrows(OciException.class, () -> mock.createCluster(details), field);
            assertEquals("MissingParameter", error.getCode(), field);
            assertEquals(400, error.getHttpStatus());
        }

        Map<String, Object> badVersion = createDetails();
        badVersion.put("softwareVersion", "VALKEY_9_0");
        assertEquals("InvalidParameter", assertThrows(OciException.class, () -> mock.createCluster(badVersion)).getCode());

        Map<String, Object> badMode = createDetails();
        badMode.put("clusterMode", "CLUSTERED");
        assertEquals("InvalidParameter", assertThrows(OciException.class, () -> mock.createCluster(badMode)).getCode());

        Map<String, Object> zeroNodes = createDetails();
        zeroNodes.put("nodeCount", 0);
        assertEquals("InvalidParameter", assertThrows(OciException.class, () -> mock.createCluster(zeroNodes)).getCode());

        Map<String, Object> unknownSubnet = createDetails();
        unknownSubnet.put("subnetId", "ocid1.subnet.oc1.iad.missing");
        OciException error = assertThrows(OciException.class, () -> mock.createCluster(unknownSubnet));
        assertEquals("RelatedResourceNotAuthorizedOrNotFound", error.getCode());
        assertEquals(400, error.getHttpStatus());

        Map<String, Object> unknownNsg = createDetails();
        unknownNsg.put("nsgIds", List.of("ocid1.networksecuritygroup.oc1.iad.missing"));
        assertEquals("RelatedResourceNotAuthorizedOrNotFound",
                assertThrows(OciException.class, () -> mock.createCluster(unknownNsg)).getCode());

        Map<String, Object> configSet = createDetails();
        configSet.put("ociCacheConfigSetId", "ocid1.ocicacheconfigset.oc1.iad.x");
        assertEquals("RelatedResourceNotAuthorizedOrNotFound",
                assertThrows(OciException.class, () -> mock.createCluster(configSet)).getCode());

        assertTrue(clusters.keys().isEmpty());
    }

    @Test
    void shardedClustersAreEchoedInMockModeWithNodesPerShard() {
        Map<String, Object> details = createDetails();
        details.put("clusterMode", "SHARDED");
        details.put("nodeCount", 2);
        details.put("shardCount", 3);

        StoredRedisCluster cluster = mock.createCluster(details).cluster();

        assertEquals("ACTIVE", cluster.getLifecycleState());
        assertEquals(3, cluster.toWire().get("shardCount"));
        List<Map<String, Object>> nodes = mock.listNodes(cluster.getId(), null, null, null);
        assertEquals(6, nodes.size());
        assertEquals(3, nodes.getLast().get("shardNumber"));
        assertEquals(cluster.getId(), nodes.getFirst().get("redisClusterId"));

        Map<String, Object> nonsharded = createDetails();
        nonsharded.put("shardCount", 3);
        assertEquals("InvalidParameter", assertThrows(OciException.class, () -> mock.createCluster(nonsharded)).getCode());
    }

    @Test
    void listFiltersAndSorts() {
        Map<String, Object> first = createDetails();
        first.put("displayName", "b-cache");
        Map<String, Object> second = createDetails();
        second.put("displayName", "a-cache");
        StoredRedisCluster older = mock.createCluster(first).cluster();
        StoredRedisCluster newer = mock.createCluster(second).cluster();

        assertEquals(List.of(newer.getId(), older.getId()),
                mock.listClusters(COMPARTMENT, null, null, null, null, null).stream().map(StoredRedisCluster::getId).toList());
        assertEquals(List.of(newer.getId(), older.getId()),
                mock.listClusters(COMPARTMENT, null, null, null, "displayName", null).stream()
                        .map(StoredRedisCluster::getId).toList());
        assertEquals(List.of(older.getId()),
                mock.listClusters(null, "ACTIVE", "b-cache", null, null, null).stream().map(StoredRedisCluster::getId).toList());
        assertTrue(mock.listClusters("ocid1.compartment.oc1..other", null, null, null, null, null).isEmpty());
        assertEquals("InvalidParameter", assertThrows(OciException.class,
                () -> mock.listClusters(null, "RUNNING", null, null, null, null)).getCode());
        assertEquals("InvalidParameter", assertThrows(OciException.class,
                () -> mock.listClusters(null, null, null, null, "name", null)).getCode());
    }

    @Test
    void updateChangesTheEditableFieldsAndRecordsAnUpdatedWorkRequest() {
        StoredRedisCluster cluster = mock.createCluster(createDetails()).cluster();
        String etag = cluster.getEtag();

        String workRequestId = mock.updateCluster(cluster.getId(), Map.of("displayName", "renamed", "nodeCount", 1,
                "nodeMemoryInGBs", 8, "nsgIds", List.of(NSG), "freeformTags", Map.of("team", "web")), etag);

        StoredRedisCluster updated = mock.getCluster(cluster.getId());
        assertEquals("renamed", updated.getDisplayName());
        assertEquals(1, updated.getNodes().size());
        assertEquals(8.0, updated.getNodeMemoryInGBs());
        assertEquals(List.of(NSG), updated.getNsgIds());
        assertEquals(Map.of("team", "web"), updated.getFreeformTags());
        assertNotEquals(etag, updated.getEtag());
        assertEquals("UPDATE_REDIS_CLUSTER", workRequest(workRequestId).getOperationType());
        assertEquals("UPDATED", workRequest(workRequestId).getResources().getFirst().getActionType());

        OciException stale = assertThrows(OciException.class,
                () -> mock.updateCluster(cluster.getId(), Map.of("displayName", "x"), etag));
        assertEquals(412, stale.getHttpStatus());
        assertEquals("RelatedResourceNotAuthorizedOrNotFound", assertThrows(OciException.class,
                () -> mock.updateCluster(cluster.getId(), Map.of("nsgIds", List.of("ocid1.nsg.missing")), null)).getCode());
    }

    @Test
    void changeCompartmentMovesTheCluster() {
        StoredRedisCluster cluster = mock.createCluster(createDetails()).cluster();
        String other = "ocid1.compartment.oc1..othercompartment";

        String workRequestId = mock.changeCompartment(cluster.getId(), other, null);

        assertEquals(other, mock.getCluster(cluster.getId()).getCompartmentId());
        assertEquals("MOVE_REDIS_CLUSTER", workRequest(workRequestId).getOperationType());
        assertEquals("UPDATED", workRequest(workRequestId).getResources().getFirst().getActionType());
        assertTrue(mock.resourcesIn(TENANCY, COMPARTMENT).isEmpty());
        assertEquals(1, mock.resourcesIn(TENANCY, other).size());
    }

    @Test
    void deleteInMockModeRemovesTheCluster() {
        StoredRedisCluster cluster = mock.createCluster(createDetails()).cluster();
        assertEquals(1, mock.resourcesUsing(SUBNET).size());

        String workRequestId = mock.deleteCluster(cluster.getId(), null);

        assertEquals("DELETE_REDIS_CLUSTER", workRequest(workRequestId).getOperationType());
        assertEquals("DELETED", workRequest(workRequestId).getResources().getFirst().getActionType());
        assertEquals("SUCCEEDED", workRequest(workRequestId).getStatus());
        assertEquals(404, assertThrows(OciException.class, () -> mock.getCluster(cluster.getId())).getHttpStatus());
        assertTrue(mock.resourcesUsing(SUBNET).isEmpty());
    }

    // ── Real mode ──────────────────────────────────────────────────────────────

    @Test
    void createInRealModeStartsTheContainerAndGoesActiveOncePingAnswers() {
        RedisService.Created created = real.createCluster(createDetails());
        String id = created.cluster().getId();

        assertEquals("CREATING", real.getCluster(id).getLifecycleState());
        assertEquals("IN_PROGRESS", workRequest(created.workRequestId()).getStatus());
        assertEquals("", real.getCluster(id).toWire().get("primaryFqdn"));
        verify(containers).start(any());

        when(containers.probeReady(any())).thenReturn(false);
        real.pollReadiness();
        assertEquals("CREATING", real.getCluster(id).getLifecycleState());

        when(containers.probeReady(any())).thenReturn(true);
        real.pollReadiness();
        StoredRedisCluster active = real.getCluster(id);
        assertEquals("ACTIVE", active.getLifecycleState());
        assertEquals("localhost", active.getPrimaryFqdn());
        assertEquals("127.0.0.1", active.getPrimaryEndpointIpAddress());
        assertEquals("localhost", active.getReplicasFqdn());
        assertEquals(3, active.getNodes().size());
        assertTrue(active.getNodes().stream().allMatch(node -> "localhost".equals(node.getPrivateEndpointFqdn())));
        assertEquals("SUCCEEDED", workRequest(created.workRequestId()).getStatus());
    }

    @Test
    void aContainerThatExitsOrNeverAnswersFailsTheCluster() {
        RedisService.Created exits = real.createCluster(createDetails());
        when(containers.probeReady(any())).thenReturn(false);
        when(containers.isRunning(any())).thenReturn(false);
        real.pollReadiness();
        assertEquals("FAILED", real.getCluster(exits.cluster().getId()).getLifecycleState());
        assertEquals("FAILED", workRequest(exits.workRequestId()).getStatus());

        when(containers.isRunning(any())).thenReturn(true);
        RedisService.Created slow = real.createCluster(createDetails());
        clock.advance(Duration.ofSeconds(61));
        real.pollReadiness();
        StoredRedisCluster failed = real.getCluster(slow.cluster().getId());
        assertEquals("FAILED", failed.getLifecycleState());
        assertTrue(failed.getLifecycleDetails().contains("60 seconds"), failed.getLifecycleDetails());
    }

    @Test
    void aStartThatThrowsFailsTheClusterAndItsWorkRequest() {
        doThrow(new IllegalStateException("no such image")).when(containers).start(any());

        RedisService.Created created = real.createCluster(createDetails());

        StoredRedisCluster cluster = real.getCluster(created.cluster().getId());
        assertEquals("FAILED", cluster.getLifecycleState());
        assertTrue(cluster.getLifecycleDetails().contains("no such image"));
        StoredWorkRequest workRequest = workRequest(created.workRequestId());
        assertEquals("FAILED", workRequest.getStatus());
        assertEquals("InternalServerError", workRequest.getErrors().getFirst().getCode());
    }

    @Test
    void shardedClustersFailInRealMode() {
        Map<String, Object> details = createDetails();
        details.put("clusterMode", "SHARDED");

        RedisService.Created created = real.createCluster(details);

        assertEquals("FAILED", real.getCluster(created.cluster().getId()).getLifecycleState());
        assertEquals(RedisService.SHARDING_NOT_EMULATED, real.getCluster(created.cluster().getId()).getLifecycleDetails());
        assertEquals("FAILED", workRequest(created.workRequestId()).getStatus());
        verify(containers, never()).start(any());
    }

    @Test
    void writesWhileCreatingAreIncorrectState() {
        RedisService.Created created = real.createCluster(createDetails());
        String id = created.cluster().getId();

        OciException error = assertThrows(OciException.class, () -> real.updateCluster(id, Map.of("displayName", "x"), null));
        assertEquals("IncorrectState", error.getCode());
        assertEquals(409, error.getHttpStatus());
    }

    @Test
    void aNewSoftwareVersionRestartsTheContainer() {
        StoredRedisCluster cluster = activeRealCluster();

        String workRequestId = real.updateCluster(cluster.getId(), Map.of("softwareVersion", "VALKEY_8_1"), null);

        assertEquals("UPDATING", real.getCluster(cluster.getId()).getLifecycleState());
        verify(containers, times(2)).start(any());
        real.pollReadiness();
        assertEquals("ACTIVE", real.getCluster(cluster.getId()).getLifecycleState());
        assertEquals("VALKEY_8_1", real.getCluster(cluster.getId()).getSoftwareVersion());
        assertEquals("SUCCEEDED", workRequest(workRequestId).getStatus());
    }

    @Test
    void otherUpdatesInRealModeFinishAtOnce() {
        StoredRedisCluster cluster = activeRealCluster();

        String workRequestId = real.updateCluster(cluster.getId(), Map.of("nodeCount", 5), null);

        assertEquals("ACTIVE", real.getCluster(cluster.getId()).getLifecycleState());
        assertEquals(5, real.getCluster(cluster.getId()).getNodes().size());
        assertEquals("SUCCEEDED", workRequest(workRequestId).getStatus());
        verify(containers, times(1)).start(any());
    }

    @Test
    void deleteInRealModeRemovesTheContainerThenTheRecord() {
        StoredRedisCluster cluster = activeRealCluster();

        String workRequestId = real.deleteCluster(cluster.getId(), null);

        verify(containers, times(2)).stop(any());
        assertEquals("SUCCEEDED", workRequest(workRequestId).getStatus());
        assertEquals("DELETED", workRequest(workRequestId).getResources().getFirst().getActionType());
        assertTrue(clusters.keys().isEmpty());
    }

    @Test
    void aDeleteDockerRefusesFailsTheClusterAndCanBeRetried() {
        StoredRedisCluster cluster = activeRealCluster();
        doThrow(new IllegalStateException("Docker refused")).doNothing().when(containers).stop(any());

        String refused = real.deleteCluster(cluster.getId(), null);

        StoredRedisCluster failed = real.getCluster(cluster.getId());
        assertEquals("FAILED", failed.getLifecycleState());
        assertTrue(failed.getLifecycleDetails().contains("Docker refused"));
        assertEquals("FAILED", workRequest(refused).getStatus());
        assertTrue(workRequest(refused).getErrors().getFirst().getMessage().contains("Docker refused"));

        String retried = real.deleteCluster(cluster.getId(), null);

        assertEquals("SUCCEEDED", workRequest(retried).getStatus());
        assertTrue(clusters.keys().isEmpty());
    }

    @Test
    void deletingACreatingClusterCancelsItsCreate() {
        RedisService.Created created = real.createCluster(createDetails());

        real.deleteCluster(created.cluster().getId(), null);

        assertEquals("CANCELED", workRequest(created.workRequestId()).getStatus());
        assertTrue(clusters.keys().isEmpty());
    }

    @Test
    void clearRemovesEveryContainer() {
        activeRealCluster();

        real.clear();

        assertTrue(clusters.keys().isEmpty());
        verify(containers, times(2)).stop(any());
    }

    @Test
    void restartBringsBackActiveClusters() {
        StoredRedisCluster cluster = activeRealCluster();

        real.restartPersistedClusters();

        assertEquals("UPDATING", real.getCluster(cluster.getId()).getLifecycleState());
        verify(containers, times(2)).start(any());
        real.pollReadiness();
        assertEquals("ACTIVE", real.getCluster(cluster.getId()).getLifecycleState());
    }

    @Test
    void serversAreTlsOnly() {
        List<String> command = RedisContainerManager.command("VALKEY_8_1");
        assertEquals(List.of("sh", "-c"), command.subList(0, 2));
        assertTrue(command.get(2).endsWith("exec valkey-server \"$@\""), command.get(2));
        assertEquals("0", command.get(command.indexOf("--port") + 1));
        assertEquals("6379", command.get(command.indexOf("--tls-port") + 1));
        assertEquals("no", command.get(command.indexOf("--tls-auth-clients") + 1));
    }

    @Test
    void enginesMapEachSoftwareVersion() {
        assertEquals(new RedisContainerManager.Engine(true, "8.1"), RedisContainerManager.engine("VALKEY_8_1"));
        assertEquals(new RedisContainerManager.Engine(true, "7.2"), RedisContainerManager.engine("VALKEY_7_2"));
        assertEquals(new RedisContainerManager.Engine(false, "7.0"), RedisContainerManager.engine("REDIS_7_0"));
        assertEquals(new RedisContainerManager.Engine(false, "7.0.5"), RedisContainerManager.engine("V7_0_5"));
        assertEquals("valkey-cli", RedisContainerManager.engine("VALKEY_8_1").cli());
        assertEquals("redis-server", RedisContainerManager.engine("REDIS_7_0").server());
    }
}
