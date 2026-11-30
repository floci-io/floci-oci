package io.floci.oci.compat;

import com.oracle.bmc.apigateway.DeploymentClient;
import com.oracle.bmc.apigateway.GatewayClient;
import com.oracle.bmc.apigateway.WorkRequestsClient;
import com.oracle.bmc.apigateway.model.ApiSpecification;
import com.oracle.bmc.apigateway.model.ApiSpecificationRoute;
import com.oracle.bmc.apigateway.model.CreateDeploymentDetails;
import com.oracle.bmc.apigateway.model.CreateGatewayDetails;
import com.oracle.bmc.apigateway.model.Deployment;
import com.oracle.bmc.apigateway.model.DeploymentSummary;
import com.oracle.bmc.apigateway.model.Gateway;
import com.oracle.bmc.apigateway.model.GatewaySummary;
import com.oracle.bmc.apigateway.model.StockResponseBackend;
import com.oracle.bmc.apigateway.model.WorkRequest;
import com.oracle.bmc.apigateway.model.WorkRequestResource;
import com.oracle.bmc.apigateway.requests.CreateDeploymentRequest;
import com.oracle.bmc.apigateway.requests.CreateGatewayRequest;
import com.oracle.bmc.apigateway.requests.DeleteDeploymentRequest;
import com.oracle.bmc.apigateway.requests.DeleteGatewayRequest;
import com.oracle.bmc.apigateway.requests.GetDeploymentRequest;
import com.oracle.bmc.apigateway.requests.GetGatewayRequest;
import com.oracle.bmc.apigateway.requests.GetWorkRequestRequest;
import com.oracle.bmc.apigateway.requests.ListDeploymentsRequest;
import com.oracle.bmc.apigateway.requests.ListGatewaysRequest;
import com.oracle.bmc.apigateway.responses.CreateGatewayResponse;
import com.oracle.bmc.model.BmcException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;

import static io.floci.oci.compat.EmulatorFixture.TENANCY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Validates API Gateway gateways and deployments against the real oci-java-sdk. The data plane is
 * checked by the Python, CLI and Terraform suites, which can set the gateway hostname as Host.
 */
class ApiGatewayCompatibilityTest {

    private static GatewayClient gateways;
    private static DeploymentClient deployments;
    private static WorkRequestsClient workRequests;
    private static CompatNetworks.Network network;

    @BeforeAll
    static void setUp() {
        gateways = EmulatorFixture.apiGateways();
        deployments = EmulatorFixture.apiDeployments();
        workRequests = EmulatorFixture.apiGatewayWorkRequests();
        network = CompatNetworks.create(TENANCY, "java-apigw");
    }

    @AfterAll
    static void tearDown() {
        gateways.close();
        deployments.close();
        workRequests.close();
        CompatNetworks.deleteAll();
    }

    @Test
    void gatewayAndDeploymentLifecycle() {
        CreateGatewayResponse created = gateways.createGateway(CreateGatewayRequest.builder()
                .createGatewayDetails(CreateGatewayDetails.builder()
                        .compartmentId(TENANCY)
                        .endpointType(Gateway.EndpointType.Public)
                        .subnetId(network.subnetId())
                        .displayName("java-compat-gateway")
                        .build())
                .build());
        Gateway gateway = created.getGateway();
        assertThat(gateway.getLifecycleState()).isEqualTo(Gateway.LifecycleState.Active);
        assertThat(gateway.getHostname()).endsWith(".apigateway.us-ashburn-1.oci.localhost.floci.io");
        assertThat(created.getEtag()).isNotBlank();

        WorkRequest workRequest = workRequests.getWorkRequest(GetWorkRequestRequest.builder()
                .workRequestId(created.getOpcWorkRequestId()).build()).getWorkRequest();
        assertThat(workRequest.getStatus()).isEqualTo(WorkRequest.Status.Succeeded);
        WorkRequestResource resource = workRequest.getResources().get(0);
        assertThat(resource.getEntityType()).isEqualTo("gateway");
        assertThat(resource.getActionType()).isEqualTo(WorkRequestResource.ActionType.Created);
        assertThat(resource.getIdentifier()).isEqualTo(gateway.getId());

        Deployment deployment = deployments.createDeployment(CreateDeploymentRequest.builder()
                .createDeploymentDetails(CreateDeploymentDetails.builder()
                        .gatewayId(gateway.getId())
                        .compartmentId(TENANCY)
                        .pathPrefix("/java")
                        .specification(ApiSpecification.builder()
                                .routes(List.of(ApiSpecificationRoute.builder()
                                        .path("/hello")
                                        .methods(List.of(ApiSpecificationRoute.Methods.Get))
                                        .backend(StockResponseBackend.builder()
                                                .status(200).body("hello from java").build())
                                        .build()))
                                .build())
                        .build())
                .build()).getDeployment();
        try {
            assertThat(deployment.getEndpoint()).contains(gateway.getHostname()).endsWith("/java");
            Deployment fetched = deployments.getDeployment(GetDeploymentRequest.builder()
                    .deploymentId(deployment.getId()).build()).getDeployment();
            assertThat(fetched.getSpecification().getRoutes().get(0).getBackend())
                    .isInstanceOfSatisfying(StockResponseBackend.class,
                            backend -> assertThat(backend.getBody()).isEqualTo("hello from java"));

            List<DeploymentSummary> listed = deployments.listDeployments(ListDeploymentsRequest.builder()
                    .compartmentId(TENANCY).gatewayId(gateway.getId()).build()).getDeploymentCollection().getItems();
            assertThat(listed).extracting(DeploymentSummary::getId).containsExactly(deployment.getId());
            List<GatewaySummary> listedGateways = gateways.listGateways(ListGatewaysRequest.builder()
                    .compartmentId(TENANCY).build()).getGatewayCollection().getItems();
            assertThat(listedGateways).extracting(GatewaySummary::getId).contains(gateway.getId());
        } finally {
            deployments.deleteDeployment(DeleteDeploymentRequest.builder().deploymentId(deployment.getId()).build());
            gateways.deleteGateway(DeleteGatewayRequest.builder().gatewayId(gateway.getId()).build());
        }
        assertThat(gateways.getGateway(GetGatewayRequest.builder().gatewayId(gateway.getId()).build())
                .getGateway().getLifecycleState()).isEqualTo(Gateway.LifecycleState.Deleted);
    }

    @Test
    void anUnknownGatewayIsNotFound() {
        assertThatThrownBy(() -> gateways.getGateway(GetGatewayRequest.builder()
                .gatewayId("ocid1.apigateway.oc1.iad.doesnotexist").build()))
                .isInstanceOfSatisfying(BmcException.class, e -> {
                    assertThat(e.getStatusCode()).isEqualTo(404);
                    assertThat(e.getServiceCode()).isEqualTo("NotAuthorizedOrNotFound");
                });
    }
}
