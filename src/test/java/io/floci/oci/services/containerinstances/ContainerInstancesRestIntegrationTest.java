package io.floci.oci.services.containerinstances;

import io.floci.oci.testing.TestCompartments;
import io.floci.oci.testing.TestNetworks;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;

@QuarkusTest
class ContainerInstancesRestIntegrationTest {

    private static final String AD = "Floc:US-ASHBURN-AD-1";

    private static String compartment;
    private static TestNetworks.Network network;

    @BeforeEach
    void createNetwork() {
        if (compartment == null) {
            compartment = TestCompartments.create("itcontainerinstances");
            network = TestNetworks.create(compartment);
        }
    }

    private static Map<String, Object> details(String name) {
        Map<String, Object> details = new HashMap<>();
        details.put("compartmentId", compartment);
        details.put("availabilityDomain", AD);
        details.put("displayName", name);
        details.put("shape", "CI.Standard.E4.Flex");
        details.put("shapeConfig", Map.of("ocpus", 1, "memoryInGBs", 4));
        details.put("containers", List.of(Map.of("imageUrl", "busybox:1.36", "displayName", "web",
                "arguments", List.of("httpd", "-f"),
                "healthChecks", List.of(Map.of("healthCheckType", "HTTP", "path", "/", "port", 80)),
                "volumeMounts", List.of(Map.of("volumeName", "scratch", "mountPath", "/data")))));
        details.put("volumes", List.of(Map.of("name", "scratch", "volumeType", "EMPTYDIR")));
        details.put("vnics", List.of(Map.of("subnetId", network.subnetId(), "nsgIds", List.of(network.nsgId()),
                "hostnameLabel", "web")));
        return details;
    }

    private static Response create(String name) {
        return given().contentType("application/json").body(details(name))
            .when().post("/20210415/containerInstances")
            .then().statusCode(200).extract().response();
    }

    @Test
    void createReturnsTheInstanceWithItsEtagAndACreatedWorkRequest() {
        Response created = given().contentType("application/json").body(details("it-create"))
            .when().post("/20210415/containerInstances")
            .then()
                .statusCode(200)
                .header("opc-request-id", notNullValue())
                .header("etag", notNullValue())
                .header("opc-work-request-id", notNullValue())
                .body("id", startsWith("ocid1.computecontainerinstance."))
                .body("lifecycleState", equalTo("ACTIVE"))
                .body("availabilityDomain", equalTo(AD))
                .body("faultDomain", equalTo("FAULT-DOMAIN-1"))
                .body("containerCount", equalTo(1))
                .body("containers[0].displayName", equalTo("web"))
                .body("vnics[0].vnicId", startsWith("ocid1.vnic."))
                .body("shapeConfig.ocpus", equalTo(1.0f))
                .body("shapeConfig.memoryInGBs", equalTo(4.0f))
                .body("shapeConfig.processorDescription", notNullValue())
                .body("containerRestartPolicy", equalTo("ALWAYS"))
                .body("volumes[0].backingStore", equalTo("EPHEMERAL_STORAGE"))
                .body("volumeCount", equalTo(1))
                .extract().response();

        given().when().get("/20210415/workRequests/" + created.header("opc-work-request-id"))
            .then().statusCode(200)
                .body("operationType", equalTo("CREATE_CONTAINER_INSTANCE"))
                .body("status", equalTo("SUCCEEDED"))
                .body("resources[0].entityType", equalTo("containerInstance"))
                .body("resources[0].actionType", equalTo("CREATED"))
                .body("resources[0].identifier", equalTo(created.path("id")))
                .body("$", not(hasKey("errors")));
    }

    @Test
    void theContainerAndTheVnicReadBackWhatWasSent() {
        Response created = create("it-readback");
        String containerId = created.path("containers[0].containerId");
        String vnicId = created.path("vnics[0].vnicId");

        given().when().get("/20210415/containers/" + containerId)
            .then().statusCode(200)
                .header("etag", notNullValue())
                .body("containerInstanceId", equalTo(created.path("id")))
                .body("imageUrl", equalTo("busybox:1.36"))
                .body("arguments", contains("httpd", "-f"))
                .body("volumeMounts[0].mountPath", equalTo("/data"))
                .body("healthChecks[0].healthCheckType", equalTo("HTTP"))
                .body("healthChecks[0].status", equalTo("UNKNOWN"))
                .body("healthChecks[0].failureAction", equalTo("KILL"))
                .body("healthChecks[0]", not(hasKey("statusDetails")))
                .body("isResourcePrincipalDisabled", equalTo(false))
                .body("lifecycleState", equalTo("ACTIVE"));

        given().when().get("/20160918/vnics/" + vnicId)
            .then().statusCode(200)
                .header("etag", notNullValue())
                .body("subnetId", equalTo(network.subnetId()))
                .body("availabilityDomain", equalTo(AD))
                .body("hostnameLabel", equalTo("web"))
                .body("nsgIds", contains(network.nsgId()))
                .body("privateIp", startsWith("10.0.0."))
                .body("isPrimary", equalTo(true))
                .body("skipSourceDestCheck", equalTo(false))
                .body("lifecycleState", equalTo("AVAILABLE"))
                .body("$", not(hasKey("publicIp")))
                .body("$", not(hasKey("vcnId")))
                .body("$", not(hasKey("resourceId")));

        given().when().get("/20160918/networkSecurityGroups/" + network.nsgId() + "/vnics")
            .then().statusCode(200)
                .body("vnicId", hasItem(vnicId));
    }

    @Test
    void theNsgListsTheInstanceVnicWithTheInstanceAsItsResource() {
        Response created = create("it-nsg-vnic");
        String vnicId = created.path("vnics[0].vnicId");

        given().when().get("/20160918/networkSecurityGroups/" + network.nsgId() + "/vnics")
            .then().statusCode(200)
                .header("opc-request-id", notNullValue())
                .body("find { it.vnicId == '" + vnicId + "' }.resourceId", equalTo(created.path("id")))
                .body("find { it.vnicId == '" + vnicId + "' }.timeAssociated", notNullValue());
    }

    @Test
    void listsAreItemCollections() {
        String id = create("it-list").path("id");

        given().queryParam("compartmentId", compartment).queryParam("displayName", "it-list")
            .when().get("/20210415/containerInstances")
            .then().statusCode(200)
                .body("items", hasSize(1))
                .body("items[0].id", equalTo(id))
                .body("items[0]", not(hasKey("containers")))
                .body("items[0]", not(hasKey("vnics")));

        given().queryParam("compartmentId", compartment).queryParam("containerInstanceId", id)
            .when().get("/20210415/containers")
            .then().statusCode(200)
                .body("items", hasSize(1))
                .body("items[0]", not(hasKey("arguments")));

        given().queryParam("compartmentId", compartment)
            .when().get("/20210415/containerInstanceShapes")
            .then().statusCode(200)
                .body("items.name", hasItems("CI.Standard.E4.Flex", "CI.Standard.A1.Flex"))
                .body("items.name", not(hasItem("CI.Standard.E5.Flex")))
                .body("items[0].ocpuOptions.max", notNullValue());

        given().queryParam("compartmentId", compartment).queryParam("resourceId", id)
            .when().get("/20210415/workRequests")
            .then().statusCode(200)
                .body("items[0].resources[0].identifier", equalTo(id));
    }

    @Test
    void actionsAnswer202WithAWorkRequest() {
        Response created = create("it-actions");
        String id = created.path("id");

        given().contentType("application/json").body(Map.of("displayName", "it-actions-renamed"))
            .when().put("/20210415/containerInstances/" + id)
            .then().statusCode(202).header("opc-work-request-id", notNullValue());

        given().when().post("/20210415/containerInstances/" + id + "/actions/stop")
            .then().statusCode(202).header("opc-work-request-id", notNullValue());
        given().when().get("/20210415/containerInstances/" + id)
            .then().statusCode(200)
                .body("displayName", equalTo("it-actions-renamed"))
                .body("lifecycleState", equalTo("INACTIVE"));

        given().when().post("/20210415/containerInstances/" + id + "/actions/stop")
            .then().statusCode(409).body("code", equalTo("IncorrectState"));

        given().when().post("/20210415/containerInstances/" + id + "/actions/start")
            .then().statusCode(202);
        given().when().post("/20210415/containerInstances/" + id + "/actions/restart")
            .then().statusCode(202);

        given().contentType("application/json").body(Map.of("displayName", "renamed-container"))
            .when().put("/20210415/containers/" + created.path("containers[0].containerId"))
            .then().statusCode(202).header("opc-work-request-id", notNullValue());

        given().when().post("/20210415/containers/" + created.path("containers[0].containerId")
                + "/actions/retrieveLogs")
            .then().statusCode(200).contentType(startsWith("text/plain"));

        String vnicId = created.path("vnics[0].vnicId");
        given().when().delete("/20210415/containerInstances/" + id)
            .then().statusCode(202).header("opc-work-request-id", notNullValue());
        given().when().get("/20210415/containerInstances/" + id)
            .then().statusCode(200).body("lifecycleState", equalTo("DELETED"));
        given().when().get("/20160918/vnics/" + vnicId)
            .then().statusCode(404).body("code", equalTo("NotAuthorizedOrNotFound"));
    }

    @Test
    void aSubnetWithAContainerInstanceCannotBeDeleted() {
        String subnet = TestNetworks.subnet(compartment, network.vcnId(), "10.0.5.0/24");
        Map<String, Object> d = details("it-subnet");
        d.put("vnics", List.of(Map.of("subnetId", subnet)));
        String id = given().contentType("application/json").body(d)
            .when().post("/20210415/containerInstances")
            .then().statusCode(200).extract().path("id");

        given().when().delete("/20160918/subnets/" + subnet)
            .then().statusCode(409).body("code", equalTo("Conflict"));

        given().when().delete("/20210415/containerInstances/" + id).then().statusCode(202);
        given().when().delete("/20160918/subnets/" + subnet).then().statusCode(204);
    }

    @Test
    void aNetworkSecurityGroupWithAContainerInstanceCannotBeDeleted() {
        String nsg = given().contentType("application/json")
                .body(Map.of("compartmentId", compartment, "vcnId", network.vcnId(), "displayName", "it-nsg"))
            .when().post("/20160918/networkSecurityGroups")
            .then().statusCode(200).extract().path("id");
        Map<String, Object> d = details("it-nsg");
        d.put("vnics", List.of(Map.of("subnetId", network.subnetId(), "nsgIds", List.of(nsg))));
        String id = given().contentType("application/json").body(d)
            .when().post("/20210415/containerInstances")
            .then().statusCode(200).extract().path("id");

        given().when().delete("/20160918/networkSecurityGroups/" + nsg)
            .then().statusCode(409)
                .header("opc-request-id", notNullValue())
                .body("code", equalTo("Conflict"))
                .body("message", equalTo("Network security group " + nsg + " still contains VNICs."));

        given().when().delete("/20210415/containerInstances/" + id).then().statusCode(202);
        given().when().delete("/20160918/networkSecurityGroups/" + nsg)
            .then().statusCode(204)
                .header("opc-request-id", notNullValue());
    }

    @Test
    void unknownReferencesAndBadInputAreRejected() {
        Map<String, Object> d = details("it-bad");
        d.put("vnics", List.of(Map.of("subnetId", "ocid1.subnet.oc1.iad.doesnotexist")));
        given().contentType("application/json").body(d)
            .when().post("/20210415/containerInstances")
            .then().statusCode(400)
                .header("opc-request-id", notNullValue())
                .body("code", equalTo("RelatedResourceNotAuthorizedOrNotFound"));

        Map<String, Object> badShape = details("it-bad");
        badShape.put("shape", "VM.Standard.E4.Flex");
        given().contentType("application/json").body(badShape)
            .when().post("/20210415/containerInstances")
            .then().statusCode(400).body("code", equalTo("InvalidParameter"));

        Map<String, Object> badCheck = details("it-bad");
        badCheck.put("containers", List.of(Map.of("imageUrl", "busybox:1.36", "healthChecks",
                List.of(Map.of("healthCheckType", "TCP", "port", 80, "intervalInSeconds", 0)))));
        given().contentType("application/json").body(badCheck)
            .when().post("/20210415/containerInstances")
            .then().statusCode(400)
                .body("code", equalTo("InvalidParameter"))
                .body("message", equalTo("containers.healthChecks.intervalInSeconds must be a whole number of at least 1: 0"));

        given().when().get("/20210415/containerInstances/ocid1.computecontainerinstance.oc1.iad.missing")
            .then().statusCode(404)
                .body("code", equalTo("NotAuthorizedOrNotFound"));
    }

    @Test
    void theSecurityContextsAndDnsConfigReadBackAsTheSdkModelsThem() {
        Map<String, Object> d = details("it-security");
        d.put("securityContext", Map.of("securityContextType", "LINUX", "fsGroup", 3000));
        d.put("dnsConfig", Map.of("nameservers", List.of("10.0.0.2"), "searches", List.of("corp.example"),
                "options", List.of("ndots:2")));
        d.put("containers", List.of(Map.of("imageUrl", "busybox:1.36", "securityContext", Map.of(
                "securityContextType", "LINUX", "runAsUser", 1000, "runAsGroup", 2000,
                "isRootFileSystemReadonly", true,
                "capabilities", Map.of("dropCapabilities", List.of("ALL"))))));
        Response created = given().contentType("application/json").body(d)
            .when().post("/20210415/containerInstances")
            .then().statusCode(200)
                .body("securityContext.securityContextType", equalTo("LINUX"))
                .body("securityContext.fsGroup", equalTo(3000))
                .body("dnsConfig.nameservers", contains("10.0.0.2"))
                .body("dnsConfig.searches", contains("corp.example"))
                .body("dnsConfig.options", contains("ndots:2"))
                .extract().response();

        given().when().get("/20210415/containers/" + created.path("containers[0].containerId"))
            .then().statusCode(200)
                .body("securityContext.securityContextType", equalTo("LINUX"))
                .body("securityContext.runAsUser", equalTo(1000))
                .body("securityContext.runAsGroup", equalTo(2000))
                .body("securityContext.isRootFileSystemReadonly", equalTo(true))
                .body("securityContext.capabilities.dropCapabilities", contains("ALL"));

        Map<String, Object> groupOnly = details("it-security-bad");
        groupOnly.put("containers", List.of(Map.of("imageUrl", "busybox:1.36",
                "securityContext", Map.of("securityContextType", "LINUX", "runAsGroup", 2000))));
        given().contentType("application/json").body(groupOnly)
            .when().post("/20210415/containerInstances")
            .then().statusCode(400)
                .header("opc-request-id", notNullValue())
                .body("code", equalTo("InvalidParameter"))
                .body("message", equalTo("containers.securityContext.runAsUser must be provided if runAsGroup is provided"));
    }

    @Test
    void aFileStorageVolumeReadsBackAsAContainerOciFssVolume() {
        Map<String, Object> d = details("it-fss");
        d.put("volumes", List.of(Map.of("name", "shared", "volumeType", "OCI_FSS_FILE_SYSTEM",
                "mountTarget", Map.of("ociFssMountTargetType", "OCID", "id", "ocid1.mounttarget.oc1.iad.it"),
                "export", Map.of("ociFssExportType", "OCID", "id", "ocid1.export.oc1.iad.it"),
                "security", Map.of("auth", "SYS", "isEncryptedInTransit", false),
                "subnetId", network.subnetId())));
        d.put("containers", List.of(Map.of("imageUrl", "busybox:1.36",
                "volumeMounts", List.of(Map.of("volumeName", "shared", "mountPath", "/mnt/fss")))));
        Response created = given().contentType("application/json").body(d)
            .when().post("/20210415/containerInstances")
            .then().statusCode(200)
                .body("volumes[0].volumeType", equalTo("OCI_FSS_FILE_SYSTEM"))
                .body("volumes[0].mountTarget.ociFssMountTargetType", equalTo("OCID"))
                .body("volumes[0].mountTarget.id", equalTo("ocid1.mounttarget.oc1.iad.it"))
                .body("volumes[0].export.ociFssExportType", equalTo("OCID"))
                .body("volumes[0].export.id", equalTo("ocid1.export.oc1.iad.it"))
                .body("volumes[0].security.auth", equalTo("SYS"))
                .body("volumes[0].subnetId", equalTo(network.subnetId()))
                .extract().response();

        given().when().get("/20210415/containerInstances/" + created.path("id"))
            .then().statusCode(200).body("volumes[0].export.id", equalTo("ocid1.export.oc1.iad.it"));

        Map<String, Object> noExport = details("it-fss-bad");
        noExport.put("volumes", List.of(Map.of("name", "shared", "volumeType", "OCI_FSS_FILE_SYSTEM",
                "mountTarget", Map.of("ociFssMountTargetType", "OCID", "id", "ocid1.mounttarget.oc1.iad.it"))));
        noExport.put("containers", List.of(Map.of("imageUrl", "busybox:1.36")));
        given().contentType("application/json").body(noExport)
            .when().post("/20210415/containerInstances")
            .then().statusCode(400)
                .header("opc-request-id", notNullValue())
                .body("code", equalTo("MissingParameter"))
                .body("message", equalTo("Missing required parameter: volumes.export"));
    }

    @Test
    void aReservedPrivateIpOrAnotherVcnsGroupIsRejected() {
        Map<String, Object> router = details("it-reserved");
        router.put("vnics", List.of(Map.of("subnetId", network.subnetId(), "privateIp", "10.0.0.1")));
        given().contentType("application/json").body(router)
            .when().post("/20210415/containerInstances")
            .then().statusCode(400)
                .header("opc-request-id", notNullValue())
                .body("code", equalTo("InvalidParameter"))
                .body("message", containsString("reserved"));

        String otherCompartment = TestCompartments.create("itciothervcn");
        TestNetworks.Network other = TestNetworks.create(otherCompartment);
        Map<String, Object> foreign = details("it-foreign-nsg");
        foreign.put("vnics", List.of(Map.of("subnetId", network.subnetId(), "nsgIds", List.of(other.nsgId()))));
        given().contentType("application/json").body(foreign)
            .when().post("/20210415/containerInstances")
            .then().statusCode(400)
                .header("opc-request-id", notNullValue())
                .body("code", equalTo("InvalidParameter"))
                .body("message", equalTo("nsgIds " + other.nsgId() + " belongs to another VCN"));

        String vnicId = create("it-foreign-nsg-update").path("vnics[0].vnicId");
        given().contentType("application/json").body(Map.of("nsgIds", List.of(other.nsgId())))
            .when().put("/20160918/vnics/" + vnicId)
            .then().statusCode(400)
                .header("opc-request-id", notNullValue())
                .body("code", equalTo("InvalidParameter"));
    }

    @Test
    void updateVnicChangesItsNamesAndChecksIfMatch() {
        String vnicId = create("it-vnic").path("vnics[0].vnicId");
        String etag = given().when().get("/20160918/vnics/" + vnicId).then().statusCode(200).extract().header("etag");

        given().contentType("application/json").header("if-match", "stale").body(Map.of("displayName", "x"))
            .when().put("/20160918/vnics/" + vnicId)
            .then().statusCode(412);
        given().contentType("application/json").header("if-match", etag)
                .body(Map.of("displayName", "renamed-vnic", "skipSourceDestCheck", true))
            .when().put("/20160918/vnics/" + vnicId)
            .then().statusCode(200)
                .header("etag", not(equalTo(etag)))
                .body("displayName", equalTo("renamed-vnic"))
                .body("skipSourceDestCheck", equalTo(true));
    }
}
