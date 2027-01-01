package io.floci.oci.compat;

import com.oracle.bmc.integration.IntegrationInstanceClient;
import com.oracle.bmc.integration.model.ChangeIntegrationInstanceNetworkEndpointDetails;
import com.oracle.bmc.integration.model.CreateIntegrationInstanceDetails;
import com.oracle.bmc.integration.model.IntegrationInstance;
import com.oracle.bmc.integration.model.IntegrationInstanceSummary;
import com.oracle.bmc.integration.model.PublicEndpointDetails;
import com.oracle.bmc.integration.model.UpdateIntegrationInstanceDetails;
import com.oracle.bmc.integration.model.WorkRequest;
import com.oracle.bmc.integration.model.WorkRequestResource;
import com.oracle.bmc.integration.requests.ChangeIntegrationInstanceNetworkEndpointRequest;
import com.oracle.bmc.integration.requests.CreateIntegrationInstanceRequest;
import com.oracle.bmc.integration.requests.DeleteIntegrationInstanceRequest;
import com.oracle.bmc.integration.requests.GetIntegrationInstanceRequest;
import com.oracle.bmc.integration.requests.GetWorkRequestRequest;
import com.oracle.bmc.integration.requests.ListIntegrationInstancesRequest;
import com.oracle.bmc.integration.requests.ListWorkRequestsRequest;
import com.oracle.bmc.integration.requests.StartIntegrationInstanceRequest;
import com.oracle.bmc.integration.requests.StopIntegrationInstanceRequest;
import com.oracle.bmc.integration.requests.UpdateIntegrationInstanceRequest;
import com.oracle.bmc.integration.responses.GetIntegrationInstanceResponse;
import com.oracle.bmc.model.BmcException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static io.floci.oci.compat.EmulatorFixture.TENANCY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Validates Oracle Integration instances against the real oci-java-sdk. */
class IntegrationCompatibilityTest {

    private static IntegrationInstanceClient client;

    @BeforeAll
    static void setUp() {
        client = EmulatorFixture.integration();
    }

    @AfterAll
    static void tearDown() {
        client.close();
    }

    @Test
    void integrationInstanceLifecycle() {
        String createWorkRequest = client.createIntegrationInstance(CreateIntegrationInstanceRequest.builder()
                .createIntegrationInstanceDetails(CreateIntegrationInstanceDetails.builder()
                        .compartmentId(TENANCY)
                        .displayName("java-sdk-oic")
                        .integrationInstanceType(
                                CreateIntegrationInstanceDetails.IntegrationInstanceType.Enterprisex)
                        .shape(CreateIntegrationInstanceDetails.Shape.Development)
                        .isByol(false)
                        .messagePacks(1)
                        .domainId("ocid1.domain.oc1..javasdk")
                        .freeformTags(Map.of("team", "apps"))
                        .build())
                .build()).getOpcWorkRequestId();
        String id = workRequest(createWorkRequest).getResources().getFirst().getIdentifier();

        // Every check sits inside the try, so a failure still deletes the instance it created.
        try {
            assertResource(createWorkRequest, WorkRequest.OperationType.CreateIntegrationInstance,
                    WorkRequestResource.ActionType.Created, id);
            GetIntegrationInstanceResponse read = get(id);
            IntegrationInstance instance = read.getIntegrationInstance();
            assertThat(instance.getLifecycleState()).isEqualTo(IntegrationInstance.LifecycleState.Active);
            assertThat(instance.getIntegrationInstanceType())
                    .isEqualTo(IntegrationInstance.IntegrationInstanceType.Enterprisex);
            assertThat(instance.getShape()).isEqualTo(IntegrationInstance.Shape.Development);
            assertThat(instance.getInstanceUrl()).startsWith("https://");
            assertThat(instance.getIdcsInfo().getIdcsAppId()).isNotBlank();
            assertThat(instance.getTimeCreated()).isNotNull();
            assertThat(instance.getFreeformTags()).containsEntry("team", "apps");

            List<IntegrationInstanceSummary> listed = client.listIntegrationInstances(
                    ListIntegrationInstancesRequest.builder()
                            .compartmentId(TENANCY)
                            .displayName("java-sdk-oic")
                            .lifecycleState(ListIntegrationInstancesRequest.LifecycleState.Active)
                            .sortBy(ListIntegrationInstancesRequest.SortBy.Displayname)
                            .build()).getItems();
            assertThat(listed).extracting(IntegrationInstanceSummary::getId).containsExactly(id);

            assertResource(client.updateIntegrationInstance(UpdateIntegrationInstanceRequest.builder()
                    .integrationInstanceId(id)
                    .ifMatch(read.getEtag())
                    .updateIntegrationInstanceDetails(UpdateIntegrationInstanceDetails.builder()
                            .displayName("java-sdk-oic-renamed").messagePacks(2).build())
                    .build()).getOpcWorkRequestId(), WorkRequest.OperationType.UpdateIntegrationInstance,
                    WorkRequestResource.ActionType.Updated, id);
            assertThat(get(id).getIntegrationInstance().getDisplayName()).isEqualTo("java-sdk-oic-renamed");
            assertThat(get(id).getIntegrationInstance().getMessagePacks()).isEqualTo(2);

            client.changeIntegrationInstanceNetworkEndpoint(ChangeIntegrationInstanceNetworkEndpointRequest.builder()
                    .integrationInstanceId(id)
                    .changeIntegrationInstanceNetworkEndpointDetails(
                            ChangeIntegrationInstanceNetworkEndpointDetails.builder()
                                    .networkEndpointDetails(PublicEndpointDetails.builder()
                                            .allowlistedHttpIps(List.of("192.0.2.0/24")).build())
                                    .build())
                    .build());
            assertThat(get(id).getIntegrationInstance().getNetworkEndpointDetails())
                    .isInstanceOfSatisfying(PublicEndpointDetails.class, endpoint ->
                            assertThat(endpoint.getAllowlistedHttpIps()).containsExactly("192.0.2.0/24"));

            assertResource(client.stopIntegrationInstance(StopIntegrationInstanceRequest.builder()
                    .integrationInstanceId(id).build()).getOpcWorkRequestId(),
                    WorkRequest.OperationType.StopIntegrationInstance,
                    WorkRequestResource.ActionType.Updated, id);
            assertThat(get(id).getIntegrationInstance().getLifecycleState())
                    .isEqualTo(IntegrationInstance.LifecycleState.Inactive);
            assertResource(client.startIntegrationInstance(StartIntegrationInstanceRequest.builder()
                    .integrationInstanceId(id).build()).getOpcWorkRequestId(),
                    WorkRequest.OperationType.StartIntegrationInstance,
                    WorkRequestResource.ActionType.Updated, id);
            assertThat(client.listWorkRequests(ListWorkRequestsRequest.builder()
                    .compartmentId(TENANCY).integrationInstanceId(id).build()).getItems()).hasSize(5);

            assertThatThrownBy(() -> client.updateIntegrationInstance(UpdateIntegrationInstanceRequest.builder()
                    .integrationInstanceId(id)
                    .ifMatch(read.getEtag())
                    .updateIntegrationInstanceDetails(UpdateIntegrationInstanceDetails.builder()
                            .displayName("stale").build())
                    .build()))
                    .isInstanceOfSatisfying(BmcException.class, e -> assertThat(e.getStatusCode()).isEqualTo(412));
        } finally {
            assertResource(client.deleteIntegrationInstance(DeleteIntegrationInstanceRequest.builder()
                    .integrationInstanceId(id).build()).getOpcWorkRequestId(),
                    WorkRequest.OperationType.DeleteIntegrationInstance,
                    WorkRequestResource.ActionType.Deleted, id);
        }
        assertThatThrownBy(() -> get(id))
                .isInstanceOfSatisfying(BmcException.class, e -> assertThat(e.getStatusCode()).isEqualTo(404));
    }

    private static GetIntegrationInstanceResponse get(String id) {
        return client.getIntegrationInstance(GetIntegrationInstanceRequest.builder()
                .integrationInstanceId(id).build());
    }

    private static WorkRequest workRequest(String workRequestId) {
        WorkRequest workRequest = client.getWorkRequest(GetWorkRequestRequest.builder()
                .workRequestId(workRequestId).build()).getWorkRequest();
        assertThat(workRequest.getStatus()).isEqualTo(WorkRequest.Status.Succeeded);
        assertThat(workRequest.getTimeFinished()).isNotNull();
        return workRequest;
    }

    /** The resource Terraform reads: an entity type containing "integration" with the action. */
    private static void assertResource(String workRequestId, WorkRequest.OperationType operationType,
                                       WorkRequestResource.ActionType action, String id) {
        WorkRequest workRequest = workRequest(workRequestId);
        assertThat(workRequest.getOperationType()).isEqualTo(operationType);
        assertThat(workRequest.getResources()).singleElement().satisfies((WorkRequestResource resource) -> {
            assertThat(resource.getEntityType().toLowerCase()).contains("integration");
            assertThat(resource.getActionType()).isEqualTo(action);
            assertThat(resource.getIdentifier()).isEqualTo(id);
        });
    }
}
