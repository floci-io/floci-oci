package io.floci.oci.services.containerinstances;

import io.floci.oci.testing.TestCompartments;
import io.floci.oci.testing.TestNetworks;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Real-container lane: flips {@code mock=false}, so a container instance is a pause container plus
 * busybox containers on Docker. Skips cleanly when no Docker engine answers.
 */
@QuarkusTest
@TestProfile(ContainerInstancesDockerTest.RealContainerInstancesProfile.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ContainerInstancesDockerTest {

    private static final String AD = "Floc:US-ASHBURN-AD-1";
    private static final String LABEL = "io.floci.resource-id";

    private String compartment;
    private TestNetworks.Network network;
    private String instanceId;
    private String containerId;
    private String vnicId;

    @BeforeAll
    void requireDocker() throws Exception {
        boolean dockerAvailable = false;
        try {
            Process ping = new ProcessBuilder("docker", "info").redirectErrorStream(true).start();
            dockerAvailable = ping.waitFor(5, TimeUnit.SECONDS) && ping.exitValue() == 0;
        } catch (Exception ignored) {
            // No docker CLI or engine: dockerAvailable stays false and the class is skipped.
        }
        assumeTrue(dockerAvailable, "Docker engine not responding: skipping real container instance tests");
    }

    @BeforeEach
    void createNetwork() {
        if (compartment == null) {
            compartment = TestCompartments.create("ciDocker");
            network = TestNetworks.create(compartment);
        }
    }

    @Test
    @Order(1)
    void createRunsTheContainersAndTheWorkRequestSucceeds() throws Exception {
        String config = Base64.getEncoder().encodeToString("from-a-config-file\n".getBytes(StandardCharsets.UTF_8));
        Map<String, Object> details = new HashMap<>();
        details.put("compartmentId", compartment);
        details.put("availabilityDomain", AD);
        details.put("displayName", "ci-docker");
        details.put("shape", "CI.Standard.E4.Flex");
        details.put("shapeConfig", Map.of("ocpus", 1, "memoryInGBs", 2));
        details.put("containerRestartPolicy", "NEVER");
        details.put("volumes", List.of(
                Map.of("name", "conf", "volumeType", "CONFIGFILE",
                        "configs", List.of(Map.of("fileName", "index.html", "data", config))),
                Map.of("name", "scratch", "volumeType", "EMPTYDIR"),
                Map.of("name", "shm", "volumeType", "EMPTYDIR", "backingStore", "MEMORY")));
        details.put("containers", List.of(Map.of(
                "imageUrl", "busybox:1.36",
                "command", List.of("sh", "-c"),
                "arguments", List.of("echo started-$MODE; exec httpd -f -p 8080 -h /www"),
                "environmentVariables", Map.of("MODE", "docker"),
                "resourceConfig", Map.of("vcpusLimit", 0.5, "memoryLimitInGBs", 0.25),
                "volumeMounts", List.of(Map.of("volumeName", "conf", "mountPath", "/www", "isReadOnly", true),
                        Map.of("volumeName", "scratch", "mountPath", "/scratch"),
                        Map.of("volumeName", "shm", "mountPath", "/shm", "isReadOnly", true))),
                Map.of("imageUrl", "busybox:1.36",
                        "command", List.of("sh", "-c"),
                        "arguments", List.of("echo shared-in-memory > /shm/hello; exec sleep 3600"),
                        "volumeMounts", List.of(Map.of("volumeName", "shm", "mountPath", "/shm")))));
        details.put("vnics", List.of(Map.of("subnetId", network.subnetId())));

        Response created = given().contentType("application/json").body(details)
            .when().post("/20210415/containerInstances")
            .then().statusCode(200).extract().response();
        instanceId = created.path("id");
        containerId = created.path("containers[0].containerId");
        vnicId = created.path("vnics[0].vnicId");
        assertEquals("CREATING", created.path("lifecycleState"));

        awaitWorkRequest(created.header("opc-work-request-id"), 180);
        given().when().get("/20210415/containerInstances/" + instanceId)
            .then().statusCode(200).body("lifecycleState", equalTo("ACTIVE"));
        assertFalse(docker("ps", "-q", "--filter", "label=" + LABEL + "=" + instanceId).isBlank(),
                "the pause container runs");
        assertFalse(docker("ps", "-q", "--filter", "label=" + LABEL + "=" + containerId).isBlank(),
                "the container runs");
    }

    @Test
    @Order(2)
    void theContainerLogsAreRetrievable() throws Exception {
        String logs = "";
        for (int i = 0; i < 20 && !logs.contains("started-docker"); i++) {
            logs = given().when().post("/20210415/containers/" + containerId + "/actions/retrieveLogs")
                .then().statusCode(200).extract().asString();
            Thread.sleep(500);
        }
        assertTrue(logs.contains("started-docker"), logs);
    }

    @Test
    @Order(3)
    void thePodAnswersOnItsVnicAddressWithTheConfigFile() throws Exception {
        String ip = given().when().get("/20160918/vnics/" + vnicId)
            .then().statusCode(200).extract().path("privateIp");
        assertNotNull(ip, "the VNIC records the pod's address");
        String pause = docker("ps", "-q", "--filter", "label=" + LABEL + "=" + instanceId).trim();
        String networkName = docker("inspect", "-f", "{{range $k, $v := .NetworkSettings.Networks}}{{$k}}{{end}}",
                pause).trim();
        String body = "";
        for (int i = 0; i < 20 && !body.contains("from-a-config-file"); i++) {
            body = docker("run", "--rm", "--network", networkName, "busybox:1.36",
                    "wget", "-qO-", "-T", "2", "http://" + ip + ":8080/");
            Thread.sleep(500);
        }
        assertTrue(body.contains("from-a-config-file"), body);
        String limits = docker("inspect", "-f", "{{.HostConfig.NanoCpus}} {{.HostConfig.Memory}}",
                docker("ps", "-q", "--filter", "label=" + LABEL + "=" + containerId).trim()).trim();
        assertEquals("500000000 268435456", limits);

        String web = docker("ps", "-q", "--filter", "label=" + LABEL + "=" + containerId).trim();
        String shared = "";
        for (int i = 0; i < 20 && !shared.contains("shared-in-memory"); i++) {
            shared = docker("exec", web, "cat", "/shm/hello");
            Thread.sleep(500);
        }
        assertTrue(shared.contains("shared-in-memory"), "a MEMORY volume is shared by the containers: " + shared);
        assertTrue(docker("exec", web, "sh", "-c", "echo x > /www/new 2>&1 || echo refused").contains("Read-only"),
                "an isReadOnly CONFIGFILE mount is read-only");
    }

    @Test
    @Order(4)
    void stopAndStartTheInstance() throws Exception {
        String stop = given().when().post("/20210415/containerInstances/" + instanceId + "/actions/stop")
            .then().statusCode(202).extract().header("opc-work-request-id");
        awaitWorkRequest(stop, 60);
        given().when().get("/20210415/containerInstances/" + instanceId)
            .then().statusCode(200).body("lifecycleState", equalTo("INACTIVE"));
        assertTrue(docker("ps", "-q", "--filter", "label=" + LABEL + "=" + containerId).isBlank());

        String start = given().when().post("/20210415/containerInstances/" + instanceId + "/actions/start")
            .then().statusCode(202).extract().header("opc-work-request-id");
        awaitWorkRequest(start, 60);
        given().when().get("/20210415/containers/" + containerId)
            .then().statusCode(200).body("lifecycleState", equalTo("ACTIVE"));
        assertFalse(docker("ps", "-q", "--filter", "label=" + LABEL + "=" + containerId).isBlank());
    }

    @Test
    @Order(5)
    void deleteRemovesTheContainersAndTheVolumes() throws Exception {
        String delete = given().when().delete("/20210415/containerInstances/" + instanceId)
            .then().statusCode(202).extract().header("opc-work-request-id");
        awaitWorkRequest(delete, 60);
        given().when().get("/20210415/containerInstances/" + instanceId)
            .then().statusCode(200).body("lifecycleState", equalTo("DELETED"));
        assertTrue(docker("ps", "-aq", "--filter", "label=" + LABEL + "=" + instanceId).isBlank());
        assertTrue(docker("ps", "-aq", "--filter", "label=" + LABEL + "=" + containerId).isBlank());
        assertFalse(docker("volume", "ls", "-q").contains("ci-" + instanceId), "the EMPTYDIR volume is removed");
        given().when().get("/20160918/vnics/" + vnicId).then().statusCode(404);
    }

    @Test
    @Order(6)
    void theSecurityContextAndDnsConfigApplyToTheContainers() throws Exception {
        Map<String, Object> details = baseDetails("ci-docker-security");
        details.put("securityContext", Map.of("securityContextType", "LINUX", "fsGroup", 3000));
        details.put("dnsConfig", Map.of("nameservers", List.of("10.0.0.2"), "searches", List.of("corp.example"),
                "options", List.of("ndots:3", "edns0")));
        details.put("containers", List.of(Map.of(
                "imageUrl", "busybox:1.36",
                "command", List.of("sleep", "3600"),
                "securityContext", Map.of("securityContextType", "LINUX", "runAsUser", 1234, "runAsGroup", 2345,
                        "isNonRootUserCheckEnabled", true, "isRootFileSystemReadonly", true,
                        "capabilities", Map.of("dropCapabilities", List.of("CAP_NET_RAW"))))));
        Response created = createInstance(details);
        awaitWorkRequest(created.header("opc-work-request-id"), 120);
        String app = runningContainer(created.path("containers[0].containerId"));

        assertEquals("1234", docker("exec", app, "id", "-u").trim());
        assertEquals("2345", docker("exec", app, "id", "-g").trim());
        assertTrue(List.of(docker("exec", app, "id", "-G").trim().split(" ")).contains("3000"),
                "fsGroup is a supplementary group");
        assertTrue(docker("exec", app, "sh", "-c", "touch /probe 2>&1 || true").contains("Read-only file system"),
                "isRootFileSystemReadonly makes / read-only");
        assertTrue(docker("inspect", "-f", "{{.HostConfig.CapDrop}}", app).contains("NET_RAW"));
        String resolvConf = docker("exec", app, "cat", "/etc/resolv.conf");
        assertTrue(resolvConf.contains("nameserver 10.0.0.2"), resolvConf);
        assertTrue(resolvConf.contains("search corp.example"), resolvConf);
        assertTrue(resolvConf.contains("options ndots:3 edns0"), resolvConf);

        deleteInstance(created.path("id"));
    }

    @Test
    @Order(7)
    void theNonRootCheckFailsAnImageThatRunsAsRoot() throws Exception {
        Map<String, Object> details = baseDetails("ci-docker-root");
        details.put("containers", List.of(Map.of("imageUrl", "busybox:1.36", "command", List.of("sleep", "3600"),
                "securityContext", Map.of("securityContextType", "LINUX", "isNonRootUserCheckEnabled", true))));
        Response created = createInstance(details);

        assertEquals("FAILED", awaitWorkRequestStatus(created.header("opc-work-request-id"), 120));
        given().when().get("/20210415/containerInstances/" + created.path("id"))
            .then().statusCode(200)
                .body("lifecycleState", equalTo("FAILED"))
                .body("lifecycleDetails", containsString("isNonRootUserCheckEnabled"));
        assertTrue(docker("ps", "-aq", "--filter", "label=" + LABEL + "=" + created.path("containers[0].containerId"))
                .isBlank(), "no container was started");

        deleteInstance(created.path("id"));
    }

    @Test
    @Order(8)
    void aFailingHttpHealthCheckRestartsTheContainerAndAPassingOneIsHealthy() throws Exception {
        Map<String, Object> details = baseDetails("ci-docker-health");
        details.put("containerRestartPolicy", "ALWAYS");
        details.put("containers", List.of(Map.of(
                "imageUrl", "busybox:1.36",
                "command", List.of("sh", "-c"),
                "arguments", List.of("mkdir -p /www && echo ok > /www/index.html && exec httpd -f -p 8080 -h /www"),
                "healthChecks", List.of(
                        Map.of("healthCheckType", "HTTP", "name", "missing", "path", "/missing", "port", 8080,
                                "intervalInSeconds", 1, "failureThreshold", 1, "failureAction", "KILL"),
                        Map.of("healthCheckType", "TCP", "name", "listening", "port", 8080,
                                "intervalInSeconds", 1, "failureAction", "NONE")))));
        Response created = createInstance(details);
        awaitWorkRequest(created.header("opc-work-request-id"), 120);
        String containerId = created.path("containers[0].containerId");

        Response container = null;
        for (int i = 0; i < 90; i++) {
            container = given().when().get("/20210415/containers/" + containerId)
                .then().statusCode(200).extract().response();
            Integer restarts = container.path("containerRestartAttemptCount");
            if (restarts != null && restarts >= 1 && "HEALTHY".equals(container.path("healthChecks[1].status"))) {
                break;
            }
            Thread.sleep(1000);
        }
        assertNotNull(container);
        assertTrue(container.<Integer>path("containerRestartAttemptCount") >= 1, container.asString());
        assertEquals("UNHEALTHY", container.path("healthChecks[0].status"), container.asString());
        assertTrue(container.<String>path("healthChecks[0].statusDetails").contains("404"), container.asString());
        assertEquals("HEALTHY", container.path("healthChecks[1].status"), container.asString());
        assertEquals("ACTIVE", container.path("lifecycleState"));

        deleteInstance(created.path("id"));
        assertTrue(docker("ps", "-aq", "--filter", "label=" + LABEL + "=" + created.path("id")).isBlank(),
                "the probe helper is removed with the instance");
    }

    @Test
    @Order(9)
    void twoInstancesMountingOneFileStorageExportShareItsFiles() throws Exception {
        String export = "ocid1.export.oc1.iad.dockertest" + System.nanoTime();
        Map<String, Object> volume = Map.of("name", "shared", "volumeType", "OCI_FSS_FILE_SYSTEM",
                "mountTarget", Map.of("ociFssMountTargetType", "OCID", "id", "ocid1.mounttarget.oc1.iad.dockertest"),
                "export", Map.of("ociFssExportType", "OCID", "id", export));

        Map<String, Object> writer = baseDetails("ci-docker-fss-writer");
        writer.put("volumes", List.of(volume));
        writer.put("containers", List.of(Map.of("imageUrl", "busybox:1.36", "command", List.of("sh", "-c"),
                "arguments", List.of("echo from-the-writer > /mnt/fss/hello; exec sleep 3600"),
                "volumeMounts", List.of(Map.of("volumeName", "shared", "mountPath", "/mnt/fss")))));
        Response first = createInstance(writer);
        awaitWorkRequest(first.header("opc-work-request-id"), 120);

        Map<String, Object> reader = baseDetails("ci-docker-fss-reader");
        reader.put("volumes", List.of(volume));
        reader.put("containers", List.of(Map.of("imageUrl", "busybox:1.36", "command", List.of("sleep", "3600"),
                "volumeMounts", List.of(Map.of("volumeName", "shared", "mountPath", "/data", "isReadOnly", true)))));
        Response second = createInstance(reader);
        awaitWorkRequest(second.header("opc-work-request-id"), 120);

        String app = runningContainer(second.path("containers[0].containerId"));
        String read = "";
        for (int i = 0; i < 20 && !read.contains("from-the-writer"); i++) {
            read = docker("exec", app, "cat", "/data/hello");
            Thread.sleep(500);
        }
        assertTrue(read.contains("from-the-writer"), "the second instance sees the first one's file: " + read);
        assertTrue(docker("exec", app, "sh", "-c", "echo x > /data/new 2>&1 || true").contains("Read-only"),
                "an isReadOnly File Storage mount is read-only");

        String mounted = docker("inspect", "-f", "{{range .Mounts}}{{.Name}} {{end}}", app).trim();
        deleteInstance(first.path("id"));
        deleteInstance(second.path("id"));
        assertTrue(docker("volume", "ls", "-q").contains(mounted),
                "the export's volume outlives the instances that mounted it: " + mounted);
    }

    @Test
    @Order(99)
    void cleanup() throws Exception {
        for (String id : docker("ps", "-aq", "--filter", "label=io.floci.service=containerinstances").lines().toList()) {
            docker("rm", "-f", id);
        }
        for (String volume : docker("volume", "ls", "-q").lines().filter(name -> name.contains("ci-fss-")).toList()) {
            docker("volume", "rm", "-f", volume);
        }
    }

    private Map<String, Object> baseDetails(String name) {
        Map<String, Object> details = new HashMap<>();
        details.put("compartmentId", compartment);
        details.put("availabilityDomain", AD);
        details.put("displayName", name);
        details.put("shape", "CI.Standard.E4.Flex");
        details.put("shapeConfig", Map.of("ocpus", 1, "memoryInGBs", 2));
        details.put("containerRestartPolicy", "NEVER");
        details.put("vnics", List.of(Map.of("subnetId", network.subnetId())));
        return details;
    }

    private static Response createInstance(Map<String, Object> details) {
        return given().contentType("application/json").body(details)
            .when().post("/20210415/containerInstances")
            .then().statusCode(200).extract().response();
    }

    private void deleteInstance(String id) throws InterruptedException {
        String delete = given().when().delete("/20210415/containerInstances/" + id)
            .then().statusCode(202).extract().header("opc-work-request-id");
        awaitWorkRequest(delete, 60);
    }

    private static String runningContainer(String containerId) throws Exception {
        String id = docker("ps", "-q", "--filter", "label=" + LABEL + "=" + containerId).trim();
        assertFalse(id.isBlank(), "container " + containerId + " runs");
        return id;
    }

    private String awaitWorkRequestStatus(String workRequestId, int seconds) throws InterruptedException {
        String status = "";
        for (int i = 0; i < seconds * 2; i++) {
            status = given().when().get("/20210415/workRequests/" + workRequestId)
                .then().statusCode(200).extract().path("status");
            if (!"IN_PROGRESS".equals(status) && !"ACCEPTED".equals(status)) {
                break;
            }
            Thread.sleep(500);
        }
        return status;
    }

    private void awaitWorkRequest(String workRequestId, int seconds) throws InterruptedException {
        String status = awaitWorkRequestStatus(workRequestId, seconds);
        if (!"SUCCEEDED".equals(status)) {
            String errors = given().when().get("/20210415/workRequests/" + workRequestId + "/errors").asString();
            fail("work request " + workRequestId + " ended " + status + ": " + errors);
        }
    }

    private static String docker(String... args) throws Exception {
        List<String> command = new ArrayList<>();
        command.add("docker");
        command.addAll(List.of(args));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        process.waitFor(120, TimeUnit.SECONDS);
        return output;
    }

    public static class RealContainerInstancesProfile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci-oci.services.containerinstances.mock", "false");
        }
    }
}
