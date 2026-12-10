package io.floci.oci.compat;

import com.oracle.bmc.model.BmcException;
import com.oracle.bmc.recovery.DatabaseRecoveryClient;
import com.oracle.bmc.recovery.model.ActionType;
import com.oracle.bmc.recovery.model.CreateRecoveryServiceSubnetDetails;
import com.oracle.bmc.recovery.model.LifecycleState;
import com.oracle.bmc.recovery.model.OperationStatus;
import com.oracle.bmc.recovery.model.OperationType;
import com.oracle.bmc.recovery.model.RecoveryServiceSubnet;
import com.oracle.bmc.recovery.model.RecoveryServiceSubnetSummary;
import com.oracle.bmc.recovery.model.UpdateRecoveryServiceSubnetDetails;
import com.oracle.bmc.recovery.model.WorkRequest;
import com.oracle.bmc.recovery.model.WorkRequestResource;
import com.oracle.bmc.recovery.requests.CreateRecoveryServiceSubnetRequest;
import com.oracle.bmc.recovery.requests.DeleteRecoveryServiceSubnetRequest;
import com.oracle.bmc.recovery.requests.GetRecoveryServiceSubnetRequest;
import com.oracle.bmc.recovery.requests.GetWorkRequestRequest;
import com.oracle.bmc.recovery.requests.ListRecoveryServiceSubnetsRequest;
import com.oracle.bmc.recovery.requests.UpdateRecoveryServiceSubnetRequest;
import com.oracle.bmc.recovery.responses.CreateRecoveryServiceSubnetResponse;
import com.oracle.bmc.recovery.responses.GetRecoveryServiceSubnetResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static io.floci.oci.compat.EmulatorFixture.TENANCY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Validates the Autonomous Recovery Service subnets against the real oci-java-sdk. */
class RecoveryCompatibilityTest {

    private static DatabaseRecoveryClient client;

    @BeforeAll
    static void setUp() {
        client = EmulatorFixture.recovery();
    }

    @AfterAll
    static void tearDown() {
        client.close();
        CompatNetworks.deleteAll();
    }

    @Test
    void recoveryServiceSubnetLifecycle() {
        CompatNetworks.Network network = CompatNetworks.create(TENANCY, "java-recovery");
        CreateRecoveryServiceSubnetResponse created = client.createRecoveryServiceSubnet(
                CreateRecoveryServiceSubnetRequest.builder()
                        .createRecoveryServiceSubnetDetails(CreateRecoveryServiceSubnetDetails.builder()
                                .compartmentId(TENANCY)
                                .displayName("java-sdk-rss")
                                .vcnId(network.vcnId())
                                .subnets(List.of(network.subnetId()))
                                .freeformTags(Map.of("team", "dba"))
                                .build())
                        .build());
        String id = created.getRecoveryServiceSubnet().getId();

        // Every check sits inside the try, so a failure still deletes the subnet it created.
        try {
            assertThat(created.getEtag()).isNotBlank();
            assertThat(created.getLocation()).endsWith("/recoveryServiceSubnets/" + id)
                    .doesNotContain("/20210216/");
            assertResource(workRequest(created.getOpcWorkRequestId()), OperationType.CreateRecoveryServiceSubnet,
                    ActionType.Created, id);

            GetRecoveryServiceSubnetResponse read = client.getRecoveryServiceSubnet(
                    GetRecoveryServiceSubnetRequest.builder().recoveryServiceSubnetId(id).build());
            RecoveryServiceSubnet subnet = read.getRecoveryServiceSubnet();
            assertThat(subnet.getLifecycleState()).isEqualTo(LifecycleState.Active);
            assertThat(subnet.getVcnId()).isEqualTo(network.vcnId());
            assertThat(subnet.getSubnetId()).isEqualTo(network.subnetId());
            assertThat(subnet.getSubnets()).containsExactly(network.subnetId());
            assertThat(subnet.getFreeformTags()).containsEntry("team", "dba");
            assertThat(read.getEtag()).isEqualTo(created.getEtag());

            List<RecoveryServiceSubnetSummary> listed = client.listRecoveryServiceSubnets(
                    ListRecoveryServiceSubnetsRequest.builder()
                            .compartmentId(TENANCY)
                            .vcnId(network.vcnId())
                            .sortBy(ListRecoveryServiceSubnetsRequest.SortBy.DisplayName)
                            .build())
                    .getRecoveryServiceSubnetCollection().getItems();
            assertThat(listed).extracting(RecoveryServiceSubnetSummary::getId).containsExactly(id);

            String updateWorkRequest = client.updateRecoveryServiceSubnet(UpdateRecoveryServiceSubnetRequest.builder()
                    .recoveryServiceSubnetId(id)
                    .ifMatch(read.getEtag())
                    .updateRecoveryServiceSubnetDetails(UpdateRecoveryServiceSubnetDetails.builder()
                            .displayName("java-sdk-rss-renamed")
                            .build())
                    .build()).getOpcWorkRequestId();
            assertResource(workRequest(updateWorkRequest), OperationType.UpdateRecoveryServiceSubnet,
                    ActionType.Updated, id);
            assertThat(client.getRecoveryServiceSubnet(GetRecoveryServiceSubnetRequest.builder()
                    .recoveryServiceSubnetId(id).build()).getRecoveryServiceSubnet().getDisplayName())
                    .isEqualTo("java-sdk-rss-renamed");

            assertThatThrownBy(() -> client.createRecoveryServiceSubnet(CreateRecoveryServiceSubnetRequest.builder()
                    .createRecoveryServiceSubnetDetails(CreateRecoveryServiceSubnetDetails.builder()
                            .compartmentId(TENANCY)
                            .displayName("java-sdk-rss-second")
                            .vcnId(network.vcnId())
                            .subnets(List.of(network.subnetId()))
                            .build())
                    .build()))
                    .isInstanceOfSatisfying(BmcException.class, e -> assertThat(e.getStatusCode()).isEqualTo(409));
        } finally {
            String deleteWorkRequest = client.deleteRecoveryServiceSubnet(DeleteRecoveryServiceSubnetRequest.builder()
                    .recoveryServiceSubnetId(id).build()).getOpcWorkRequestId();
            assertResource(workRequest(deleteWorkRequest), OperationType.DeleteRecoveryServiceSubnet,
                    ActionType.Deleted, id);
        }
        assertThat(client.getRecoveryServiceSubnet(GetRecoveryServiceSubnetRequest.builder()
                .recoveryServiceSubnetId(id).build()).getRecoveryServiceSubnet().getLifecycleState())
                .isEqualTo(LifecycleState.Deleted);
    }

    private static WorkRequest workRequest(String workRequestId) {
        WorkRequest workRequest = client.getWorkRequest(GetWorkRequestRequest.builder()
                .workRequestId(workRequestId).build()).getWorkRequest();
        assertThat(workRequest.getStatus()).isEqualTo(OperationStatus.Succeeded);
        assertThat(workRequest.getTimeFinished()).isNotNull();
        return workRequest;
    }

    /** The resource Terraform reads: an entity type containing "recoveryservicesubnet" with the action. */
    private static void assertResource(WorkRequest workRequest, OperationType operationType, ActionType action,
                                       String id) {
        assertThat(workRequest.getOperationType()).isEqualTo(operationType);
        assertThat(workRequest.getResources()).singleElement().satisfies((WorkRequestResource resource) -> {
            assertThat(resource.getEntityType().toLowerCase()).contains("recoveryservicesubnet");
            assertThat(resource.getActionType()).isEqualTo(action);
            assertThat(resource.getIdentifier()).isEqualTo(id);
        });
    }
}
