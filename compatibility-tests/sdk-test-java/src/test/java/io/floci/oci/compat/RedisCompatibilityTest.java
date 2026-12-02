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

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.time.Instant;

import static io.floci.oci.compat.EmulatorFixture.TENANCY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Validates OCI Cache clusters against the real oci-java-sdk, and the cluster's server over RESP on
 * TLS, verified against the CA floci-oci serves at {@code /_floci/sidecar-ca}, as OCI Cache only
 * accepts TLS.
 */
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

    /**
     * An inline RESP PING over TLS on the port OCI Cache serves, verifying the certificate and the
     * host name; the first line of the reply.
     */
    private static String ping(String host) throws Exception {
        try (Socket plain = new Socket()) {
            plain.connect(new InetSocketAddress(host, 6379), 5000);
            SSLSocket socket = (SSLSocket) trustingSidecarCa().getSocketFactory().createSocket(plain, host, 6379, true);
            SSLParameters parameters = socket.getSSLParameters();
            parameters.setEndpointIdentificationAlgorithm("HTTPS");
            socket.setSSLParameters(parameters);
            socket.setSoTimeout(5000);
            socket.startHandshake();
            OutputStream out = socket.getOutputStream();
            out.write("PING\r\n".getBytes(StandardCharsets.UTF_8));
            out.flush();
            return new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8)).readLine();
        }
    }

    private static SSLContext trustingSidecarCa() throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            String pem = http.send(HttpRequest.newBuilder(URI.create(EmulatorFixture.ENDPOINT + "/_floci/sidecar-ca")).build(),
                    HttpResponse.BodyHandlers.ofString()).body();
            Certificate ca = CertificateFactory.getInstance("X.509")
                    .generateCertificate(new ByteArrayInputStream(pem.getBytes(StandardCharsets.US_ASCII)));
            KeyStore trust = KeyStore.getInstance(KeyStore.getDefaultType());
            trust.load(null, null);
            trust.setCertificateEntry("floci-oci-sidecar-ca", ca);
            TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            factory.init(trust);
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, factory.getTrustManagers(), null);
            return context;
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
