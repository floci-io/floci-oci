package io.floci.oci.compat;

import com.oracle.bmc.core.VirtualNetworkClient;
import com.oracle.bmc.core.model.CreateSubnetDetails;
import com.oracle.bmc.core.model.CreateVcnDetails;
import com.oracle.bmc.core.requests.CreateSubnetRequest;
import com.oracle.bmc.core.requests.CreateVcnRequest;
import com.oracle.bmc.core.requests.DeleteSubnetRequest;
import com.oracle.bmc.core.requests.DeleteVcnRequest;
import com.oracle.bmc.database.DatabaseClient;
import com.oracle.bmc.database.model.CreateDatabaseDetails;
import com.oracle.bmc.database.model.CreateDbHomeDetails;
import com.oracle.bmc.database.model.Database;
import com.oracle.bmc.database.model.DbNode;
import com.oracle.bmc.database.model.DbSystem;
import com.oracle.bmc.database.model.DbSystemOptions;
import com.oracle.bmc.database.model.LaunchDbSystemBase;
import com.oracle.bmc.database.model.LaunchDbSystemDetails;
import com.oracle.bmc.database.model.UpdateDbSystemDetails;
import com.oracle.bmc.database.requests.DbNodeActionRequest;
import com.oracle.bmc.database.requests.GetDatabaseRequest;
import com.oracle.bmc.database.requests.GetDbSystemRequest;
import com.oracle.bmc.database.requests.LaunchDbSystemRequest;
import com.oracle.bmc.database.requests.ListDatabasesRequest;
import com.oracle.bmc.database.requests.ListDbHomesRequest;
import com.oracle.bmc.database.requests.ListDbNodesRequest;
import com.oracle.bmc.database.requests.TerminateDbSystemRequest;
import com.oracle.bmc.database.requests.UpdateDbSystemRequest;
import com.oracle.bmc.database.responses.LaunchDbSystemResponse;
import com.oracle.bmc.workrequests.WorkRequestClient;
import com.oracle.bmc.workrequests.model.WorkRequest;
import com.oracle.bmc.workrequests.model.WorkRequestResource;
import com.oracle.bmc.workrequests.requests.GetWorkRequestRequest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;

import static io.floci.oci.compat.EmulatorFixture.TENANCY;
import static org.assertj.core.api.Assertions.assertThat;

/** Validates Base Database DB systems, their home, database and node against the real oci-java-sdk. */
class DbSystemCompatibilityTest {

    private static DatabaseClient database;
    private static VirtualNetworkClient network;
    private static WorkRequestClient workRequests;

    @BeforeAll
    static void setUp() {
        database = EmulatorFixture.database();
        network = EmulatorFixture.virtualNetwork();
        workRequests = EmulatorFixture.coreWorkRequests();
    }

    @AfterAll
    static void tearDown() {
        database.close();
        network.close();
        workRequests.close();
    }

    @Test
    void dbSystemLifecycle() {
        String vcnId = network.createVcn(CreateVcnRequest.builder().createVcnDetails(CreateVcnDetails.builder()
                .compartmentId(TENANCY).cidrBlocks(List.of("10.9.0.0/16")).dnsLabel("javadb").build())
                .build()).getVcn().getId();
        String subnetId = network.createSubnet(CreateSubnetRequest.builder().createSubnetDetails(
                CreateSubnetDetails.builder().compartmentId(TENANCY).vcnId(vcnId).cidrBlock("10.9.0.0/24")
                        .dnsLabel("db").build()).build()).getSubnet().getId();

        LaunchDbSystemResponse launched = database.launchDbSystem(LaunchDbSystemRequest.builder()
                .launchDbSystemDetails(LaunchDbSystemDetails.builder()
                        .compartmentId(TENANCY)
                        .availabilityDomain("FLOC:US-ASHBURN-AD-1")
                        .subnetId(subnetId)
                        .displayName("java-sdk-db-system")
                        .hostname("javadb")
                        .shape("VM.BaseDB.x86")
                        .computeModel(LaunchDbSystemBase.ComputeModel.Ecpu)
                        .computeCount(4)
                        .initialDataStorageSizeInGB(256)
                        .databaseEdition(LaunchDbSystemDetails.DatabaseEdition.StandardEdition)
                        .sshPublicKeys(List.of("ssh-rsa AAAAB3NzaC1yc2E= java"))
                        .dbSystemOptions(DbSystemOptions.builder()
                                .storageManagement(DbSystemOptions.StorageManagement.Lvm).build())
                        .dbHome(CreateDbHomeDetails.builder().dbVersion("19.0.0.0")
                                .database(CreateDatabaseDetails.builder()
                                        .dbName("JAVADB").adminPassword("JavaSdk_Db#26").build())
                                .build())
                        .build())
                .build());
        DbSystem system = launched.getDbSystem();
        String id = system.getId();
        assertThat(system.getLifecycleState()).isEqualTo(DbSystem.LifecycleState.Available);
        assertThat(system.getDomain()).isEqualTo("db.javadb.oraclevcn.com");

        WorkRequest work = workRequests.getWorkRequest(GetWorkRequestRequest.builder()
                .workRequestId(launched.getOpcWorkRequestId()).build()).getWorkRequest();
        assertThat(work.getStatus()).isEqualTo(WorkRequest.Status.Succeeded);
        assertThat(work.getResources()).extracting(WorkRequestResource::getEntityType)
                .containsExactly("dbSystem", "dbHome", "database", "node");

        String homeId = database.listDbHomes(ListDbHomesRequest.builder().compartmentId(TENANCY).dbSystemId(id)
                .build()).getItems().getFirst().getId();
        String databaseId = database.listDatabases(ListDatabasesRequest.builder().compartmentId(TENANCY)
                .dbHomeId(homeId).build()).getItems().getFirst().getId();
        Database db = database.getDatabase(GetDatabaseRequest.builder().databaseId(databaseId).build()).getDatabase();
        assertThat(db.getDbName()).isEqualTo("JAVADB");
        assertThat(db.getConnectionStrings().getCdbDefault()).startsWith("javadb.db.javadb.oraclevcn.com:1521/");

        String nodeId = database.listDbNodes(ListDbNodesRequest.builder().compartmentId(TENANCY).dbSystemId(id)
                .build()).getItems().getFirst().getId();
        assertThat(nodeAction(nodeId, "STOP")).isEqualTo(DbNode.LifecycleState.Stopped);
        assertThat(nodeAction(nodeId, "START")).isEqualTo(DbNode.LifecycleState.Available);

        DbSystem updated = database.updateDbSystem(UpdateDbSystemRequest.builder().dbSystemId(id)
                .updateDbSystemDetails(UpdateDbSystemDetails.builder().dataStorageSizeInGBs(512).build())
                .build()).getDbSystem();
        assertThat(updated.getDataStorageSizeInGBs()).isEqualTo(512);

        database.terminateDbSystem(TerminateDbSystemRequest.builder().dbSystemId(id).build());
        assertThat(database.getDbSystem(GetDbSystemRequest.builder().dbSystemId(id).build()).getDbSystem()
                .getLifecycleState()).isEqualTo(DbSystem.LifecycleState.Terminated);
        network.deleteSubnet(DeleteSubnetRequest.builder().subnetId(subnetId).build());
        network.deleteVcn(DeleteVcnRequest.builder().vcnId(vcnId).build());
    }

    private static DbNode.LifecycleState nodeAction(String nodeId, String action) {
        return database.dbNodeAction(DbNodeActionRequest.builder().dbNodeId(nodeId).action(action).build())
                .getDbNode().getLifecycleState();
    }
}
