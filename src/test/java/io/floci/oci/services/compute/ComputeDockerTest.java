package io.floci.oci.services.compute;

import io.floci.oci.testing.TestCompartments;
import io.floci.oci.testing.TestNetworks;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Real-container lane: flips {@code mock=false}, so an instance is an {@code oraclelinux:9}
 * container with sshd, the {@code opc} user and the metadata relay. Skips cleanly when no Docker
 * engine answers. The profile pins the HTTP port so the relay inside the container reaches this
 * test's server.
 */
@QuarkusTest
@TestProfile(ComputeDockerTest.RealComputeProfile.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ComputeDockerTest {

    private static final String AD = "Floc:US-ASHBURN-AD-1";
    private static final String LABEL = "io.floci.resource-id";
    private static final int PORT = freePort();

    private String compartment;
    private TestNetworks.Network network;
    private Path key;
    private String instanceId;
    private String vnicId;
    private Boolean dockerDesktop;
    private String volumeId;
    private String attachmentId;

    @BeforeAll
    void requireDocker() throws Exception {
        boolean dockerAvailable = false;
        try {
            Process ping = new ProcessBuilder("docker", "info").redirectErrorStream(true).start();
            dockerAvailable = ping.waitFor(5, TimeUnit.SECONDS) && ping.exitValue() == 0;
        } catch (Exception ignored) {
            // No docker CLI or engine: dockerAvailable stays false and the class is skipped.
        }
        assumeTrue(dockerAvailable, "Docker engine not responding: skipping real compute instance tests");
    }

    @BeforeEach
    void createNetwork() {
        if (compartment == null) {
            compartment = TestCompartments.create("computeDocker");
            network = TestNetworks.create(compartment);
        }
    }

    @Test
    @Order(1)
    void launchRunsTheContainerAndTheInstanceBecomesRunning() throws Exception {
        String publicKey = sshKey();
        String userData = "#!/bin/sh\necho from-user-data > /tmp/floci-marker\n";
        String imageId = given().queryParam("compartmentId", compartment)
                .queryParam("operatingSystem", "Oracle Linux").queryParam("operatingSystemVersion", "9")
            .when().get("/20160918/images").then().statusCode(200).extract().path("[0].id");
        Map<String, Object> details = new HashMap<>();
        details.put("compartmentId", compartment);
        details.put("availabilityDomain", AD);
        details.put("displayName", "compute-docker");
        details.put("shape", "VM.Standard.E4.Flex");
        details.put("shapeConfig", Map.of("ocpus", 1, "memoryInGBs", 2));
        details.put("sourceDetails", Map.of("sourceType", "image", "imageId", imageId));
        details.put("createVnicDetails", Map.of("subnetId", network.subnetId(), "hostnameLabel", "dockervm"));
        details.put("metadata", Map.of("ssh_authorized_keys", publicKey,
                "user_data", Base64.getEncoder().encodeToString(userData.getBytes(StandardCharsets.UTF_8))));

        Response launched = given().contentType("application/json").body(details)
            .when().post("/20160918/instances")
            .then().statusCode(200).body("lifecycleState", equalTo("PROVISIONING")).extract().response();
        instanceId = launched.path("id");

        awaitState("RUNNING", 600);
        assertFalse(container().isBlank(), "the instance container runs");
        vnicId = given().queryParam("compartmentId", compartment).queryParam("instanceId", instanceId)
            .when().get("/20160918/vnicAttachments").then().statusCode(200).extract().path("[0].vnicId");
        String privateIp = given().when().get("/20160918/vnics/" + vnicId)
            .then().statusCode(200).extract().path("privateIp");
        String containerIp = docker("inspect", "-f", "{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}",
                container()).trim();
        assertEquals(containerIp, privateIp, "the VNIC has the container's address");
        String limits = docker("inspect", "-f", "{{.HostConfig.Memory}}", container()).trim();
        assertEquals(String.valueOf(2L * 1024 * 1024 * 1024), limits);
    }

    @Test
    @Order(2)
    void sshAsOpcFindsTheUserDataMarker() throws Exception {
        String hostPort = docker("port", container(), "22/tcp").lines().findFirst().orElse("")
                .replaceFirst(".*:", "").trim();
        assertFalse(hostPort.isBlank(), "port 22 is published");
        assumeTrue(commandExists("ssh"), "no ssh client on this host");
        String marker = "";
        for (int i = 0; i < 60 && !marker.contains("from-user-data"); i++) {
            marker = run("ssh", "-i", key.toString(), "-p", hostPort, "-o", "StrictHostKeyChecking=no",
                    "-o", "UserKnownHostsFile=/dev/null", "-o", "BatchMode=yes", "-o", "ConnectTimeout=5",
                    "opc@127.0.0.1", "cat /tmp/floci-marker; sudo -n true && echo sudo-ok");
            if (!marker.contains("from-user-data")) {
                Thread.sleep(2000);
            }
        }
        assertTrue(marker.contains("from-user-data"), "ssh as opc reads the marker: " + marker);
        assertTrue(marker.contains("sudo-ok"), "opc has passwordless sudo: " + marker);
    }

    @Test
    @Order(3)
    void theMetadataServiceAnswersTheInstance() throws Exception {
        assumeMetadataKnowsTheGuestByAddress();
        String direct = docker("exec", container(), "curl", "-s", "-H", "Authorization: Bearer Oracle",
                "http://host.docker.internal:" + RestAssured.port + "/opc/v2/instance/id");
        assertEquals(instanceId, direct.trim(), "the metadata service knows its caller by address");
        assertTrue(docker("exec", container(), "ip", "addr", "show", "dev", "lo").contains("169.254.169.254"));
        if (RestAssured.port == PORT) {
            String relayed = docker("exec", container(), "curl", "-s", "-H", "Authorization: Bearer Oracle",
                    "http://169.254.169.254/opc/v2/instance/region");
            assertEquals("iad", relayed.trim(), "169.254.169.254 relays to floci-oci");
        }
    }

    @Test
    @Order(4)
    void stopAndStartTheContainer() throws Exception {
        given().when().post("/20160918/instances/" + instanceId + "?action=STOP").then().statusCode(200);
        awaitState("STOPPED", 120);
        assertTrue(docker("ps", "-q", "--filter", "label=" + LABEL + "=" + instanceId).isBlank());
        given().when().post("/20160918/instances/" + instanceId + "?action=START").then().statusCode(200);
        awaitState("RUNNING", 120);
        assertFalse(container().isBlank());
    }

    @Test
    @Order(5)
    void anSdkInsideTheInstanceAuthenticatesAsAnInstancePrincipal() throws Exception {
        assumeMetadataKnowsTheGuestByAddress();
        String base = "http://host.docker.internal:" + RestAssured.port;
        String cert = docker("exec", container(), "curl", "-s", "-H", "Authorization: Bearer Oracle",
                base + "/opc/v2/identity/cert.pem");
        assertTrue(cert.startsWith("-----BEGIN CERTIFICATE-----"), "the metadata service serves the leaf: " + cert);
        String install = docker("exec", container(), "sh", "-c",
                "unset LD_LIBRARY_PATH PYTHONPATH PYTHONHOME; (command -v pip3 >/dev/null || dnf install -y -q python3-pip)"
                        + " >/tmp/pip.log 2>&1 && pip3 install -q oci >>/tmp/pip.log 2>&1 && echo installed"
                        + " || tail -5 /tmp/pip.log");
        assumeTrue(install.contains("installed"), "could not install the OCI Python SDK in the guest: " + install);
        String script = String.join("\n",
                "import oci, sys",
                "signer = oci.auth.signers.InstancePrincipalsSecurityTokenSigner(federation_endpoint=sys.argv[1] + '/v1/x509')",
                "client = oci.core.ComputeClient(config={}, signer=signer, service_endpoint=sys.argv[1])",
                "print(client.get_instance(sys.argv[2]).data.id)",
                "print(signer.get_claim('tenant'))");
        String output = docker("exec", "-e", "FLOCI_SCRIPT=" + script, container(), "sh", "-c",
                "printf '%b' \"$FLOCI_SCRIPT\" > /tmp/ip.py && python3 /tmp/ip.py " + base + " " + instanceId + " 2>&1");
        assertTrue(output.contains(instanceId), "an instance principal reads its own instance: " + output);
    }

    @Test
    @Order(6)
    void aSecondaryVnicAndAShapeChangeLeaveTheGuestRunning() throws Exception {
        assumeMetadataKnowsTheGuestByAddress();
        String before = container();
        docker("exec", before, "sh", "-c", "nohup sleep 3600 >/dev/null 2>&1 & echo $! > /tmp/floci-sleeper");
        String secondSubnet = TestNetworks.subnet(compartment, network.vcnId(), "10.0.7.0/24");

        Response attached = given().contentType("application/json")
                .body(Map.of("instanceId", instanceId, "createVnicDetails", Map.of("subnetId", secondSubnet)))
            .when().post("/20160918/vnicAttachments")
            .then().statusCode(200).body("lifecycleState", equalTo("ATTACHED")).extract().response();
        String secondVnic = attached.path("vnicId");
        String vnics = docker("exec", before, "curl", "-s", "-H", "Authorization: Bearer Oracle",
                "http://host.docker.internal:" + RestAssured.port + "/opc/v2/vnics/");
        assertTrue(vnics.contains(vnicId) && vnics.contains(secondVnic), "vnics/ lists both VNICs: " + vnics);

        given().contentType("application/json")
                .body(Map.of("shapeConfig", Map.of("ocpus", 1, "memoryInGBs", 4)))
            .when().put("/20160918/instances/" + instanceId).then().statusCode(200);
        String memory = "";
        for (int i = 0; i < 30 && !memory.equals(String.valueOf(4L * 1024 * 1024 * 1024)); i++) {
            memory = docker("inspect", "-f", "{{.HostConfig.Memory}}", before).trim();
            Thread.sleep(1000);
        }
        assertEquals(String.valueOf(4L * 1024 * 1024 * 1024), memory, "the new shape's memory limit is in place");

        given().when().delete("/20160918/vnicAttachments/" + attached.path("id")).then().statusCode(204);
        assertEquals(before, container(), "the container is the same one");
        assertTrue(docker("exec", before, "sh", "-c", "kill -0 $(cat /tmp/floci-sleeper) && echo alive").contains("alive"),
                "a process started before the changes still runs");
    }

    @Test
    @Order(7)
    void aCustomImageCarriesTheInstancesFilesToANewInstance() throws Exception {
        docker("exec", container(), "sh", "-c", "echo golden > /etc/floci-golden");
        Response created = given().contentType("application/json")
                .body(Map.of("compartmentId", compartment, "instanceId", instanceId, "displayName", "docker-golden"))
            .when().post("/20160918/images")
            .then().statusCode(200).body("lifecycleState", equalTo("PROVISIONING")).extract().response();
        String imageId = created.path("id");
        String imageState = "";
        for (int i = 0; i < 300 && !"AVAILABLE".equals(imageState); i++) {
            imageState = given().when().get("/20160918/images/" + imageId).then().statusCode(200)
                    .extract().path("lifecycleState");
            Thread.sleep(1000);
        }
        assertEquals("AVAILABLE", imageState);
        assertFalse(container().isBlank(), "the source instance keeps running");

        Map<String, Object> details = new HashMap<>();
        details.put("compartmentId", compartment);
        details.put("availabilityDomain", AD);
        details.put("displayName", "compute-docker-from-image");
        details.put("shape", "VM.Standard.E4.Flex");
        details.put("shapeConfig", Map.of("ocpus", 1, "memoryInGBs", 2));
        details.put("sourceDetails", Map.of("sourceType", "image", "imageId", imageId));
        details.put("createVnicDetails", Map.of("subnetId", network.subnetId()));
        String copy = given().contentType("application/json").body(details)
            .when().post("/20160918/instances").then().statusCode(200).extract().path("id");
        String state = "";
        for (int i = 0; i < 600 && !"RUNNING".equals(state); i++) {
            state = given().when().get("/20160918/instances/" + copy).then().statusCode(200)
                    .extract().path("lifecycleState");
            Thread.sleep(1000);
        }
        assertEquals("RUNNING", state);
        String copyContainer = docker("ps", "-q", "--filter", "label=" + LABEL + "=" + copy).trim();
        assertTrue(docker("exec", copyContainer, "cat", "/etc/floci-golden").contains("golden"),
                "an instance launched from the image has the file");

        given().when().delete("/20160918/images/" + imageId).then().statusCode(204);
        given().when().post("/20160918/instances/" + copy + "?action=STOP").then().statusCode(200);
        for (int i = 0; i < 120 && !"STOPPED".equals(state = given().when().get("/20160918/instances/" + copy)
                .then().extract().path("lifecycleState")); i++) {
            Thread.sleep(1000);
        }
        // With its container gone, START creates it again from the boot volume's own copy of the image.
        docker("rm", "-f", copyContainer);
        given().when().post("/20160918/instances/" + copy + "?action=START").then().statusCode(200);
        for (int i = 0; i < 300 && !"RUNNING".equals(state = given().when().get("/20160918/instances/" + copy)
                .then().extract().path("lifecycleState")); i++) {
            Thread.sleep(1000);
        }
        assertEquals("RUNNING", state);
        String recreated = docker("ps", "-q", "--filter", "label=" + LABEL + "=" + copy).trim();
        assertTrue(docker("exec", recreated, "cat", "/etc/floci-golden").contains("golden"),
                "the instance keeps its files once the image is deleted");
        given().when().delete("/20160918/instances/" + copy).then().statusCode(204);
    }

    @Test
    @Order(10)
    void anAttachedVolumeIsMountedAndTheBootFilesystemSurvivesTheRemount() throws Exception {
        assumeMetadataKnowsTheGuestByAddress();
        volumeId = given().contentType("application/json")
                .body(Map.of("compartmentId", compartment, "availabilityDomain", AD, "displayName", "docker-data",
                        "sizeInGBs", 50))
            .when().post("/20160918/volumes").then().statusCode(200).extract().path("id");
        attachmentId = attachVolume();
        awaitAttachment("ATTACHED", 600);

        String written = docker("exec", container(), "sh", "-c",
                "echo persisted > /mnt/oraclevdb/data && cat /mnt/oraclevdb/data /tmp/floci-marker");
        assertTrue(written.contains("persisted"), "the volume is writable at /mnt/oraclevdb: " + written);
        assertTrue(written.contains("from-user-data"), "the boot filesystem survives the remount: " + written);
        assertTrue(docker("volume", "ls", "-q").contains("compute-volume-" + volumeId), "a named volume backs it");
        awaitMetadata();
    }

    @Test
    @Order(11)
    void detachUnmountsTheVolume() throws Exception {
        assumeTrue(attachmentId != null, "needs the volume attached by anAttachedVolumeIsMountedAndTheBootFilesystemSurvivesTheRemount, which did not run");
        given().when().delete("/20160918/volumeAttachments/" + attachmentId).then().statusCode(204);
        awaitAttachment("DETACHED", 600);
        String listed = docker("exec", container(), "sh", "-c", "cat /mnt/oraclevdb/data 2>&1 || echo gone");
        assertTrue(listed.contains("gone"), "the volume is no longer mounted: " + listed);
    }

    @Test
    @Order(12)
    void aPreservedBootVolumeRelaunchesWithItsFilesAndTheVolumeReattaches() throws Exception {
        assumeTrue(attachmentId != null, "needs the volume attached by anAttachedVolumeIsMountedAndTheBootFilesystemSurvivesTheRemount, which did not run");
        String bootVolumeId = given().queryParam("availabilityDomain", AD).queryParam("compartmentId", compartment)
                .queryParam("instanceId", instanceId)
            .when().get("/20160918/bootVolumeAttachments").then().statusCode(200).extract().path("[0].bootVolumeId");
        given().queryParam("preserveBootVolume", true)
            .when().delete("/20160918/instances/" + instanceId).then().statusCode(204);
        awaitState("TERMINATED", 120);

        Map<String, Object> details = new HashMap<>();
        details.put("compartmentId", compartment);
        details.put("availabilityDomain", AD);
        details.put("displayName", "compute-docker-relaunch");
        details.put("shape", "VM.Standard.E4.Flex");
        details.put("shapeConfig", Map.of("ocpus", 1, "memoryInGBs", 2));
        details.put("sourceDetails", Map.of("sourceType", "bootVolume", "bootVolumeId", bootVolumeId));
        details.put("createVnicDetails", Map.of("subnetId", network.subnetId()));
        instanceId = given().contentType("application/json").body(details)
            .when().post("/20160918/instances").then().statusCode(200).extract().path("id");
        awaitState("RUNNING", 600);
        vnicId = given().queryParam("compartmentId", compartment).queryParam("instanceId", instanceId)
            .when().get("/20160918/vnicAttachments").then().statusCode(200).extract().path("[0].vnicId");
        assertTrue(docker("exec", container(), "cat", "/tmp/floci-marker").contains("from-user-data"),
                "the relaunched instance has the preserved boot volume's files");

        attachmentId = attachVolume();
        awaitAttachment("ATTACHED", 600);
        assertTrue(docker("exec", container(), "cat", "/mnt/oraclevdb/data").contains("persisted"),
                "the volume keeps its data across instances");
    }

    @Test
    @Order(13)
    void aVolumeMadeFromABackupHasTheFilesOfThatMoment() throws Exception {
        String source = given().contentType("application/json")
                .body(Map.of("compartmentId", compartment, "availabilityDomain", AD, "sizeInGBs", 50))
            .when().post("/20160918/volumes").then().statusCode(200).extract().path("id");
        attachmentId = given().contentType("application/json")
                .body(Map.of("type", "paravirtualized", "instanceId", instanceId, "volumeId", source,
                        "device", "/dev/oracleoci/oraclevdx"))
            .when().post("/20160918/volumeAttachments").then().statusCode(200).extract().path("id");
        awaitAttachment("ATTACHED", 600);
        docker("exec", container(), "sh", "-c", "cd /mnt/oraclevdx && echo persisted > data && chown 1234 data"
                + " && chmod 640 data");

        String backupId = given().contentType("application/json").body(Map.of("volumeId", source))
            .when().post("/20160918/volumeBackups").then().statusCode(200).extract().path("id");
        awaitAvailable("/20160918/volumeBackups/" + backupId);
        assertEquals("false", docker("inspect", "-f", "{{.State.Paused}}", container()).trim());
        docker("exec", container(), "sh", "-c", "echo changed > /mnt/oraclevdx/data");

        String restored = given().contentType("application/json")
                .body(Map.of("compartmentId", compartment, "availabilityDomain", AD,
                        "sourceDetails", Map.of("type", "volumeBackup", "id", backupId)))
            .when().post("/20160918/volumes").then().statusCode(200).extract().path("id");
        given().when().delete("/20160918/volumeBackups/" + backupId).then().statusCode(204);
        awaitAvailable("/20160918/volumes/" + restored);

        String name = docker("volume", "ls", "-q").lines().filter(v -> v.endsWith("compute-volume-" + restored))
                .findFirst().orElseThrow();
        String image = docker("inspect", "-f", "{{.Config.Image}}", container()).trim();
        String files = docker("run", "--rm", "--entrypoint", "sh", "-v", name + ":/restored", image, "-c",
                "cat /restored/data && stat -c '%u %a' /restored/data");
        assertEquals(List.of("persisted", "1234 640"), files.lines().toList());
        for (int i = 0; i < 60 && docker("volume", "ls", "-q").contains("compute-volume-backup-"); i++) {
            Thread.sleep(500);
        }
        assertFalse(docker("volume", "ls", "-q").contains("compute-volume-backup-" + backupId),
                "the files of a deleted backup are removed");
    }

    private void awaitAvailable(String path) throws InterruptedException {
        String state = "";
        for (int i = 0; i < 300 && !"AVAILABLE".equals(state); i++) {
            state = given().when().get(path).then().statusCode(200).extract().path("lifecycleState");
            Thread.sleep(200);
        }
        assertEquals("AVAILABLE", state, path);
    }

    @Test
    @Order(50)
    void terminateRemovesTheContainerAndTheVnic() throws Exception {
        given().when().delete("/20160918/instances/" + instanceId).then().statusCode(204);
        awaitState("TERMINATED", 120);
        assertTrue(docker("ps", "-aq", "--filter", "label=" + LABEL + "=" + instanceId).isBlank());
        given().when().get("/20160918/vnics/" + vnicId).then().statusCode(404);
    }

    @Test
    @Order(60)
    void cloudConfigUserDataIsApplied() throws Exception {
        String cloudConfig = String.join("\n",
                "#cloud-config",
                "users:",
                "  - default",
                "  - name: app",
                "    groups: wheel",
                "    sudo: ALL=(ALL) NOPASSWD:ALL",
                "write_files:",
                "  - path: /etc/app/config.ini",
                "    content: |",
                "      greeting=hello",
                "    permissions: '0640'",
                "    owner: app:app",
                "    defer: true",
                "packages:",
                "  - jq",
                "runcmd:",
                "  - echo from-cloud-config > /tmp/cloud-config-marker",
                "  - [sh, -c, 'jq --version > /tmp/jq-version']",
                "");
        String imageId = given().queryParam("compartmentId", compartment)
                .queryParam("operatingSystem", "Oracle Linux").queryParam("operatingSystemVersion", "9")
            .when().get("/20160918/images").then().statusCode(200).extract().path("[0].id");
        Map<String, Object> details = new HashMap<>();
        details.put("compartmentId", compartment);
        details.put("availabilityDomain", AD);
        details.put("displayName", "compute-docker-cloud-config");
        details.put("shape", "VM.Standard.E4.Flex");
        details.put("shapeConfig", Map.of("ocpus", 1, "memoryInGBs", 2));
        details.put("sourceDetails", Map.of("sourceType", "image", "imageId", imageId));
        details.put("createVnicDetails", Map.of("subnetId", network.subnetId()));
        details.put("metadata", Map.of("user_data",
                Base64.getEncoder().encodeToString(cloudConfig.getBytes(StandardCharsets.UTF_8))));
        instanceId = given().contentType("application/json").body(details)
            .when().post("/20160918/instances").then().statusCode(200).extract().path("id");
        awaitState("RUNNING", 600);

        String marker = "";
        for (int i = 0; i < 300 && !marker.contains("jq-"); i++) {
            marker = docker("exec", container(), "sh", "-c", "cat /tmp/cloud-config-marker /tmp/jq-version 2>/dev/null");
            if (!marker.contains("jq-")) {
                Thread.sleep(2000);
            }
        }
        assertTrue(marker.contains("from-cloud-config"), "runcmd ran: " + marker);
        assertTrue(marker.contains("jq-"), "packages installed jq before runcmd: " + marker);
        String file = docker("exec", container(), "stat", "-c", "%a %U %G", "/etc/app/config.ini").trim();
        assertEquals("640 app app", file);
        assertTrue(docker("exec", container(), "cat", "/etc/app/config.ini").contains("greeting=hello"));
        assertTrue(docker("exec", container(), "id", "-nG", "app").contains("wheel"));
        assertTrue(docker("exec", container(), "cat", "/var/log/cloud-init-output.log")
                .contains("floci-oci: #cloud-config applied"));
        given().when().delete("/20160918/instances/" + instanceId).then().statusCode(204);
        awaitState("TERMINATED", 120);
    }

    @Test
    @Order(70)
    void multipartUserDataIsApplied() throws Exception {
        // Terraform's cloudinit_config (Go mime/multipart) frames parts with CRLF but writes each
        // part's content as given, so the scripts keep LF line endings.
        String body = String.join("\r\n",
                "Content-Type: multipart/mixed; boundary=\"MIMEBOUNDARY\"",
                "MIME-Version: 1.0",
                "",
                "--MIMEBOUNDARY",
                "Content-Disposition: attachment; filename=\"setup.sh\"",
                "Content-Transfer-Encoding: 7bit",
                "Content-Type: text/x-shellscript",
                "Mime-Version: 1.0",
                "",
                "#!/bin/sh\necho from-shell-part > /tmp/shell-part-marker\n",
                "--MIMEBOUNDARY",
                "Content-Transfer-Encoding: 7bit",
                "Content-Type: text/cloud-config",
                "Mime-Version: 1.0",
                "",
                "#cloud-config\nruncmd:\n  - echo from-multipart-runcmd > /tmp/multipart-runcmd-marker\n",
                "--MIMEBOUNDARY--",
                "");
        String imageId = given().queryParam("compartmentId", compartment)
                .queryParam("operatingSystem", "Oracle Linux").queryParam("operatingSystemVersion", "9")
            .when().get("/20160918/images").then().statusCode(200).extract().path("[0].id");
        Map<String, Object> details = new HashMap<>();
        details.put("compartmentId", compartment);
        details.put("availabilityDomain", AD);
        details.put("displayName", "compute-docker-multipart");
        details.put("shape", "VM.Standard.E4.Flex");
        details.put("shapeConfig", Map.of("ocpus", 1, "memoryInGBs", 2));
        details.put("sourceDetails", Map.of("sourceType", "image", "imageId", imageId));
        details.put("createVnicDetails", Map.of("subnetId", network.subnetId()));
        details.put("metadata", Map.of("user_data",
                Base64.getEncoder().encodeToString(body.getBytes(StandardCharsets.UTF_8))));
        instanceId = given().contentType("application/json").body(details)
            .when().post("/20160918/instances").then().statusCode(200).extract().path("id");
        awaitState("RUNNING", 600);

        String markers = "";
        for (int i = 0; i < 120 && !markers.contains("from-multipart-runcmd"); i++) {
            markers = docker("exec", container(), "sh", "-c",
                    "cat /tmp/shell-part-marker /tmp/multipart-runcmd-marker 2>/dev/null");
            if (!markers.contains("from-multipart-runcmd")) {
                Thread.sleep(2000);
            }
        }
        assertTrue(markers.contains("from-shell-part"), "the shell part ran: " + markers);
        assertTrue(markers.contains("from-multipart-runcmd"), "the cloud-config part's runcmd ran: " + markers);
        assertTrue(docker("exec", container(), "sh", "-c", "test -x /var/lib/cloud/instance/scripts/setup.sh && echo executable")
                .contains("executable"), "the part keeps its Content-Disposition file name");
        assertTrue(docker("exec", container(), "cat", "/var/log/cloud-init-output.log")
                .contains("floci-oci: multipart user_data applied"));
        given().when().delete("/20160918/instances/" + instanceId).then().statusCode(204);
        awaitState("TERMINATED", 120);
    }

    @Test
    @Order(80)
    void perBootUserDataRunsOnEveryStart() throws Exception {
        String body = String.join("\n",
                "Content-Type: multipart/mixed; boundary=XYZ",
                "MIME-Version: 1.0",
                "",
                "--XYZ",
                "Content-Type: text/x-shellscript",
                "",
                "#!/bin/sh",
                "echo once >> /var/lib/once-marker",
                "--XYZ",
                "Content-Type: text/x-shellscript-per-boot",
                "",
                "#!/bin/sh",
                "echo boot >> /var/lib/per-boot-marker",
                "--XYZ--",
                "");
        String imageId = given().queryParam("compartmentId", compartment)
                .queryParam("operatingSystem", "Oracle Linux").queryParam("operatingSystemVersion", "9")
            .when().get("/20160918/images").then().statusCode(200).extract().path("[0].id");
        Map<String, Object> details = new HashMap<>();
        details.put("compartmentId", compartment);
        details.put("availabilityDomain", AD);
        details.put("displayName", "compute-docker-per-boot");
        details.put("shape", "VM.Standard.E4.Flex");
        details.put("shapeConfig", Map.of("ocpus", 1, "memoryInGBs", 2));
        details.put("sourceDetails", Map.of("sourceType", "image", "imageId", imageId));
        details.put("createVnicDetails", Map.of("subnetId", network.subnetId()));
        details.put("metadata", Map.of("user_data",
                Base64.getEncoder().encodeToString(body.getBytes(StandardCharsets.UTF_8))));
        instanceId = given().contentType("application/json").body(details)
            .when().post("/20160918/instances").then().statusCode(200).extract().path("id");
        awaitState("RUNNING", 600);
        assertEquals(1, awaitLines("/var/lib/per-boot-marker", 1), "the per-boot part ran on the first boot");

        given().when().post("/20160918/instances/" + instanceId + "?action=STOP").then().statusCode(200);
        awaitState("STOPPED", 120);
        given().when().post("/20160918/instances/" + instanceId + "?action=START").then().statusCode(200);
        awaitState("RUNNING", 120);

        assertEquals(2, awaitLines("/var/lib/per-boot-marker", 2), "the per-boot part ran again on START");
        assertEquals("once", docker("exec", container(), "cat", "/var/lib/once-marker").strip(),
                "the plain shell part ran on the first boot only");
        given().when().delete("/20160918/instances/" + instanceId).then().statusCode(204);
        awaitState("TERMINATED", 120);
    }

    /** The line count of {@code path} in the guest once it reaches {@code expected}, or after 4 minutes. */
    private int awaitLines(String path, int expected) throws Exception {
        int lines = 0;
        for (int i = 0; i < 120; i++) {
            String count = docker("exec", container(), "sh", "-c", "cat " + path + " 2>/dev/null | wc -l").strip();
            lines = count.isEmpty() ? 0 : Integer.parseInt(count);
            if (lines >= expected) {
                return lines;
            }
            Thread.sleep(2000);
        }
        return lines;
    }

    @Test
    @Order(85)
    void launchCreatedVolumeIsMountedAtBootKeptOnTerminateAndReadByASecondInstance() throws Exception {
        String imageId = given().queryParam("compartmentId", compartment)
                .queryParam("operatingSystem", "Oracle Linux").queryParam("operatingSystemVersion", "9")
            .when().get("/20160918/images").then().statusCode(200).extract().path("[0].id");

        Map<String, Object> firstDetails = new HashMap<>();
        firstDetails.put("compartmentId", compartment);
        firstDetails.put("availabilityDomain", AD);
        firstDetails.put("displayName", "compute-docker-launch-vol-1");
        firstDetails.put("shape", "VM.Standard.E4.Flex");
        firstDetails.put("shapeConfig", Map.of("ocpus", 1, "memoryInGBs", 2));
        firstDetails.put("sourceDetails", Map.of("sourceType", "image", "imageId", imageId));
        firstDetails.put("createVnicDetails", Map.of("subnetId", network.subnetId()));
        firstDetails.put("launchVolumeAttachments", List.of(Map.of(
                "type", "paravirtualized",
                "displayName", "docker-launch-created",
                "launchCreateVolumeDetails", Map.of(
                        "volumeCreationType", "ATTRIBUTES",
                        "sizeInGBs", 50,
                        "displayName", "docker-launch-data"))));

        instanceId = given().contentType("application/json").body(firstDetails)
            .when().post("/20160918/instances").then().statusCode(200).extract().path("id");
        awaitState("RUNNING", 600);

        Response attachments = given().queryParam("compartmentId", compartment).queryParam("instanceId", instanceId)
            .when().get("/20160918/volumeAttachments").then().statusCode(200).extract().response();
        String launchVolumeId = attachments.path("[0].volumeId");
        assertEquals("ATTACHED", attachments.path("[0].lifecycleState"));
        assertEquals(Boolean.TRUE, attachments.path("[0].isVolumeCreatedDuringLaunch"));

        docker("exec", container(), "sh", "-c", "echo launch-persisted > /mnt/oraclevdb/marker");

        given().when().delete("/20160918/instances/" + instanceId).then().statusCode(204);
        awaitState("TERMINATED", 120);
        given().when().get("/20160918/volumes/" + launchVolumeId)
            .then().statusCode(200).body("lifecycleState", equalTo("AVAILABLE"));

        Map<String, Object> secondDetails = new HashMap<>();
        secondDetails.put("compartmentId", compartment);
        secondDetails.put("availabilityDomain", AD);
        secondDetails.put("displayName", "compute-docker-launch-vol-2");
        secondDetails.put("shape", "VM.Standard.E4.Flex");
        secondDetails.put("shapeConfig", Map.of("ocpus", 1, "memoryInGBs", 2));
        secondDetails.put("sourceDetails", Map.of("sourceType", "image", "imageId", imageId));
        secondDetails.put("createVnicDetails", Map.of("subnetId", network.subnetId()));
        secondDetails.put("launchVolumeAttachments", List.of(Map.of(
                "type", "paravirtualized",
                "displayName", "docker-launch-reattach",
                "volumeId", launchVolumeId)));

        instanceId = given().contentType("application/json").body(secondDetails)
            .when().post("/20160918/instances").then().statusCode(200).extract().path("id");
        awaitState("RUNNING", 600);

        String content = docker("exec", container(), "cat", "/mnt/oraclevdb/marker").trim();
        assertEquals("launch-persisted", content);

        given().when().delete("/20160918/instances/" + instanceId).then().statusCode(204);
        awaitState("TERMINATED", 120);
    }

    @Test
    @Order(100)
    void cleanUp() throws Exception {
        for (String id : docker("ps", "-aq", "--filter", "label=io.floci.service=compute").lines().toList()) {
            docker("rm", "-f", id);
        }
        for (String volume : docker("volume", "ls", "-q").lines().filter(v -> v.contains("compute-volume-")).toList()) {
            docker("volume", "rm", "-f", volume);
        }
        for (String image : docker("images", "--format", "{{.Repository}}:{{.Tag}}").lines()
                .filter(i -> i.contains("compute-boot-") || i.contains("compute-image-")).toList()) {
            docker("rmi", "-f", image);
        }
    }

    private String attachVolume() {
        return given().contentType("application/json")
                .body(Map.of("type", "paravirtualized", "instanceId", instanceId, "volumeId", volumeId))
            .when().post("/20160918/volumeAttachments").then().statusCode(200).extract().path("id");
    }

    private void awaitAttachment(String state, int seconds) throws InterruptedException {
        String current = "";
        for (int i = 0; i < seconds; i++) {
            current = given().when().get("/20160918/volumeAttachments/" + attachmentId)
                .then().statusCode(200).extract().path("lifecycleState");
            if (state.equals(current)) {
                return;
            }
            Thread.sleep(1000);
        }
        fail("volume attachment " + attachmentId + " is " + current + ", not " + state);
    }

    /** The recreated container has a new address; the metadata service answers it once it is recorded. */
    private void awaitMetadata() throws Exception {
        String answer = "";
        for (int i = 0; i < 30 && !instanceId.equals(answer.trim()); i++) {
            answer = docker("exec", container(), "curl", "-s", "-H", "Authorization: Bearer Oracle",
                    "http://host.docker.internal:" + RestAssured.port + "/opc/v2/instance/id");
            Thread.sleep(1000);
        }
        assertEquals(instanceId, answer.trim(), "the metadata service answers the recreated container");
    }

    private String container() throws Exception {
        return docker("ps", "-q", "--filter", "label=" + LABEL + "=" + instanceId).trim();
    }

    private void awaitState(String state, int seconds) throws InterruptedException {
        String current = "";
        for (int i = 0; i < seconds; i++) {
            current = given().when().get("/20160918/instances/" + instanceId)
                .then().statusCode(200).extract().path("lifecycleState");
            if (state.equals(current)) {
                return;
            }
            Thread.sleep(1000);
        }
        fail("instance " + instanceId + " is " + current + ", not " + state);
    }

    private String sshKey() throws Exception {
        Path dir = Files.createTempDirectory("compute-docker");
        key = dir.resolve("id_ed25519");
        if (commandExists("ssh-keygen")) {
            run("ssh-keygen", "-q", "-t", "ed25519", "-N", "", "-f", key.toString());
            return Files.readString(dir.resolve("id_ed25519.pub")).trim();
        }
        return "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIHf1oCi6xaRyEY4sgbTVdgDkPVYvpOOUW4Ne4QGbVD5l floci-test";
    }

    private void assumeMetadataKnowsTheGuestByAddress() throws Exception {
        if (dockerDesktop == null) {
            dockerDesktop = docker("info", "--format", "{{.OperatingSystem}}").contains("Docker Desktop");
        }
        assumeFalse(dockerDesktop,
                "the metadata service sees every guest as one address when floci-oci runs on a Docker Desktop host"
                        + " (docs/services/compute.md); run floci-oci in a container to cover it");
    }

    private static boolean commandExists(String command) {
        try {
            Process process = new ProcessBuilder("sh", "-c", "command -v " + command).start();
            return process.waitFor(5, TimeUnit.SECONDS) && process.exitValue() == 0;
        } catch (IOException | InterruptedException e) {
            return false;
        }
    }

    private static String docker(String... args) throws Exception {
        List<String> command = new ArrayList<>();
        command.add("docker");
        command.addAll(List.of(args));
        return run(command.toArray(new String[0]));
    }

    private static String run(String... command) throws Exception {
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        process.waitFor(120, TimeUnit.SECONDS);
        return output;
    }

    private static int freePort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException("No free port", e);
        }
    }

    /** {@code base-url} keeps its default port, which nothing listens on: an instance must not depend on it. */
    public static class RealComputeProfile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci-oci.services.compute.mock", "false",
                    "quarkus.http.test-port", String.valueOf(PORT),
                    "floci-oci.port", String.valueOf(PORT));
        }
    }
}
