package io.floci.oci.services.compute;

import io.floci.core.storage.InMemoryStorage;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.NetworkReferences;
import io.floci.oci.core.common.OciContext;
import io.floci.oci.core.common.OciEvents;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.workrequest.StoredWorkRequest;
import io.floci.oci.core.workrequest.WorkRequestService;
import io.floci.oci.services.compute.model.StoredBootVolume;
import io.floci.oci.services.compute.model.StoredBootVolumeAttachment;
import io.floci.oci.services.compute.model.StoredImage;
import io.floci.oci.services.compute.model.StoredInstance;
import io.floci.oci.services.compute.model.StoredVnicAttachment;
import io.floci.oci.services.compute.model.StoredVolume;
import io.floci.oci.services.compute.model.StoredVolumeAttachment;
import io.floci.oci.testing.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.AdditionalMatchers.aryEq;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class ComputeServiceTest {

    private static final String TENANCY = "ocid1.tenancy.oc1..unittesttenancy";
    private static final String COMPARTMENT = "ocid1.compartment.oc1..unittestcompartment";
    private static final String AD = "Floc:US-ASHBURN-AD-1";
    private static final String SUBNET = "ocid1.subnet.oc1.iad.unittestsubnet";
    private static final String VNIC = "ocid1.vnic.oc1.iad.unittestvnic";
    private static final String IMAGE = ComputeCatalog.IMAGES.get(0).id("oc1", "iad");

    private EmulatorConfig config;
    private WorkRequestService workRequests;
    private NetworkReferences network;
    private ComputeInstanceManager manager;
    private MutableClock clock;
    private InMemoryStorage<String, StoredInstance> instances;
    private InMemoryStorage<String, StoredVnicAttachment> vnicAttachments;
    private InMemoryStorage<String, StoredBootVolume> bootVolumes;
    private InMemoryStorage<String, StoredBootVolumeAttachment> bootAttachments;
    private InMemoryStorage<String, StoredVolume> volumes;
    private InMemoryStorage<String, StoredVolumeAttachment> volumeAttachments;
    private InMemoryStorage<String, StoredImage> images;
    private List<OciEvents.Event> events;
    private ComputeService mock;
    private ComputeService real;

    @BeforeEach
    void setUp() {
        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        lenient().when(config.defaultTenancyId()).thenReturn(TENANCY);
        lenient().when(config.defaultRealm()).thenReturn("oc1");
        lenient().when(config.defaultRegion()).thenReturn("us-ashburn-1");
        lenient().when(config.hostname()).thenReturn(Optional.empty());
        lenient().when(config.services().compute().mock()).thenReturn(false);
        lenient().when(config.services().compute().terminatedRetentionSeconds()).thenReturn(3600L);
        workRequests = new WorkRequestService(new InMemoryStorage<>(), config);
        network = mock(NetworkReferences.class);
        lenient().when(network.attachVnic(any())).thenReturn(VNIC);
        manager = mock(ComputeInstanceManager.class);
        lenient().when(manager.start(any(), any(), anyMap(), anyList()))
                .thenReturn(new ComputeInstanceManager.Started("172.18.0.9", 12200));
        lenient().when(manager.containerName(any())).thenReturn("floci-oci-compute-x");
        clock = new MutableClock();
        instances = new InMemoryStorage<>();
        vnicAttachments = new InMemoryStorage<>();
        bootVolumes = new InMemoryStorage<>();
        bootAttachments = new InMemoryStorage<>();
        volumes = new InMemoryStorage<>();
        volumeAttachments = new InMemoryStorage<>();
        images = new InMemoryStorage<>();
        events = new CopyOnWriteArrayList<>();
        mock = service(null);
        real = service(manager);
    }

    private ComputeService service(ComputeInstanceManager withManager) {
        return new ComputeService(instances, vnicAttachments, bootVolumes, bootAttachments, volumes, volumeAttachments, images,
                config, null,
                workRequests, withManager, OciContext.fromConfig(config), network, vnicId -> "10.0.1.2",
                ad -> ad.equalsIgnoreCase(AD), new InMemoryStorage<>(), ad -> Optional.empty(), (tenancy, region, task) -> task.run(), clock, Runnable::run, events::add);
    }

    private static Map<String, Object> details() {
        Map<String, Object> details = new HashMap<>();
        details.put("compartmentId", COMPARTMENT);
        details.put("availabilityDomain", AD);
        details.put("displayName", "web");
        details.put("shape", "VM.Standard.E4.Flex");
        details.put("shapeConfig", Map.of("ocpus", 2, "memoryInGBs", 8));
        details.put("sourceDetails", Map.of("sourceType", "image", "imageId", IMAGE));
        details.put("createVnicDetails", Map.of("subnetId", SUBNET, "hostnameLabel", "web"));
        details.put("metadata", Map.of("ssh_authorized_keys", "ssh-ed25519 AAAA test"));
        return details;
    }

    private StoredWorkRequest workRequest(String id) {
        return workRequests.get(ComputeService.WR_SERVICE, id);
    }

    @Test
    void mockModeLaunchesARunningInstanceWithItsAttachmentsAndBootVolume() {
        ComputeService.Changed launched = mock.launch(details());

        StoredInstance instance = launched.instance();
        assertEquals("RUNNING", instance.getLifecycleState());
        assertTrue(instance.getId().startsWith("ocid1.instance.oc1.iad."));
        assertEquals(VNIC, instance.getVnicId());
        assertEquals("10.0.1.2", instance.getPrivateIp());
        assertEquals("FAULT-DOMAIN-1", instance.getFaultDomain());
        assertEquals(Map.of("ssh_authorized_keys", "ssh-ed25519 AAAA test"), instance.getMetadata());

        StoredVnicAttachment vnic = mock.getVnicAttachment(instance.getVnicAttachmentId());
        assertEquals("ATTACHED", vnic.lifecycleState());
        assertEquals(VNIC, vnic.vnicId());
        assertEquals(SUBNET, vnic.subnetId());
        StoredBootVolume volume = mock.getBootVolume(instance.getBootVolumeId());
        assertEquals("AVAILABLE", volume.lifecycleState());
        assertEquals(ComputeCatalog.DEFAULT_BOOT_VOLUME_GBS, volume.sizeInGBs());
        assertEquals(List.of(mock.getBootVolumeAttachment(instance.getBootVolumeAttachmentId())),
                mock.listBootVolumeAttachments(AD, COMPARTMENT, instance.getId(), null));

        StoredWorkRequest wr = workRequest(launched.workRequestId());
        assertEquals("SUCCEEDED", wr.getStatus());
        assertEquals("instance", wr.getResources().get(0).getEntityType());
        assertEquals("CREATED", wr.getResources().get(0).getActionType());

        ArgumentCaptor<NetworkReferences.VnicRequest> request = ArgumentCaptor.forClass(NetworkReferences.VnicRequest.class);
        verify(network).attachVnic(request.capture());
        assertEquals("web", request.getValue().hostnameLabel());
        assertTrue(request.getValue().allocatePrivateIp(), "mock mode takes an address from the subnet");
    }

    @Test
    void theShapeConfigIsResolvedFromTheShape() {
        Map<String, Object> shapeConfig = asMap(mock.launch(details()).instance().getAttributes().get("shapeConfig"));
        assertEquals(2.0, shapeConfig.get("ocpus"));
        assertEquals(8.0, shapeConfig.get("memoryInGBs"));
        assertEquals(4, shapeConfig.get("vcpus"));
        assertNotNull(shapeConfig.get("processorDescription"));
    }

    @Test
    void launchRefusesWhatItCannotRun() {
        Map<String, Object> unknownImage = details();
        unknownImage.put("sourceDetails", Map.of("sourceType", "image", "imageId", "ocid1.image.oc1.iad.nope"));
        assertEquals("RelatedResourceNotAuthorizedOrNotFound",
                assertThrows(OciException.class, () -> mock.launch(unknownImage)).getCode());

        Map<String, Object> bootVolume = details();
        bootVolume.put("sourceDetails", Map.of("sourceType", "bootVolume", "bootVolumeId", "ocid1.bootvolume.oc1.iad.x"));
        assertEquals("RelatedResourceNotAuthorizedOrNotFound",
                assertThrows(OciException.class, () -> mock.launch(bootVolume)).getCode());

        Map<String, Object> badShape = details();
        badShape.put("shape", "VM.Nope");
        assertEquals("InvalidParameter", assertThrows(OciException.class, () -> mock.launch(badShape)).getCode());

        Map<String, Object> fixed = details();
        fixed.put("shape", "VM.Standard.E2.1.Micro");
        assertEquals("InvalidParameter", assertThrows(OciException.class, () -> mock.launch(fixed)).getCode());

        Map<String, Object> noSubnet = details();
        noSubnet.remove("createVnicDetails");
        assertEquals("MissingParameter", assertThrows(OciException.class, () -> mock.launch(noSubnet)).getCode());

        Map<String, Object> badAd = details();
        badAd.put("availabilityDomain", "Floc:NOPE-AD-1");
        assertEquals("InvalidParameter", assertThrows(OciException.class, () -> mock.launch(badAd)).getCode());
    }

    @Test
    void mockModeActionsMoveStraightToTheirState() {
        String id = mock.launch(details()).instance().getId();

        assertEquals("STOPPED", mock.action(id, "STOP", null).getLifecycleState());
        assertEquals("STOPPED", mock.action(id, "SOFTSTOP", null).getLifecycleState(), "a repeated stop is a no-op");
        OciException reset = assertThrows(OciException.class, () -> mock.action(id, "RESET", null));
        assertEquals(409, reset.getHttpStatus());
        assertEquals("IncorrectState", reset.getCode());
        assertEquals("RUNNING", mock.action(id, "START", null).getLifecycleState());
        assertEquals("RUNNING", mock.action(id, "SOFTRESET", null).getLifecycleState());
        assertEquals("InvalidParameter", assertThrows(OciException.class, () -> mock.action(id, "NAP", null)).getCode());
        assertEquals(501, assertThrows(OciException.class,
                () -> mock.action(id, "SENDDIAGNOSTICINTERRUPT", null)).getHttpStatus());
    }

    @Test
    void ifMatchGuardsActionsAndUpdates() {
        StoredInstance instance = mock.launch(details()).instance();
        assertEquals("NoEtagMatch", assertThrows(OciException.class,
                () -> mock.action(instance.getId(), "STOP", "stale")).getCode());
        assertEquals("NoEtagMatch", assertThrows(OciException.class,
                () -> mock.update(instance.getId(), Map.of("displayName", "x"), "stale")).getCode());
    }

    @Test
    void updateChangesNamesTagsMetadataAndTheShape() {
        String id = mock.launch(details()).instance().getId();
        ComputeService.Changed updated = mock.update(id, Map.of("displayName", "api",
                "freeformTags", Map.of("env", "dev"),
                "metadata", Map.of("ssh_authorized_keys", "ssh-ed25519 AAAA test", "role", "api"),
                "shapeConfig", Map.of("ocpus", 4, "memoryInGBs", 16)), null);

        assertEquals("api", updated.instance().getDisplayName());
        assertEquals(Map.of("env", "dev"), updated.instance().getFreeformTags());
        assertEquals(Map.of("ssh_authorized_keys", "ssh-ed25519 AAAA test", "role", "api"),
                updated.instance().getMetadata());
        assertEquals(4.0, asMap(updated.instance().getAttributes().get("shapeConfig")).get("ocpus"));
        StoredWorkRequest wr = workRequest(updated.workRequestId());
        assertEquals("SUCCEEDED", wr.getStatus());
        assertEquals("UPDATED", wr.getResources().get(0).getActionType());
        assertEquals(id, wr.getResources().get(0).getIdentifier());
    }

    @Test
    void updateRefusesToChangeRemoveOrAddUserDataOrSshKeys() {
        Map<String, Object> details = details();
        details.put("metadata", Map.of("ssh_authorized_keys", "ssh-ed25519 AAAA test", "user_data", "ZWNobyBo"));
        String id = mock.launch(details).instance().getId();

        for (Map<String, String> metadata : List.of(
                Map.of("ssh_authorized_keys", "ssh-ed25519 AAAA test", "user_data", "ZWNobyBp"),
                Map.of("ssh_authorized_keys", "ssh-ed25519 AAAA test"),
                Map.of("ssh_authorized_keys", "ssh-ed25519 BBBB other", "user_data", "ZWNobyBo"),
                Map.of("user_data", "ZWNobyBo"))) {
            OciException refused = assertThrows(OciException.class,
                    () -> mock.update(id, Map.of("metadata", metadata), null), metadata.toString());
            assertEquals("InvalidParameter", refused.getCode());
            assertEquals(400, refused.getHttpStatus());
        }
        assertEquals("ZWNobyBo", mock.get(id).getMetadata().get("user_data"));

        String added = mock.launch(details()).instance().getId();
        assertEquals("InvalidParameter", assertThrows(OciException.class, () -> mock.update(added,
                Map.of("metadata", Map.of("ssh_authorized_keys", "ssh-ed25519 AAAA test", "user_data", "ZWNobyBo")),
                null)).getCode());

        mock.update(id, Map.of("metadata",
                Map.of("ssh_authorized_keys", "ssh-ed25519 AAAA test", "user_data", "ZWNobyBo", "role", "web")), null);
        assertEquals("web", mock.get(id).getMetadata().get("role"));
    }

    @Test
    void terminateDetachesTheVnicAndKeepsTheRecordForTheRetention() {
        StoredInstance instance = mock.launch(details()).instance();
        mock.terminate(instance.getId(), null, null);

        StoredInstance terminated = mock.get(instance.getId());
        assertEquals("TERMINATED", terminated.getLifecycleState());
        verify(network).detachVnic(VNIC);
        assertEquals("DETACHED", mock.getVnicAttachment(instance.getVnicAttachmentId()).lifecycleState());
        assertEquals("TERMINATED", mock.getBootVolume(instance.getBootVolumeId()).lifecycleState());
        assertEquals(409, assertThrows(OciException.class,
                () -> mock.action(instance.getId(), "START", null)).getHttpStatus());
        assertDoesNotThrow(() -> mock.terminate(instance.getId(), null, null), "a second terminate is a no-op");
        assertEquals(List.of(), mock.resourcesIn(TENANCY, COMPARTMENT));

        clock.advance(Duration.ofSeconds(3601));
        assertEquals("NotAuthorizedOrNotFound", assertThrows(OciException.class,
                () -> mock.get(instance.getId())).getCode());
    }

    @Test
    void preserveBootVolumeKeepsItAvailable() {
        StoredInstance instance = mock.launch(details()).instance();
        mock.terminate(instance.getId(), null, true);
        assertEquals("AVAILABLE", mock.getBootVolume(instance.getBootVolumeId()).lifecycleState());
        assertEquals(List.of("boot volume " + instance.getBootVolumeId()), mock.resourcesIn(TENANCY, COMPARTMENT));
    }

    @Test
    void realModeStartsTheContainerProvisionsAndRunsTheUserData() {
        Map<String, Object> details = details();
        String script = "#!/bin/sh\necho hi > /tmp/marker\n";
        details.put("metadata", Map.of("ssh_authorized_keys", "ssh-ed25519 AAAA test",
                "user_data", Base64.getEncoder().encodeToString(script.getBytes(StandardCharsets.UTF_8))));
        ComputeService.Changed launched = real.launch(details);

        StoredInstance instance = real.get(launched.instance().getId());
        assertEquals("RUNNING", instance.getLifecycleState());
        assertEquals(12200, instance.getSshHostPort());
        assertEquals("SUCCEEDED", workRequest(launched.workRequestId()).getStatus());
        InOrder order = inOrder(manager, network);
        order.verify(manager).start(any(), eq(ComputeCatalog.IMAGES.get(0)), anyMap(), anyList());
        order.verify(network).setVnicPrivateIp(VNIC, "172.18.0.9");
        order.verify(manager).provision(any(), eq("opc"), eq("ssh-ed25519 AAAA test"));
        order.verify(manager).runUserData(any(), aryEq(script.getBytes(StandardCharsets.UTF_8)));
        assertEquals("172.18.0.9", instance.getPrivateIp());
        assertEquals(Optional.of(instance.getId()), real.instanceAt("172.18.0.9").map(StoredInstance::getId));

        ArgumentCaptor<NetworkReferences.VnicRequest> request = ArgumentCaptor.forClass(NetworkReferences.VnicRequest.class);
        verify(network).attachVnic(request.capture());
        assertFalse(request.getValue().allocatePrivateIp(), "real mode takes the container's address");
    }

    @Test
    void cloudConfigUserDataRunsAsTheScriptFlociBuildsFromIt() {
        Map<String, Object> details = details();
        String config = "#cloud-config\nruncmd:\n  - echo from-cloud-config > /tmp/marker\nhostname: web\n";
        details.put("metadata", Map.of("user_data",
                Base64.getEncoder().encodeToString(config.getBytes(StandardCharsets.UTF_8))));

        real.launch(details);

        ArgumentCaptor<byte[]> captured = ArgumentCaptor.forClass(byte[].class);
        verify(manager).runUserData(any(), captured.capture());
        String script = new String(captured.getValue(), StandardCharsets.UTF_8);
        assertTrue(script.startsWith("#!/bin/sh\n"));
        assertTrue(script.contains("sh -c 'echo from-cloud-config > /tmp/marker'"));
    }

    @Test
    void unreadableCloudConfigIsNotRun() {
        Map<String, Object> details = details();
        details.put("metadata", Map.of("user_data", Base64.getEncoder()
                .encodeToString("#cloud-config\n- not\n- a mapping\n".getBytes(StandardCharsets.UTF_8))));

        real.launch(details);

        verify(manager, never()).runUserData(any(), any(byte[].class));
    }

    @Test
    void multipartUserDataRunsOnceWithEveryPart() {
        String body = String.join("\r\n",
                "Content-Type: multipart/mixed; boundary=\"MIMEBOUNDARY\"",
                "MIME-Version: 1.0",
                "",
                "--MIMEBOUNDARY",
                "Content-Type: text/x-shellscript",
                "",
                "#!/bin/sh",
                "echo from-shell-part > /tmp/shell-marker",
                "--MIMEBOUNDARY",
                "Content-Type: text/cloud-config",
                "",
                "#cloud-config",
                "runcmd:",
                "  - echo from-cloud-config > /tmp/marker",
                "--MIMEBOUNDARY--",
                "");
        Map<String, Object> details = details();
        details.put("metadata", Map.of("user_data",
                Base64.getEncoder().encodeToString(body.getBytes(StandardCharsets.UTF_8))));

        real.launch(details);

        ArgumentCaptor<byte[]> captured = ArgumentCaptor.forClass(byte[].class);
        verify(manager, times(1)).runUserData(any(), captured.capture());
        String script = new String(captured.getValue(), StandardCharsets.UTF_8);
        String shell = Base64.getEncoder().encodeToString(
                "#!/bin/sh\r\necho from-shell-part > /tmp/shell-marker".getBytes(StandardCharsets.UTF_8));
        assertTrue(script.contains(shell), script);
        assertTrue(script.contains("sh -c 'echo from-cloud-config > /tmp/marker'"));
    }

    @Test
    void gzippedScriptUserDataRunsUnchanged() throws Exception {
        String script = "#!/bin/sh\necho zipped > /tmp/marker\n";
        ByteArrayOutputStream zipped = new ByteArrayOutputStream();
        try (GZIPOutputStream out = new GZIPOutputStream(zipped)) {
            out.write(script.getBytes(StandardCharsets.UTF_8));
        }
        Map<String, Object> details = details();
        details.put("metadata", Map.of("user_data", Base64.getEncoder().encodeToString(zipped.toByteArray())));

        real.launch(details);

        verify(manager).runUserData(any(), aryEq(script.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void multipartUserDataWithOnlyUnsupportedPartsIsNotRun() {
        String body = String.join("\n",
                "Content-Type: multipart/mixed; boundary=XYZ",
                "MIME-Version: 1.0",
                "",
                "--XYZ",
                "Content-Type: text/x-include-url",
                "",
                "#include https://example.com/user-data",
                "--XYZ",
                "Content-Type: text/jinja2",
                "",
                "## template: jinja",
                "--XYZ--",
                "");
        Map<String, Object> details = details();
        details.put("metadata", Map.of("user_data",
                Base64.getEncoder().encodeToString(body.getBytes(StandardCharsets.UTF_8))));

        real.launch(details);

        verify(manager, never()).runUserData(any(), any(byte[].class));
    }

    @Test
    void realModeLaunchFailureTerminatesTheInstanceAndFailsTheWorkRequest() {
        when(manager.start(any(), any(), anyMap(), anyList())).thenThrow(new IllegalStateException("pull failed"));
        ComputeService.Changed launched = real.launch(details());

        assertEquals("TERMINATED", real.get(launched.instance().getId()).getLifecycleState());
        assertEquals("FAILED", workRequest(launched.workRequestId()).getStatus());
        verify(network).detachVnic(VNIC);
        verify(manager).remove(any());
    }

    @Test
    void startAndResetRunOnlyTheEveryBootPartsOfTheUserData() {
        String body = String.join("\n",
                "Content-Type: multipart/mixed; boundary=XYZ",
                "MIME-Version: 1.0",
                "",
                "--XYZ",
                "Content-Type: text/x-shellscript",
                "",
                "#!/bin/sh",
                "echo once",
                "--XYZ",
                "Content-Type: text/x-shellscript-per-boot",
                "",
                "#!/bin/sh",
                "echo every boot",
                "--XYZ--");
        Map<String, Object> details = details();
        details.put("metadata", Map.of("user_data",
                Base64.getEncoder().encodeToString(body.getBytes(StandardCharsets.UTF_8))));
        String id = real.launch(details).instance().getId();
        when(manager.resume(any())).thenReturn(Optional.of("172.18.0.10"));
        when(manager.restart(any())).thenReturn("172.18.0.10");

        afterAction(id, "STOP");
        assertEquals("RUNNING", afterAction(id, "START"));
        assertEquals("RUNNING", afterAction(id, "RESET"));

        ArgumentCaptor<byte[]> captured = ArgumentCaptor.forClass(byte[].class);
        verify(manager, times(3)).runUserData(any(), captured.capture());
        String once = Base64.getEncoder().encodeToString("#!/bin/sh\necho once".getBytes(StandardCharsets.UTF_8));
        String everyBoot = Base64.getEncoder().encodeToString(
                "#!/bin/sh\necho every boot".getBytes(StandardCharsets.UTF_8));
        List<String> scripts = captured.getAllValues().stream()
                .map(script -> new String(script, StandardCharsets.UTF_8)).toList();
        assertTrue(scripts.get(0).contains(once) && scripts.get(0).contains(everyBoot), scripts.get(0));
        for (String later : scripts.subList(1, 3)) {
            assertTrue(later.contains(everyBoot), later);
            assertFalse(later.contains(once), later);
        }
    }

    @Test
    void userDataWithoutEveryBootPartsDoesNotRunOnStart() {
        Map<String, Object> details = details();
        details.put("metadata", Map.of("user_data", Base64.getEncoder()
                .encodeToString("#cloud-config\nruncmd: [echo once]\n".getBytes(StandardCharsets.UTF_8))));
        String id = real.launch(details).instance().getId();
        when(manager.resume(any())).thenReturn(Optional.of("172.18.0.10"));

        afterAction(id, "STOP");
        assertEquals("RUNNING", afterAction(id, "START"));

        verify(manager, times(1)).runUserData(any(), any(byte[].class));
    }

    @Test
    void cloudConfigBootcmdRunsAgainOnStart() {
        Map<String, Object> details = details();
        details.put("metadata", Map.of("user_data", Base64.getEncoder().encodeToString(
                "#cloud-config\nbootcmd: [echo early]\nruncmd: [echo once]\n".getBytes(StandardCharsets.UTF_8))));
        String id = real.launch(details).instance().getId();
        when(manager.resume(any())).thenReturn(Optional.of("172.18.0.10"));

        afterAction(id, "STOP");
        afterAction(id, "START");

        ArgumentCaptor<byte[]> captured = ArgumentCaptor.forClass(byte[].class);
        verify(manager, times(2)).runUserData(any(), captured.capture());
        String later = new String(captured.getAllValues().get(1), StandardCharsets.UTF_8);
        assertTrue(later.contains("sh -c 'echo early'"), later);
        assertFalse(later.contains("echo once"), later);
    }

    @Test
    void aResetCancelsThePendingEveryBootRunOfTheBootBefore() {
        Map<String, Object> details = details();
        details.put("metadata", Map.of("user_data", Base64.getEncoder().encodeToString(
                "#cloud-config\nbootcmd: [echo early]\n".getBytes(StandardCharsets.UTF_8))));
        String id = real.launch(details).instance().getId();
        afterAction(id, "STOP");
        when(manager.resume(any())).thenReturn(Optional.of("172.18.0.10"));
        when(manager.restart(any())).thenReturn("172.18.0.10");
        List<Runnable> queue = new ArrayList<>();
        ComputeService service = queued(queue);

        service.action(id, "START", null);
        queue.remove(0).run();
        assertEquals("RUNNING", service.get(id).getLifecycleState());
        service.action(id, "RESET", null);
        while (!queue.isEmpty()) {
            queue.remove(0).run();
        }

        assertEquals("RUNNING", service.get(id).getLifecycleState());
        verify(manager, times(2)).runUserData(any(), any(byte[].class));
    }

    @Test
    void aRestartThatInterruptedAStartFinishesItAndRunsTheEveryBootUserData() {
        Map<String, Object> details = details();
        details.put("metadata", Map.of("user_data", Base64.getEncoder().encodeToString(
                "#cloud-config\nbootcmd: [echo early]\nruncmd: [echo once]\n".getBytes(StandardCharsets.UTF_8))));
        String id = real.launch(details).instance().getId();
        StoredInstance interrupted = instances.get(id).orElseThrow();
        interrupted.setLifecycleState("STARTING");
        instances.put(id, interrupted);
        when(manager.resume(any())).thenReturn(Optional.of("172.18.0.10"));

        real.restartPersisted();

        assertEquals("RUNNING", real.get(id).getLifecycleState());
        ArgumentCaptor<byte[]> captured = ArgumentCaptor.forClass(byte[].class);
        verify(manager, times(2)).runUserData(any(), captured.capture());
        String later = new String(captured.getAllValues().get(1), StandardCharsets.UTF_8);
        assertTrue(later.contains("sh -c 'echo early'"), later);
        assertFalse(later.contains("echo once"), later);
    }

    @Test
    void aRestartLeavesTheUserDataOfARunningInstanceAlone() {
        Map<String, Object> details = details();
        details.put("metadata", Map.of("user_data", Base64.getEncoder().encodeToString(
                "#cloud-config\nbootcmd: [echo early]\n".getBytes(StandardCharsets.UTF_8))));
        String id = real.launch(details).instance().getId();
        when(manager.resume(any())).thenReturn(Optional.of("172.18.0.10"));

        real.restartPersisted();

        assertEquals("RUNNING", real.get(id).getLifecycleState());
        verify(manager, times(1)).runUserData(any(), any(byte[].class));
    }

    @Test
    void realModeStopStartResetAndTerminateDriveTheContainer() {
        String id = real.launch(details()).instance().getId();
        when(manager.resume(any())).thenReturn(Optional.of("172.18.0.10"));
        when(manager.restart(any())).thenReturn("172.18.0.10");

        assertEquals("STOPPED", afterAction(id, "STOP"));
        verify(manager).stop(any());
        assertEquals("RUNNING", afterAction(id, "START"));
        verify(manager).resume(any());
        assertEquals("RUNNING", afterAction(id, "RESET"));
        verify(manager).restart(any());

        String workRequestId = real.terminate(id, null, null);
        assertEquals("TERMINATED", real.get(id).getLifecycleState());
        assertEquals("SUCCEEDED", workRequest(workRequestId).getStatus());
        verify(manager).remove(any());
    }

    @Test
    void aRefusedStopKeepsTheInstanceRunningAndRetryable() {
        String id = real.launch(details()).instance().getId();
        doThrow(new IllegalStateException("Docker refused to stop")).doNothing().when(manager).stop(any());

        assertEquals("RUNNING", afterAction(id, "STOP"));
        assertTrue(real.get(id).getLifecycleDetails().contains("Docker refused to stop"));
        assertEquals(Optional.of(id), real.instanceAt("172.18.0.9").map(StoredInstance::getId),
                "the container still runs, so the metadata service still answers it");

        assertEquals("STOPPED", afterAction(id, "STOP"));
        verify(manager, times(2)).stop(any());
    }

    @Test
    void startRecreatesAContainerThatIsGone() {
        String id = real.launch(details()).instance().getId();
        afterAction(id, "STOP");
        when(manager.resume(any())).thenReturn(Optional.empty());

        assertEquals("RUNNING", afterAction(id, "START"));
        verify(manager, times(2)).start(any(), any(), anyMap(), anyList());
    }

    @Test
    void theMetadataServiceKnowsOnlyARunningContainersCurrentAddress() {
        String first = real.launch(details()).instance().getId();
        assertEquals(Optional.of(first), real.instanceAt("172.18.0.9").map(StoredInstance::getId));

        afterAction(first, "STOP");
        assertEquals(Optional.empty(), real.instanceAt("172.18.0.9"), "a stopped container has no address");
        String second = real.launch(details()).instance().getId();
        assertEquals(Optional.of(second), real.instanceAt("172.18.0.9").map(StoredInstance::getId), "Docker gave the address to the next container");

        when(manager.resume(any())).thenReturn(Optional.of("172.18.0.9"));
        afterAction(first, "START");
        assertEquals(Optional.empty(), real.instanceAt("172.18.0.9"), "two claims to one address answer nothing");
    }

    @Test
    void aRefusedContainerRemovalKeepsTheInstanceTerminatingAndRetryable() {
        StoredInstance launched = real.launch(details()).instance();
        String id = launched.getId();
        doThrow(new IllegalStateException("removal of container is already in progress"))
                .doNothing().when(manager).remove(any());

        String failed = real.terminate(id, null, null);
        StoredInstance instance = real.get(id);
        assertEquals("TERMINATING", instance.getLifecycleState());
        assertTrue(instance.getLifecycleDetails().contains("already in progress"), instance.getLifecycleDetails());
        assertEquals("FAILED", workRequest(failed).getStatus());
        assertEquals("InternalServerError", workRequest(failed).getErrors().get(0).getCode());
        verify(network, never()).detachVnic(any());
        assertEquals("ATTACHED", real.getVnicAttachment(launched.getVnicAttachmentId()).lifecycleState());
        assertEquals("AVAILABLE", real.getBootVolume(launched.getBootVolumeId()).lifecycleState());

        String retried = real.terminate(id, null, null);
        assertNotEquals(failed, retried);
        assertEquals("TERMINATED", real.get(id).getLifecycleState());
        assertNull(real.get(id).getLifecycleDetails());
        assertEquals("SUCCEEDED", workRequest(retried).getStatus());
        verify(network).detachVnic(VNIC);
        verify(manager, times(2)).remove(any());
    }

    @Test
    void aResetDuringAStartRemovesTheContainerTheStartLeftBehind() {
        String id = real.launch(details()).instance().getId();
        afterAction(id, "STOP");
        when(manager.resume(any())).thenAnswer(call -> {
            real.clear();
            return Optional.of("172.18.0.10");
        });

        real.action(id, "START", null);
        assertEquals("NotAuthorizedOrNotFound", assertThrows(OciException.class, () -> real.get(id)).getCode());
        verify(manager, times(2)).remove(argThat(instance -> id.equals(instance.getId())));
    }

    @Test
    void aRestartReservesTheSshPortsOfEveryInstanceThatIsNotTerminatedFirst() {
        StoredInstance stopped = stored("ocid1.instance.oc1.iad.stopped", "STOPPED", 12205);
        StoredInstance running = stored("ocid1.instance.oc1.iad.running", "RUNNING", 12206);
        stored("ocid1.instance.oc1.iad.gone", "TERMINATED", 12207);
        when(manager.resume(any())).thenReturn(Optional.of("172.18.0.11"));

        real.restartPersisted();
        InOrder order = inOrder(manager);
        order.verify(manager).reservePort(12205, stopped.getId());
        order.verify(manager).reservePort(12206, running.getId());
        order.verify(manager).resume(any());
        verify(manager, never()).reservePort(eq(12207), anyString());
        assertEquals("STOPPED", real.get(stopped.getId()).getLifecycleState());
        assertEquals("RUNNING", real.get(running.getId()).getLifecycleState());
    }

    @Test
    void anUpdateRefusedByValidationChangesNothing() {
        StoredInstance launched = mock.launch(details()).instance();
        String etag = launched.getEtag();
        Map<String, Object> update = new HashMap<>();
        update.put("displayName", "renamed");
        update.put("freeformTags", Map.of("env", "dev"));
        update.put("launchOptions", "not-an-object");

        assertEquals(400, assertThrows(OciException.class,
                () -> mock.update(launched.getId(), update, null)).getHttpStatus());
        StoredInstance after = mock.get(launched.getId());
        assertEquals("web", after.getDisplayName());
        assertEquals(Map.of(), after.getFreeformTags());
        assertEquals(etag, after.getEtag());
    }

    @Test
    void listsFilterAndSort() {
        String first = mock.launch(details()).instance().getId();
        clock.advance(Duration.ofSeconds(1));
        Map<String, Object> other = details();
        other.put("displayName", "api");
        String second = mock.launch(other).instance().getId();

        assertEquals(List.of(second, first), ids(mock.list(COMPARTMENT, null, null, null, null, null)));
        assertEquals(List.of(second, first), ids(mock.list(COMPARTMENT, null, null, null, "DISPLAYNAME", null)));
        assertEquals(List.of(first), ids(mock.list(COMPARTMENT, null, "web", null, null, null)));
        assertEquals("InvalidParameter", assertThrows(OciException.class,
                () -> mock.list(COMPARTMENT, null, null, null, "name", null)).getCode());
        assertEquals("MissingParameter", assertThrows(OciException.class,
                () -> mock.listBootVolumeAttachments(null, COMPARTMENT, null, null)).getCode());
        assertEquals(2, mock.listVnicAttachments(COMPARTMENT, null, null, null).size());
        assertEquals(1, mock.listImages(COMPARTMENT, null, "Oracle Linux", "9", null, null, null, null).size());
        assertEquals(0, mock.listImages(COMPARTMENT, null, null, null, "VM.Nope", null, null, null).size());
        assertEquals(List.of("VM.Standard.A1.Flex"), mock.listShapes(COMPARTMENT, null, "VM.Standard.A1.Flex")
                .stream().map(ComputeCatalog.Shape::name).toList());
    }

    @Test
    void listsSortTimeCreatedByInstantNotByText() {
        String whole = "2026-01-01T00:00:01Z";
        String later = "2026-01-01T00:00:01.500Z";
        for (String time : List.of(whole, later)) {
            StoredInstance instance = new StoredInstance();
            instance.setId("ocid1.instance.oc1.iad." + time);
            instance.setCompartmentId(COMPARTMENT);
            instance.setDisplayName("web");
            instance.setLifecycleState("RUNNING");
            instance.setTimeCreated(time);
            instances.put(instance.getId(), instance);
            vnicAttachments.put("va-" + time, new StoredVnicAttachment("va-" + time, instance.getId(), COMPARTMENT,
                    AD, SUBNET, VNIC, null, 0, "ATTACHED", time));
            bootAttachments.put("ba-" + time, new StoredBootVolumeAttachment("ba-" + time, instance.getId(),
                    "bv-" + time, COMPARTMENT, AD, null, "ATTACHED", time, time));
        }

        assertEquals(List.of("ocid1.instance.oc1.iad." + later, "ocid1.instance.oc1.iad." + whole),
                ids(mock.list(COMPARTMENT, null, null, null, null, null)));
        assertEquals(List.of("ocid1.instance.oc1.iad." + whole, "ocid1.instance.oc1.iad." + later),
                ids(mock.list(COMPARTMENT, null, null, null, "TIMECREATED", "ASC")));
        assertEquals(List.of("va-" + whole, "va-" + later),
                mock.listVnicAttachments(COMPARTMENT, null, null, null).stream().map(StoredVnicAttachment::id).toList());
        assertEquals(List.of("ba-" + whole, "ba-" + later), mock.listBootVolumeAttachments(AD, COMPARTMENT, null, null)
                .stream().map(StoredBootVolumeAttachment::id).toList());
    }

    @Test
    void aLongUserDataScriptNeverHoldsBackStopOrTerminate() throws Exception {
        ExecutorService pool = Executors.newCachedThreadPool();
        try {
            ComputeService async = new ComputeService(instances, vnicAttachments, bootVolumes, bootAttachments, volumes,
                    volumeAttachments, images, config, null, workRequests, manager, OciContext.fromConfig(config), network, vnicId -> "10.0.1.2",
                    ad -> ad.equalsIgnoreCase(AD), new InMemoryStorage<>(), ad -> Optional.empty(), (tenancy, region, task) -> task.run(), clock, pool, events::add);
            CountDownLatch scriptStarted = new CountDownLatch(1);
            CountDownLatch scriptInterrupted = new CountDownLatch(1);
            when(manager.runUserData(any(), any(byte[].class))).thenAnswer(call -> {
                scriptStarted.countDown();
                try {
                    new CountDownLatch(1).await(30, TimeUnit.SECONDS);
                } catch (InterruptedException expected) {
                    // STOP cancels the run; the container stop ends the script itself.
                    scriptInterrupted.countDown();
                    Thread.currentThread().interrupt();
                }
                return -1;
            });
            Map<String, Object> details = details();
            details.put("metadata", Map.of("user_data",
                    Base64.getEncoder().encodeToString("#!/bin/sh\nsleep 900\n".getBytes(StandardCharsets.UTF_8))));
            String id = async.launch(details).instance().getId();
            assertTrue(scriptStarted.await(10, TimeUnit.SECONDS), "the user_data runs once the instance is RUNNING");
            assertEquals("RUNNING", async.get(id).getLifecycleState());

            async.action(id, "STOP", null);
            assertTrue(scriptInterrupted.await(10, TimeUnit.SECONDS), "STOP cancels the user_data run");
            awaitState(async, id, "STOPPED");
            verify(manager).stop(any());

            async.action(id, "START", null);
            awaitState(async, id, "RUNNING");
            String workRequestId = async.terminate(id, null, null);
            awaitState(async, id, "TERMINATED");
            assertEquals("SUCCEEDED", workRequest(workRequestId).getStatus());
            verify(manager, times(1)).runUserData(any(), any(byte[].class));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void userDataThatEndsAfterTerminateChangesNothing() throws Exception {
        ExecutorService pool = Executors.newCachedThreadPool();
        try {
            ComputeService async = new ComputeService(instances, vnicAttachments, bootVolumes, bootAttachments, volumes,
                    volumeAttachments, images, config, null, workRequests, manager, OciContext.fromConfig(config), network, vnicId -> "10.0.1.2",
                    ad -> ad.equalsIgnoreCase(AD), new InMemoryStorage<>(), ad -> Optional.empty(), (tenancy, region, task) -> task.run(), clock, pool, events::add);
            CountDownLatch scriptStarted = new CountDownLatch(1);
            CountDownLatch scriptEnded = new CountDownLatch(1);
            when(manager.runUserData(any(), any(byte[].class))).thenAnswer(call -> {
                scriptStarted.countDown();
                try {
                    new CountDownLatch(1).await(30, TimeUnit.SECONDS);
                } catch (InterruptedException expected) {
                    // TERMINATE cancels the run; the container removal ends the script itself.
                    Thread.currentThread().interrupt();
                } finally {
                    scriptEnded.countDown();
                }
                return 0;
            });
            Map<String, Object> details = details();
            details.put("metadata", Map.of("user_data",
                    Base64.getEncoder().encodeToString("#!/bin/sh\nsleep 900\n".getBytes(StandardCharsets.UTF_8))));
            String id = async.launch(details).instance().getId();
            assertTrue(scriptStarted.await(10, TimeUnit.SECONDS));

            async.terminate(id, null, null);
            awaitState(async, id, "TERMINATED");
            assertTrue(scriptEnded.await(10, TimeUnit.SECONDS));
            StoredInstance after = async.get(id);
            assertEquals("TERMINATED", after.getLifecycleState());
            assertNull(after.getWorkRequestId());
            verify(manager).remove(any());
            verify(manager, times(1)).start(any(), any(), anyMap(), anyList());
        } finally {
            pool.shutdownNow();
        }
    }

    private static void awaitState(ComputeService service, String id, String state) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!state.equals(service.get(id).getLifecycleState()) && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertEquals(state, service.get(id).getLifecycleState());
    }

    @Test
    void networkUsageCountsTheSubnetAndNsgsOfLiveInstances() {
        Map<String, Object> details = details();
        details.put("createVnicDetails", Map.of("subnetId", SUBNET, "nsgIds", List.of("ocid1.nsg.oc1.iad.x")));
        String id = mock.launch(details).instance().getId();
        assertEquals(List.of("instance " + id), mock.resourcesUsing(SUBNET));
        assertEquals(List.of("instance " + id), mock.resourcesUsing("ocid1.nsg.oc1.iad.x"));
        mock.terminate(id, null, null);
        assertEquals(List.of(), mock.resourcesUsing(SUBNET));
    }

    // ── Secondary VNICs and compartment moves ─────────────────────────────────

    private static final String SECOND_VNIC = "ocid1.vnic.oc1.iad.secondvnic";
    private static final String SECOND_SUBNET = "ocid1.subnet.oc1.iad.secondsubnet";

    private static Map<String, Object> attachVnicDetails(String instanceId) {
        Map<String, Object> details = new HashMap<>();
        details.put("instanceId", instanceId);
        details.put("displayName", "second");
        details.put("createVnicDetails", Map.of("subnetId", SECOND_SUBNET, "displayName", "eth1"));
        return details;
    }

    @Test
    void attachVnicAddsASecondaryVnicThatIsNotPrimary() {
        when(network.attachVnic(argThat(r -> r != null && !r.primary()))).thenReturn(SECOND_VNIC);
        StoredInstance instance = mock.launch(details()).instance();

        StoredVnicAttachment attachment = mock.attachVnic(attachVnicDetails(instance.getId()));

        assertEquals("ATTACHED", attachment.lifecycleState());
        assertEquals(SECOND_VNIC, attachment.vnicId());
        assertEquals(SECOND_SUBNET, attachment.subnetId());
        assertEquals(0, attachment.nicIndex());
        assertEquals("second", attachment.displayName());
        assertEquals(COMPARTMENT, attachment.compartmentId());
        verify(network).attachVnic(argThat(r -> r != null && !r.primary() && SECOND_SUBNET.equals(r.subnetId())
                && r.allocatePrivateIp() && instance.getId().equals(r.resourceId()) && "eth1".equals(r.displayName())));
        assertEquals(2, mock.listVnicAttachments(COMPARTMENT, null, instance.getId(), null).size());
        assertEquals(List.of(VNIC, SECOND_VNIC), mock.attachedVnicIds(instance));
    }

    @Test
    void attachVnicRefusesWhatItCannotAttach() {
        StoredInstance instance = mock.launch(details()).instance();

        Map<String, Object> badIndex = attachVnicDetails(instance.getId());
        badIndex.put("nicIndex", 1);
        assertEquals("InvalidParameter", assertThrows(OciException.class, () -> mock.attachVnic(badIndex)).getCode());

        Map<String, Object> noSubnet = attachVnicDetails(instance.getId());
        noSubnet.put("createVnicDetails", Map.of("displayName", "x"));
        assertEquals("MissingParameter", assertThrows(OciException.class, () -> mock.attachVnic(noSubnet)).getCode());

        assertEquals("RelatedResourceNotAuthorizedOrNotFound", assertThrows(OciException.class,
                () -> mock.attachVnic(attachVnicDetails("ocid1.instance.oc1.iad.nope"))).getCode());

        // Two OCPUs of VM.Standard.E4.Flex allow two VNICs: the primary one and one more.
        mock.attachVnic(attachVnicDetails(instance.getId()));
        OciException limit = assertThrows(OciException.class, () -> mock.attachVnic(attachVnicDetails(instance.getId())));
        assertEquals("LimitExceeded", limit.getCode());
        assertEquals(400, limit.getHttpStatus());

        mock.terminate(instance.getId(), null, false);
        assertEquals("IncorrectState", assertThrows(OciException.class,
                () -> mock.attachVnic(attachVnicDetails(instance.getId()))).getCode());
    }

    @Test
    void detachVnicDeletesTheSecondaryVnicButNeverThePrimaryOne() {
        when(network.attachVnic(argThat(r -> r != null && !r.primary()))).thenReturn(SECOND_VNIC);
        StoredInstance instance = mock.launch(details()).instance();
        StoredVnicAttachment attachment = mock.attachVnic(attachVnicDetails(instance.getId()));

        assertEquals("NoEtagMatch", assertThrows(OciException.class,
                () -> mock.detachVnic(attachment.id(), "stale")).getCode());
        mock.detachVnic(attachment.id(), ComputeService.etagOf(attachment));

        assertEquals("DETACHED", mock.getVnicAttachment(attachment.id()).lifecycleState());
        verify(network).detachVnic(SECOND_VNIC);
        assertEquals(List.of(VNIC), mock.attachedVnicIds(instance));
        mock.detachVnic(attachment.id(), null);

        OciException primary = assertThrows(OciException.class,
                () -> mock.detachVnic(instance.getVnicAttachmentId(), null));
        assertEquals("Conflict", primary.getCode());
        assertEquals(409, primary.getHttpStatus());
    }

    @Test
    void terminateDetachesTheSecondaryVnicsToo() {
        when(network.attachVnic(argThat(r -> r != null && !r.primary()))).thenReturn(SECOND_VNIC);
        StoredInstance instance = mock.launch(details()).instance();
        StoredVnicAttachment attachment = mock.attachVnic(attachVnicDetails(instance.getId()));

        mock.terminate(instance.getId(), null, false);

        assertEquals("DETACHED", mock.getVnicAttachment(attachment.id()).lifecycleState());
        verify(network).detachVnic(SECOND_VNIC);
        verify(network).detachVnic(VNIC);
    }

    @Test
    void changeCompartmentMovesTheInstanceAndItsAttachmentsButNotItsVolumes() {
        String target = "ocid1.compartment.oc1..unittesttarget";
        StoredInstance instance = mock.launch(details()).instance();
        String etag = instance.getEtag();
        StoredVnicAttachment secondary = mock.attachVnic(attachVnicDetails(instance.getId()));

        assertEquals("NoEtagMatch", assertThrows(OciException.class,
                () -> mock.changeCompartment(instance.getId(), target, "stale")).getCode());
        ComputeService.Changed moved = mock.changeCompartment(instance.getId(), target, etag);

        assertEquals(target, mock.get(instance.getId()).getCompartmentId());
        assertNotEquals(etag, moved.instance().getEtag());
        assertEquals(target, mock.getVnicAttachment(instance.getVnicAttachmentId()).compartmentId());
        assertEquals(target, mock.getVnicAttachment(secondary.id()).compartmentId());
        assertEquals(target, mock.getBootVolumeAttachment(instance.getBootVolumeAttachmentId()).compartmentId());
        assertEquals(COMPARTMENT, mock.getBootVolume(instance.getBootVolumeId()).compartmentId());
        assertEquals(List.of(instance.getId()), ids(mock.list(target, null, null, null, null, null)));
        assertEquals(List.of(), mock.list(COMPARTMENT, null, null, null, null, null));
        StoredWorkRequest wr = workRequest(moved.workRequestId());
        assertEquals("SUCCEEDED", wr.getStatus());
        assertEquals("ChangeInstanceCompartment", wr.getOperationType());
        assertEquals(target, wr.getCompartmentId());

        assertEquals("MissingParameter", assertThrows(OciException.class,
                () -> mock.changeCompartment(instance.getId(), null, null)).getCode());
        mock.terminate(instance.getId(), null, false);
        assertEquals("IncorrectState", assertThrows(OciException.class,
                () -> mock.changeCompartment(instance.getId(), COMPARTMENT, null)).getCode());
    }

    @Test
    void aShapeChangeResizesTheRunningContainerInPlace() {
        StoredInstance instance = real.launch(details()).instance();

        ComputeService.Changed resized = real.update(instance.getId(),
                Map.of("shapeConfig", Map.of("ocpus", 4, "memoryInGBs", 16)), null);

        assertEquals("SUCCEEDED", workRequest(resized.workRequestId()).getStatus());
        verify(manager).resize(argThat(i -> instance.getId().equals(i.getId())),
                argThat(config -> Double.valueOf(16).equals(config.get("memoryInGBs"))
                        && Integer.valueOf(8).equals(config.get("vcpus"))));
        verify(manager, never()).commitBootVolume(any());

        real.update(instance.getId(), Map.of("displayName", "renamed"), null);
        verify(manager, times(1)).resize(any(), anyMap());
    }

    @Test
    void theUpdatesWorkRequestStaysOpenUntilTheResizeAndARefusedResizeRestoresTheShape() {
        StoredInstance instance = real.launch(details()).instance();
        List<Runnable> queued = new ArrayList<>();
        ComputeService queuedService = new ComputeService(instances, vnicAttachments, bootVolumes, bootAttachments,
                volumes, volumeAttachments, images, config, null, workRequests, manager, OciContext.fromConfig(config),
                network, vnicId -> "10.0.1.2", ad -> ad.equalsIgnoreCase(AD), new InMemoryStorage<>(), ad -> Optional.empty(), (tenancy, region, task) -> task.run(),
                clock, queued::add, events::add);
        doThrow(new IllegalStateException("Minimum memory limit allowed is 6MB")).when(manager).resize(any(), anyMap());

        ComputeService.Changed updated = queuedService.update(instance.getId(),
                Map.of("shape", "VM.Standard.E5.Flex", "shapeConfig", Map.of("ocpus", 4, "memoryInGBs", 16)), null);

        assertEquals("IN_PROGRESS", workRequest(updated.workRequestId()).getStatus());
        assertEquals("VM.Standard.E5.Flex", queuedService.get(instance.getId()).getShape());
        queued.forEach(Runnable::run);

        StoredWorkRequest wr = workRequest(updated.workRequestId());
        assertEquals("FAILED", wr.getStatus());
        assertTrue(wr.getErrors().get(0).getMessage().contains("Minimum memory limit"));
        StoredInstance restored = queuedService.get(instance.getId());
        assertEquals("VM.Standard.E4.Flex", restored.getShape());
        assertEquals(2.0, asMap(restored.getAttributes().get("shapeConfig")).get("ocpus"));
        assertEquals(8.0, asMap(restored.getAttributes().get("shapeConfig")).get("memoryInGBs"));
    }

    private ComputeService queued(List<Runnable> queue) {
        return new ComputeService(instances, vnicAttachments, bootVolumes, bootAttachments, volumes, volumeAttachments,
                images, config, null, workRequests, manager, OciContext.fromConfig(config), network,
                vnicId -> "10.0.1.2", ad -> ad.equalsIgnoreCase(AD), new InMemoryStorage<>(), ad -> Optional.empty(), (tenancy, region, task) -> task.run(), clock,
                queue::add, events::add);
    }

    private static Map<String, Object> resizeTo(int ocpus, int memoryInGBs) {
        return Map.of("shape", "VM.Standard.E5.Flex", "shapeConfig", Map.of("ocpus", ocpus, "memoryInGBs", memoryInGBs));
    }

    @Test
    void anUpdateOfTheShapeEmitsItsEventOnceTheContainerHasIt() {
        StoredInstance instance = real.launch(details()).instance();
        List<Runnable> queue = new ArrayList<>();
        ComputeService service = queued(queue);
        doNothing().doThrow(new IllegalStateException("refused")).when(manager).resize(any(), anyMap());
        events.clear();

        service.update(instance.getId(), Map.of("shape", "VM.Standard.E5.Flex"), null);
        service.update(instance.getId(), Map.of("displayName", "renamed"), null);
        assertEquals(List.of("renamed VM.Standard.E4.Flex"), updates(), "the container still has its old shape");

        queue.forEach(Runnable::run);
        assertEquals(List.of("renamed VM.Standard.E4.Flex", "renamed VM.Standard.E5.Flex"), updates());
    }

    @Test
    void aRefusedShapeHasAnEventOnlyWhenTheUpdateChangedMore() {
        StoredInstance instance = real.launch(details()).instance();
        doThrow(new IllegalStateException("refused")).when(manager).resize(any(), anyMap());
        events.clear();

        real.update(instance.getId(), Map.of("shape", "VM.Standard.E5.Flex"), null);
        assertEquals(List.of(), updates());

        real.update(instance.getId(), Map.of("shape", "VM.Standard.E5.Flex", "displayName", "renamed"), null);
        assertEquals(List.of("renamed VM.Standard.E4.Flex"), updates());
    }

    private List<String> updates() {
        return events.stream().filter(event -> event.eventType().endsWith(".updateinstance"))
                .map(event -> event.resourceName() + " " + event.additionalDetails().get("shape")).toList();
    }

    @Test
    void anOvertakenResizeThatFailsLeavesTheLaterOnesShape() {
        StoredInstance instance = real.launch(details()).instance();
        List<Runnable> queue = new ArrayList<>();
        ComputeService service = queued(queue);
        doThrow(new IllegalStateException("refused")).doNothing().when(manager).resize(any(), anyMap());

        String first = service.update(instance.getId(), resizeTo(4, 16), null).workRequestId();
        String second = service.update(instance.getId(), resizeTo(4, 16), null).workRequestId();
        queue.forEach(Runnable::run);

        assertEquals("FAILED", workRequest(first).getStatus());
        assertEquals("SUCCEEDED", workRequest(second).getStatus());
        StoredInstance stored = service.get(instance.getId());
        assertEquals("VM.Standard.E5.Flex", stored.getShape());
        assertEquals(16.0, asMap(stored.getAttributes().get("shapeConfig")).get("memoryInGBs"));
        assertEquals(List.of(), stored.getAttributes().get(ComputeService.PENDING_RESIZES));
    }

    @Test
    void aRefusedLatestResizeFallsBackToTheShapeTheContainerLastTook() {
        StoredInstance instance = real.launch(details()).instance();
        List<Runnable> queue = new ArrayList<>();
        ComputeService service = queued(queue);
        doNothing().doThrow(new IllegalStateException("refused")).when(manager).resize(any(), anyMap());

        String first = service.update(instance.getId(), resizeTo(4, 16), null).workRequestId();
        String second = service.update(instance.getId(), resizeTo(8, 32), null).workRequestId();
        queue.forEach(Runnable::run);

        assertEquals("SUCCEEDED", workRequest(first).getStatus());
        assertEquals("FAILED", workRequest(second).getStatus());
        StoredInstance stored = service.get(instance.getId());
        assertEquals("VM.Standard.E5.Flex", stored.getShape());
        assertEquals(4.0, asMap(stored.getAttributes().get("shapeConfig")).get("ocpus"));
        assertEquals(16.0, asMap(stored.getAttributes().get("shapeConfig")).get("memoryInGBs"));
    }

    @Test
    void aResizeARestartInterruptedRunsAgainAndClosesItsWorkRequest() {
        StoredInstance instance = real.launch(details()).instance();
        ComputeService stalled = queued(new ArrayList<>());
        String workRequestId = stalled.update(instance.getId(), resizeTo(4, 16), null).workRequestId();
        assertEquals("IN_PROGRESS", workRequest(workRequestId).getStatus());
        assertEquals(1, ((List<?>) instances.get(instance.getId()).orElseThrow().getAttributes()
                .get(ComputeService.PENDING_RESIZES)).size());

        real.restartPersisted();

        assertEquals("SUCCEEDED", workRequest(workRequestId).getStatus());
        verify(manager).resize(argThat(i -> instance.getId().equals(i.getId())),
                argThat(config -> Double.valueOf(16).equals(config.get("memoryInGBs"))));
        StoredInstance stored = real.get(instance.getId());
        assertEquals("VM.Standard.E5.Flex", stored.getShape());
        assertEquals(List.of(), stored.getAttributes().get(ComputeService.PENDING_RESIZES));
    }

    @Test
    void theResizeWorkRequestIsFinishedWhileItsEntryIsStillStored() {
        StoredInstance instance = real.launch(details()).instance();
        WorkRequestService watched = spy(workRequests);
        List<Integer> entriesAtFinish = new ArrayList<>();
        doAnswer(invocation -> {
            entriesAtFinish.add(((List<?>) instances.get(instance.getId()).orElseThrow().getAttributes()
                    .get(ComputeService.PENDING_RESIZES)).size());
            return invocation.callRealMethod();
        }).when(watched).finish(anyString(), anyString(), anyString(), eq("SUCCEEDED"));
        ComputeService service = new ComputeService(instances, vnicAttachments, bootVolumes, bootAttachments, volumes,
                volumeAttachments, images, config, null, watched, manager, OciContext.fromConfig(config), network,
                vnicId -> "10.0.1.2", ad -> ad.equalsIgnoreCase(AD), new InMemoryStorage<>(), ad -> Optional.empty(), (tenancy, region, task) -> task.run(), clock,
                Runnable::run, events::add);

        String workRequestId = service.update(instance.getId(), resizeTo(4, 16), null).workRequestId();

        assertEquals(List.of(1), entriesAtFinish);
        assertEquals("SUCCEEDED", workRequest(workRequestId).getStatus());
        assertEquals(List.of(), instances.get(instance.getId()).orElseThrow().getAttributes()
                .get(ComputeService.PENDING_RESIZES));
    }

    @Test
    void aRestartBetweenFinishingAResizeAndDroppingItsEntrySettlesItWithoutDocker() {
        StoredInstance instance = real.launch(details()).instance();
        ComputeService stalled = queued(new ArrayList<>());
        String succeeded = stalled.update(instance.getId(), resizeTo(4, 16), null).workRequestId();
        workRequests.finish(TENANCY, "us-ashburn-1", succeeded, "SUCCEEDED");
        String failed = stalled.update(instance.getId(), resizeTo(8, 32), null).workRequestId();
        workRequests.finish(TENANCY, "us-ashburn-1", failed, "FAILED",
                List.of(new StoredWorkRequest.ErrorEntry("InternalServerError", "refused")));

        real.restartPersisted();
        real.restartPersisted();

        verify(manager, never()).resize(any(), anyMap());
        assertEquals("SUCCEEDED", workRequest(succeeded).getStatus());
        assertEquals("FAILED", workRequest(failed).getStatus());
        assertEquals("refused", workRequest(failed).getErrors().get(0).getMessage());
        StoredInstance stored = real.get(instance.getId());
        assertEquals(List.of(), stored.getAttributes().get(ComputeService.PENDING_RESIZES));
        // The latest change failed, so the record keeps the shape the earlier, successful one applied.
        assertEquals("VM.Standard.E5.Flex", stored.getShape());
        assertEquals(16.0, asMap(stored.getAttributes().get("shapeConfig")).get("memoryInGBs"));
    }

    @Test
    void aRestartSettlesARefusedResizeBeforeItRecoversTheContainer() {
        StoredInstance instance = real.launch(details()).instance();
        String refused = queued(new ArrayList<>()).update(instance.getId(), resizeTo(8, 32), null).workRequestId();
        workRequests.finish(TENANCY, "us-ashburn-1", refused, "FAILED",
                List.of(new StoredWorkRequest.ErrorEntry("InternalServerError", "refused")));
        List<String> shapesAtResume = new ArrayList<>();
        doAnswer(invocation -> {
            StoredInstance recovered = invocation.getArgument(0);
            shapesAtResume.add(recovered.getShape() + " "
                    + asMap(recovered.getAttributes().get("shapeConfig")).get("memoryInGBs"));
            return Optional.of("10.0.1.2");
        }).when(manager).resume(any());

        real.restartPersisted();

        verify(manager, never()).resize(any(), anyMap());
        assertEquals(List.of("VM.Standard.E4.Flex 8.0"), shapesAtResume);
        StoredInstance stored = real.get(instance.getId());
        assertEquals("VM.Standard.E4.Flex", stored.getShape());
        assertEquals(List.of(), stored.getAttributes().get(ComputeService.PENDING_RESIZES));
    }

    @Test
    void aResizeInterruptedOnAnInstanceThatDidNotSurviveTheRestartFails() {
        StoredInstance instance = real.launch(details()).instance();
        String workRequestId = queued(new ArrayList<>()).update(instance.getId(), resizeTo(4, 16), null)
                .workRequestId();
        StoredInstance stored = instances.get(instance.getId()).orElseThrow();
        stored.setLifecycleState("PROVISIONING");
        instances.put(stored.getId(), stored);

        real.restartPersisted();

        assertEquals("TERMINATED", real.get(instance.getId()).getLifecycleState());
        assertEquals("FAILED", workRequest(workRequestId).getStatus());
        verify(manager, never()).resize(any(), anyMap());
    }

    // ── Custom images ──────────────────────────────────────────────────────────

    private static Map<String, Object> imageDetails(String instanceId) {
        Map<String, Object> details = new HashMap<>();
        details.put("compartmentId", COMPARTMENT);
        details.put("instanceId", instanceId);
        details.put("displayName", "golden");
        details.put("freeformTags", Map.of("team", "web"));
        return details;
    }

    private Map<String, Object> launchFrom(String imageId) {
        Map<String, Object> details = details();
        details.put("sourceDetails", Map.of("sourceType", "image", "imageId", imageId));
        return details;
    }

    @Test
    void mockModeCreatesAnAvailableImageThatLaunches() {
        StoredInstance source = mock.launch(details()).instance();

        ComputeService.ImageChange created = mock.createImage(imageDetails(source.getId()));

        StoredImage image = created.image();
        assertTrue(image.getId().startsWith("ocid1.image.oc1.iad."));
        assertEquals("AVAILABLE", image.getLifecycleState());
        assertEquals(COMPARTMENT, image.getCompartmentId());
        assertEquals("golden", image.getDisplayName());
        assertEquals(IMAGE, image.getBaseImageId());
        assertEquals("Oracle Linux", image.getOperatingSystem());
        assertEquals("9", image.getOperatingSystemVersion());
        assertEquals("PARAVIRTUALIZED", image.getLaunchMode());
        assertEquals(Map.of("team", "web"), image.getFreeformTags());
        StoredWorkRequest wr = workRequest(created.workRequestId());
        assertEquals("SUCCEEDED", wr.getStatus());
        assertEquals("image", wr.getResources().get(0).getEntityType());
        assertEquals("CREATED", wr.getResources().get(0).getActionType());
        assertEquals(image, mock.getImage(image.getId()).custom());
        assertNull(mock.getImage(IMAGE).custom());
        // The newest image comes first, as ListImages sorts TIMECREATED descending by default.
        assertEquals(image.getId(), mock.listImages(COMPARTMENT, null, "Oracle Linux", "9", null, null, null, null)
                .get(0).custom().getId());
        assertEquals(List.of(), mock.listImages("ocid1.compartment.oc1..other", "golden", null, null, null, null, null,
                null));
        assertFalse(mock.listShapes(COMPARTMENT, image.getId(), null).isEmpty());

        StoredInstance launched = mock.launch(launchFrom(image.getId())).instance();
        assertEquals(image.getId(), launched.getImageId());
        assertEquals(image.getId(), mock.getBootVolume(launched.getBootVolumeId()).imageId());
        StoredImage again = mock.createImage(imageDetails(launched.getId())).image();
        assertEquals(image.getId(), again.getBaseImageId());
        assertEquals("Oracle Linux", again.getOperatingSystem());
    }

    @Test
    void realModeCommitsTheInstanceAndSeedsTheBootVolumeOfEachLaunch() {
        StoredInstance source = real.launch(details()).instance();

        StoredImage image = real.createImage(imageDetails(source.getId())).image();

        assertEquals("AVAILABLE", real.getImage(image.getId()).custom().getLifecycleState());
        verify(manager).commitImage(argThat(i -> source.getId().equals(i.getId())), eq(image.getId()));
        StoredInstance launched = real.launch(launchFrom(image.getId())).instance();
        InOrder order = inOrder(manager);
        order.verify(manager).seedBootVolume(launched.getBootVolumeId(), image.getId());
        order.verify(manager).start(argThat(i -> launched.getId().equals(i.getId())), any(), anyMap(), anyList());
        assertEquals("RUNNING", real.get(launched.getId()).getLifecycleState());

        real.deleteImage(image.getId(), null);
        verify(manager).removeCustomImage(image.getId());
    }

    @Test
    void anImageTheCommitFailsForIsDeletedWithAFailedWorkRequest() {
        StoredInstance source = real.launch(details()).instance();
        doThrow(new IllegalStateException("commit refused")).when(manager).commitImage(any(), anyString());

        ComputeService.ImageChange created = real.createImage(imageDetails(source.getId()));

        assertEquals("DELETED", real.getImage(created.image().getId()).custom().getLifecycleState());
        StoredWorkRequest wr = workRequest(created.workRequestId());
        assertEquals("FAILED", wr.getStatus());
        assertEquals("RelatedResourceNotAuthorizedOrNotFound", assertThrows(OciException.class,
                () -> real.launch(launchFrom(created.image().getId()))).getCode());
    }

    @Test
    void createImageRefusesWhatItCannotTake() {
        StoredInstance source = mock.launch(details()).instance();

        assertEquals("RelatedResourceNotAuthorizedOrNotFound", assertThrows(OciException.class,
                () -> mock.createImage(imageDetails("ocid1.instance.oc1.iad.nope"))).getCode());
        Map<String, Object> imported = imageDetails(source.getId());
        imported.put("imageSourceDetails", Map.of("sourceType", "objectStorageUri", "sourceUri", "https://x"));
        assertEquals("MethodNotImplemented", assertThrows(OciException.class, () -> mock.createImage(imported)).getCode());
        Map<String, Object> badMode = imageDetails(source.getId());
        badMode.put("launchMode", "WARP");
        assertEquals("InvalidParameter", assertThrows(OciException.class, () -> mock.createImage(badMode)).getCode());
        Map<String, Object> noCompartment = imageDetails(source.getId());
        noCompartment.remove("compartmentId");
        assertEquals("MissingParameter", assertThrows(OciException.class,
                () -> mock.createImage(noCompartment)).getCode());
        mock.terminate(source.getId(), null, false);
        assertEquals("IncorrectState", assertThrows(OciException.class,
                () -> mock.createImage(imageDetails(source.getId()))).getCode());
    }

    @Test
    void updateDeleteAndMoveACustomImageButNeverAPlatformOne() {
        StoredInstance source = mock.launch(details()).instance();
        StoredImage image = mock.createImage(imageDetails(source.getId())).image();
        String etag = image.getEtag();

        assertEquals("NoEtagMatch", assertThrows(OciException.class,
                () -> mock.updateImage(image.getId(), Map.of("displayName", "x"), "stale")).getCode());
        StoredImage updated = mock.updateImage(image.getId(), Map.of("displayName", "silver",
                "operatingSystem", "Custom Linux", "operatingSystemVersion", "1"), etag);
        assertEquals("silver", updated.getDisplayName());
        assertEquals("Custom Linux", updated.getOperatingSystem());
        assertEquals("1", updated.getOperatingSystemVersion());
        assertNotEquals(etag, updated.getEtag());

        String target = "ocid1.compartment.oc1..unittesttarget";
        mock.changeImageCompartment(image.getId(), target, null);
        assertEquals(target, mock.getImage(image.getId()).custom().getCompartmentId());
        assertEquals(1, mock.listImages(target, "silver", null, null, null, null, null, null).size());

        mock.deleteImage(image.getId(), null);
        assertEquals("DELETED", mock.getImage(image.getId()).custom().getLifecycleState());
        assertEquals(List.of(), mock.listImages(target, "silver", null, null, null, null, null, null));
        assertEquals(1, mock.listImages(target, "silver", null, null, null, "DELETED", null, null).size());
        mock.deleteImage(image.getId(), null);
        assertEquals("IncorrectState", assertThrows(OciException.class,
                () -> mock.updateImage(image.getId(), Map.of("displayName", "x"), null)).getCode());

        assertEquals("NotAuthorizedOrNotFound", assertThrows(OciException.class,
                () -> mock.deleteImage(IMAGE, null)).getCode());
        assertEquals("NotAuthorizedOrNotFound", assertThrows(OciException.class,
                () -> mock.updateImage(IMAGE, Map.of("displayName", "x"), null)).getCode());
    }

    @Test
    void anImageALaunchHasNotCopiedYetCannotBeDeleted() {
        StoredInstance source = real.launch(details()).instance();
        StoredImage image = real.createImage(imageDetails(source.getId())).image();
        ComputeService stalled = new ComputeService(instances, vnicAttachments, bootVolumes, bootAttachments, volumes,
                volumeAttachments, images, config, null, workRequests, manager, OciContext.fromConfig(config), network,
                vnicId -> "10.0.1.2", ad -> ad.equalsIgnoreCase(AD), new InMemoryStorage<>(), ad -> Optional.empty(), (tenancy, region, task) -> task.run(), clock,
                task -> { }, events::add);
        StoredInstance launching = stalled.launch(launchFrom(image.getId())).instance();
        assertEquals("PROVISIONING", launching.getLifecycleState());

        OciException refused = assertThrows(OciException.class, () -> stalled.deleteImage(image.getId(), null));
        assertEquals("IncorrectState", refused.getCode());
        assertEquals(409, refused.getHttpStatus());
        assertEquals("AVAILABLE", stalled.getImage(image.getId()).custom().getLifecycleState());
        verify(manager, never()).removeCustomImage(anyString());

        stalled.terminate(launching.getId(), null, false);
        real.deleteImage(image.getId(), null);
        assertEquals("DELETED", real.getImage(image.getId()).custom().getLifecycleState());
    }

    @Test
    void aRestartAbandonsAnImageStillBeingTaken() {
        StoredInstance source = real.launch(details()).instance();
        ComputeService stalled = new ComputeService(instances, vnicAttachments, bootVolumes, bootAttachments, volumes,
                volumeAttachments, images, config, null, workRequests, manager, OciContext.fromConfig(config), network,
                vnicId -> "10.0.1.2", ad -> ad.equalsIgnoreCase(AD), new InMemoryStorage<>(), ad -> Optional.empty(), (tenancy, region, task) -> task.run(), clock,
                task -> { }, events::add);
        ComputeService.ImageChange created = stalled.createImage(imageDetails(source.getId()));
        assertEquals("PROVISIONING", created.image().getLifecycleState());

        real.restartPersisted();

        assertEquals("DELETED", real.getImage(created.image().getId()).custom().getLifecycleState());
        assertEquals("FAILED", workRequest(created.workRequestId()).getStatus());
    }

    @Test
    void eachOperationEmitsItsEventsWithTheInstanceDetails() {
        Map<String, Object> details = details();
        details.put("freeformTags", Map.of("env", "dev"));
        String id = mock.launch(details).instance().getId();
        mock.action(id, "STOP", null);
        mock.action(id, "START", null);
        mock.action(id, "SOFTRESET", null);
        mock.update(id, Map.of("displayName", "api"), null);
        mock.changeCompartment(id, "ocid1.compartment.oc1..other", null);
        mock.terminate(id, null, null);

        assertEquals(List.of("launchinstance.begin", "launchinstance.end",
                "instanceaction.begin stop", "instanceaction.end stop",
                "instanceaction.begin start", "instanceaction.end start",
                "instanceaction.begin softreset", "instanceaction.end softreset",
                "updateinstance",
                "changeinstancecompartment.begin", "changeinstancecompartment.end",
                "terminateinstance.begin", "terminateinstance.end"), emitted());
        assertEquals(new OciEvents.Event("com.oraclecloud.computeapi.launchinstance.begin", "ComputeApi", COMPARTMENT,
                "web", id, AD, Map.of("env", "dev"), Map.of(),
                Map.of("imageId", IMAGE, "shape", "VM.Standard.E4.Flex", "type", "CustomerVmi")), events.getFirst());
        assertEquals("api", events.get(8).resourceName());
        assertEquals(COMPARTMENT, events.get(9).compartmentId());
        assertEquals("ocid1.compartment.oc1..other", events.get(10).compartmentId());
    }

    @Test
    void theEndEventWaitsForTheContainer() {
        List<Runnable> queue = new ArrayList<>();
        ComputeService queued = queued(queue);

        String id = queued.launch(details()).instance().getId();
        assertEquals(List.of("launchinstance.begin"), emitted());
        runAll(queue);
        assertEquals(List.of("launchinstance.begin", "launchinstance.end"), emitted());

        events.clear();
        queued.action(id, "STOP", null);
        assertEquals(List.of("instanceaction.begin stop"), emitted());
        runAll(queue);
        assertEquals(List.of("instanceaction.begin stop", "instanceaction.end stop"), emitted());

        events.clear();
        queued.terminate(id, null, null);
        assertEquals(List.of("terminateinstance.begin"), emitted());
        runAll(queue);
        assertEquals(List.of("terminateinstance.begin", "terminateinstance.end"), emitted());
    }

    @Test
    void whatDockerRefusesHasNoEndEvent() {
        when(manager.start(any(), any(), anyMap(), anyList())).thenThrow(new IllegalStateException("no image"))
                .thenReturn(new ComputeInstanceManager.Started("172.18.0.9", 12200));
        assertEquals("TERMINATED", real.launch(details()).instance().getLifecycleState());
        assertEquals(List.of("launchinstance.begin"), emitted());

        String id = real.launch(details()).instance().getId();
        doThrow(new IllegalStateException("refused")).doNothing().when(manager).stop(any());
        doThrow(new IllegalStateException("refused")).doNothing().when(manager).remove(any());
        events.clear();
        assertEquals("RUNNING", afterAction(id, "STOP"));
        assertEquals("STOPPED", afterAction(id, "SOFTSTOP"));
        real.terminate(id, null, null);
        assertEquals("TERMINATING", real.get(id).getLifecycleState());
        real.terminate(id, null, null);

        assertEquals(List.of("instanceaction.begin stop",
                "instanceaction.begin softstop", "instanceaction.end softstop",
                "terminateinstance.begin",
                "terminateinstance.begin", "terminateinstance.end"), emitted());
    }

    @Test
    void aRequestThatChangesNothingEmitsNoEvent() {
        String id = mock.launch(details()).instance().getId();
        events.clear();

        mock.action(id, "START", null);
        assertThrows(OciException.class, () -> mock.action(id, "NAP", null));
        assertThrows(OciException.class, () -> mock.update(id, Map.of("shape", "VM.Nope"), null));
        assertEquals(List.of(), emitted());

        mock.terminate(id, null, null);
        events.clear();
        mock.terminate(id, null, null);
        assertEquals(List.of(), emitted());
    }

    @Test
    void aRestartEndsOnlyTheActionItInterrupted() {
        when(manager.resume(any())).thenReturn(Optional.of("172.18.0.10"));
        String running = real.launch(details()).instance().getId();
        String stopping = real.launch(details()).instance().getId();
        queued(new ArrayList<>()).action(stopping, "SOFTSTOP", null);
        events.clear();

        real.restartPersisted();

        assertEquals("RUNNING", real.get(running).getLifecycleState());
        assertEquals("STOPPED", real.get(stopping).getLifecycleState());
        assertEquals(List.of("instanceaction.end softstop"), emitted());

        real.restartPersisted();
        assertEquals(List.of("instanceaction.end softstop"), emitted());
    }

    @Test
    void aSecondaryVnicEmitsItsEventsOnTheInstance() {
        String id = mock.launch(details()).instance().getId();
        events.clear();

        StoredVnicAttachment attachment = mock.attachVnic(Map.of("instanceId", id,
                "createVnicDetails", Map.of("subnetId", SUBNET)));
        mock.detachVnic(attachment.id(), null);
        mock.detachVnic(attachment.id(), null);

        assertEquals(List.of("attachvnic.begin", "attachvnic.end", "detachvnic.begin", "detachvnic.end"), emitted());
        assertEquals(new OciEvents.Event("com.oraclecloud.computeapi.attachvnic.end", "ComputeApi", COMPARTMENT,
                mock.get(id).getDisplayName(), id, AD, null, null, Map.of("subnetId", SUBNET)), events.get(1));
    }

    @Test
    void aCustomImageEmitsItsEvents() {
        String source = mock.launch(details()).instance().getId();
        events.clear();

        StoredImage image = mock.createImage(imageDetails(source)).image();
        mock.updateImage(image.getId(), Map.of("displayName", "golden"), null);
        mock.changeImageCompartment(image.getId(), "ocid1.compartment.oc1..other", null);
        mock.deleteImage(image.getId(), null);
        mock.deleteImage(image.getId(), null);

        assertEquals(List.of("createimage.begin", "createimage.end", "updateimage", "moveimage", "deleteimage"),
                emitted());
        assertEquals(new OciEvents.Event("com.oraclecloud.computeapi.updateimage", "ComputeApi", COMPARTMENT,
                "golden", image.getId(), null, null, null, null), events.get(2));
        assertNull(events.get(3).resourceName());
        assertEquals(OciEvents.NO_AVAILABILITY_DOMAIN, events.get(3).availabilityDomain());
    }

    @Test
    void anImageDockerRefusesHasNoEndEvent() {
        String source = real.launch(details()).instance().getId();
        doThrow(new IllegalStateException("no space")).when(manager).commitImage(any(), any());
        events.clear();

        assertEquals("DELETED", real.createImage(imageDetails(source)).image().getLifecycleState());
        assertEquals(List.of("createimage.begin"), emitted());
    }

    private List<String> emitted() {
        return events.stream().map(event -> {
            Map<String, Object> details = event.additionalDetails();
            Object action = details != null ? details.get("instanceActionType") : null;
            String type = event.eventType().replace("com.oraclecloud.computeapi.", "");
            return action != null ? type + " " + action : type;
        }).toList();
    }

    private static void runAll(List<Runnable> queue) {
        while (!queue.isEmpty()) {
            queue.removeFirst().run();
        }
    }

    private StoredInstance stored(String id, String state, int sshHostPort) {
        StoredInstance instance = new StoredInstance();
        instance.setId(id);
        instance.setTenancyId(TENANCY);
        instance.setRegion("us-ashburn-1");
        instance.setCompartmentId(COMPARTMENT);
        instance.setImageId(IMAGE);
        instance.setLifecycleState(state);
        instance.setTimeCreated("2026-11-29T10:00:00Z");
        instance.setTimeTerminated("TERMINATED".equals(state) ? clock.instant().toString() : null);
        instance.setSshHostPort(sshHostPort);
        instances.put(id, instance);
        return instance;
    }

    private String afterAction(String id, String action) {
        real.action(id, action, null);
        return real.get(id).getLifecycleState();
    }

    private static List<String> ids(List<StoredInstance> instances) {
        return instances.stream().map(StoredInstance::getId).toList();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return (Map<String, Object>) value;
    }
}
