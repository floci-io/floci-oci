package io.floci.oci.compat;

import com.oracle.bmc.loadbalancer.LoadBalancerClient;
import com.oracle.bmc.loadbalancer.model.Backend;
import com.oracle.bmc.loadbalancer.model.BackendSet;
import com.oracle.bmc.loadbalancer.model.CreateBackendDetails;
import com.oracle.bmc.loadbalancer.model.CreateBackendSetDetails;
import com.oracle.bmc.loadbalancer.model.CreateListenerDetails;
import com.oracle.bmc.loadbalancer.model.CreateLoadBalancerDetails;
import com.oracle.bmc.loadbalancer.model.HealthCheckerDetails;
import com.oracle.bmc.loadbalancer.model.LoadBalancer;
import com.oracle.bmc.loadbalancer.model.LoadBalancerShape;
import com.oracle.bmc.loadbalancer.model.ShapeDetails;
import com.oracle.bmc.loadbalancer.model.WorkRequest;
import com.oracle.bmc.loadbalancer.requests.CreateBackendRequest;
import com.oracle.bmc.loadbalancer.requests.CreateBackendSetRequest;
import com.oracle.bmc.loadbalancer.requests.CreateListenerRequest;
import com.oracle.bmc.loadbalancer.requests.CreateLoadBalancerRequest;
import com.oracle.bmc.loadbalancer.requests.DeleteLoadBalancerRequest;
import com.oracle.bmc.loadbalancer.requests.GetBackendRequest;
import com.oracle.bmc.loadbalancer.requests.GetBackendSetRequest;
import com.oracle.bmc.loadbalancer.requests.GetLoadBalancerRequest;
import com.oracle.bmc.loadbalancer.requests.GetWorkRequestRequest;
import com.oracle.bmc.loadbalancer.requests.ListLoadBalancersRequest;
import com.oracle.bmc.loadbalancer.requests.ListShapesRequest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;

import static io.floci.oci.compat.EmulatorFixture.TENANCY;
import static org.assertj.core.api.Assertions.assertThat;

/** Validates the Load Balancer management plane against the real oci-java-sdk. */
class LoadBalancerCompatibilityTest {

    private static LoadBalancerClient client;

    @BeforeAll
    static void setUp() {
        client = EmulatorFixture.loadBalancer();
    }

    @AfterAll
    static void tearDown() {
        client.close();
        CompatNetworks.deleteAll();
    }

    @Test
    void shapesAreListed() {
        List<LoadBalancerShape> shapes = client.listShapes(ListShapesRequest.builder().compartmentId(TENANCY).build())
                .getItems();
        assertThat(shapes).extracting(LoadBalancerShape::getName).contains("flexible", "100Mbps");
    }

    @Test
    void loadBalancerLifecycle() {
        String createWorkRequest = client.createLoadBalancer(CreateLoadBalancerRequest.builder()
                .createLoadBalancerDetails(CreateLoadBalancerDetails.builder()
                        .compartmentId(TENANCY)
                        .displayName("java-sdk-lb")
                        .shapeName("flexible")
                        .shapeDetails(ShapeDetails.builder()
                                .minimumBandwidthInMbps(10).maximumBandwidthInMbps(100).build())
                        .subnetIds(List.of(CompatNetworks.create(TENANCY, "java-lb").subnetId()))
                        .build())
                .build()).getOpcWorkRequestId();
        WorkRequest created = workRequest(createWorkRequest);
        assertThat(created.getLifecycleState()).isEqualTo(WorkRequest.LifecycleState.Succeeded);
        String id = created.getLoadBalancerId();

        // Every check sits inside the try, so a failure still deletes the load balancer it created.
        try {
            client.createBackendSet(CreateBackendSetRequest.builder().loadBalancerId(id)
                    .createBackendSetDetails(CreateBackendSetDetails.builder()
                            .name("web").policy("ROUND_ROBIN")
                            .healthChecker(HealthCheckerDetails.builder().protocol("HTTP").urlPath("/health").build())
                            .build())
                    .build());
            client.createBackend(CreateBackendRequest.builder().loadBalancerId(id).backendSetName("web")
                    .createBackendDetails(CreateBackendDetails.builder().ipAddress("10.0.0.3").port(8080).build())
                    .build());
            String listener = client.createListener(CreateListenerRequest.builder().loadBalancerId(id)
                    .createListenerDetails(CreateListenerDetails.builder()
                            .name("http").defaultBackendSetName("web").port(80).protocol("HTTP").build())
                    .build()).getOpcWorkRequestId();
            assertThat(workRequest(listener).getType()).isEqualTo("CreateListener");

            LoadBalancer lb = client.getLoadBalancer(GetLoadBalancerRequest.builder().loadBalancerId(id).build())
                    .getLoadBalancer();
            assertThat(lb.getLifecycleState()).isEqualTo(LoadBalancer.LifecycleState.Active);
            assertThat(lb.getListeners()).containsKey("http");
            assertThat(lb.getListeners().get("http").getPort()).isEqualTo(80);
            assertThat(lb.getBackendSets()).containsKey("web");

            BackendSet set = client.getBackendSet(GetBackendSetRequest.builder().loadBalancerId(id)
                    .backendSetName("web").build()).getBackendSet();
            assertThat(set.getHealthChecker().getRetries()).isEqualTo(3);
            Backend backend = client.getBackend(GetBackendRequest.builder().loadBalancerId(id)
                    .backendSetName("web").backendName("10.0.0.3:8080").build()).getBackend();
            assertThat(backend.getWeight()).isEqualTo(1);
            assertThat(client.listLoadBalancers(ListLoadBalancersRequest.builder().compartmentId(TENANCY).build())
                    .getItems()).extracting(LoadBalancer::getId).contains(id);
        } finally {
            String delete = client.deleteLoadBalancer(DeleteLoadBalancerRequest.builder().loadBalancerId(id).build())
                    .getOpcWorkRequestId();
            assertThat(workRequest(delete).getLifecycleState()).isEqualTo(WorkRequest.LifecycleState.Succeeded);
        }
        assertThat(client.getLoadBalancer(GetLoadBalancerRequest.builder().loadBalancerId(id).build())
                .getLoadBalancer().getLifecycleState()).isEqualTo(LoadBalancer.LifecycleState.Deleted);
    }

    private static WorkRequest workRequest(String workRequestId) {
        return client.getWorkRequest(GetWorkRequestRequest.builder().workRequestId(workRequestId).build())
                .getWorkRequest();
    }
}
