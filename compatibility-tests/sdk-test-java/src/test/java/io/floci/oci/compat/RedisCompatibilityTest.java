package io.floci.oci.compat;

import com.oracle.bmc.model.BmcException;
import com.oracle.bmc.redis.RedisClusterClient;
import com.oracle.bmc.redis.model.ActionType;
import com.oracle.bmc.redis.model.CreateRedisClusterDetails;
import com.oracle.bmc.redis.model.OperationStatus;
import com.oracle.bmc.redis.model.RedisCluster;
import com.oracle.bmc.redis.model.UpdateRedisClusterDetails;
import com.oracle.bmc.redis.model.WorkRequest;
import com.oracle.bmc.redis.requests.CreateRedisClusterRequest;
import com.oracle.bmc.redis.requests.DeleteRedisClusterRequest;
import com.oracle.bmc.redis.requests.GetRedisClusterRequest;
import com.oracle.bmc.redis.requests.GetWorkRequestRequest;
import com.oracle.bmc.redis.requests.ListRedisClusterNodesRequest;
import com.oracle.bmc.redis.requests.ListRedisClustersRequest;
import com.oracle.bmc.redis.requests.UpdateRedisClusterRequest;
import com.oracle.bmc.redis.responses.CreateRedisClusterResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;

import static io.floci.oci.compat.EmulatorFixture.TENANCY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Validates OCI Cache clusters against the real oci-java-sdk, and the cluster's server over RESP. */
class RedisCompatibilityTest {

    private static final Duration TIMEOUT = Duration.ofMinutes(5);

    private static RedisClusterClient clusters;

    @BeforeAll
    static void setUp() {
        clusters = EmulatorFixture.redisClusters();
    }

    @AfterAll
    static void tearDown() {
        clusters.close();
    }

    @Test
    void clusterLifecycle() throws Exception {
        CreateRedisClusterResponse created = clusters.createRedisCluster(CreateRedisClusterRequest.builder()
                .createRedisClusterDetails(CreateRedisClusterDetails.builder()
                        .compartmentId(TENANCY)
                        .displayName("java-sdk-cache")
                        .nodeCount(1)
                        .nodeMemoryInGBs(2.0f)
                        .softwareVersion(RedisCluster.SoftwareVersion.Valkey81)
                        .subnetId(CompatNetworks.create(TENANCY, "java-redis").subnetId())
                        .build())
                .build());
        String id = created.getRedisCluster().getId();

        // Every check sits inside the try, so a failure still deletes the cluster it created.
        try {
            assertThat(created.getOpcWorkRequestId()).isNotBlank();
            assertThat(created.getEtag()).isNotBlank();
            assertThat(created.getRedisCluster().getSoftwareVersion()).isEqualTo(RedisCluster.SoftwareVersion.Valkey81);

            WorkRequest workRequest = awaitWorkRequest(created.getOpcWorkRequestId());
            assertThat(workRequest.getStatus()).isEqualTo(OperationStatus.Succeeded);
            assertThat(workRequest.getResources().get(0).getEntityType()).containsIgnoringCase("cluster");
            assertThat(workRequest.getResources().get(0).getActionType()).isEqualTo(ActionType.Created);
            assertThat(workRequest.getResources().get(0).getIdentifier()).isEqualTo(id);

            RedisCluster active = get(id);
            assertThat(active.getLifecycleState()).isEqualTo(RedisCluster.LifecycleState.Active);
            assertThat(active.getClusterMode()).isEqualTo(RedisCluster.ClusterMode.Nonsharded);
            assertThat(active.getNodeCollection().getItems()).hasSize(1);
            assertThat(clusters.listRedisClusters(ListRedisClustersRequest.builder().compartmentId(TENANCY).build())
                    .getRedisClusterCollection().getItems()).extracting(summary -> summary.getId()).contains(id);
            assertThat(clusters.listRedisClusterNodes(ListRedisClusterNodesRequest.builder().redisClusterId(id).build())
                    .getRedisNodeCollection().getItems()).extracting(node -> node.getRedisClusterId()).containsOnly(id);

            assertThat(ping(active.getPrimaryFqdn())).isEqualTo("+PONG");

            String update = clusters.updateRedisCluster(UpdateRedisClusterRequest.builder().redisClusterId(id)
                    .updateRedisClusterDetails(UpdateRedisClusterDetails.builder().displayName("java-sdk-cache-2")
                            .build())
                    .build()).getOpcWorkRequestId();
            assertThat(awaitWorkRequest(update).getStatus()).isEqualTo(OperationStatus.Succeeded);
            assertThat(get(id).getDisplayName()).isEqualTo("java-sdk-cache-2");
        } finally {
            String delete = clusters.deleteRedisCluster(DeleteRedisClusterRequest.builder().redisClusterId(id).build())
                    .getOpcWorkRequestId();
            awaitWorkRequest(delete);
        }
        assertThatThrownBy(() -> get(id))
                .isInstanceOf(BmcException.class)
                .satisfies(error -> assertThat(((BmcException) error).getStatusCode()).isEqualTo(404));
    }

    /** An inline RESP PING on the port OCI Cache serves, the first line of the reply. */
    private static String ping(String host) throws Exception {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, 6379), 5000);
            socket.setSoTimeout(5000);
            OutputStream out = socket.getOutputStream();
            out.write("PING\r\n".getBytes(StandardCharsets.UTF_8));
            out.flush();
            return new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8)).readLine();
        }
    }

    private static RedisCluster get(String id) {
        return clusters.getRedisCluster(GetRedisClusterRequest.builder().redisClusterId(id).build()).getRedisCluster();
    }

    private static WorkRequest awaitWorkRequest(String workRequestId) throws InterruptedException {
        Instant deadline = Instant.now().plus(TIMEOUT);
        WorkRequest workRequest = null;
        while (Instant.now().isBefore(deadline)) {
            workRequest = clusters.getWorkRequest(GetWorkRequestRequest.builder()
                    .workRequestId(workRequestId).build()).getWorkRequest();
            if (workRequest.getStatus() != OperationStatus.InProgress
                    && workRequest.getStatus() != OperationStatus.Accepted) {
                return workRequest;
            }
            Thread.sleep(1000);
        }
        return workRequest;
    }
}
