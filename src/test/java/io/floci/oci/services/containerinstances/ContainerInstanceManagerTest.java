package io.floci.oci.services.containerinstances;

import com.github.dockerjava.api.exception.InternalServerErrorException;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.exception.NotModifiedException;
import com.github.dockerjava.api.model.Container;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.docker.ContainerBuilder;
import io.floci.oci.core.common.docker.ContainerLifecycleManager;
import io.floci.oci.core.common.docker.ContainerSpec;
import io.floci.oci.core.common.docker.ImageCacheService;
import io.floci.oci.services.containerinstances.model.StoredContainer;
import io.floci.oci.services.containerinstances.model.StoredContainerInstance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class ContainerInstanceManagerTest {

    private EmulatorConfig config;
    private ContainerBuilder builder;
    private ContainerBuilder.Builder spec;
    private ContainerLifecycleManager lifecycle;
    private ImageCacheService images;
    private ContainerInstanceManager manager;
    private final List<Map<String, byte[]>> copied = new ArrayList<>();

    @BeforeEach
    void setUp() {
        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        lenient().when(config.services().containerinstances().pauseImage()).thenReturn("registry.k8s.io/pause:3.10");
        builder = mock(ContainerBuilder.class);
        spec = mock(ContainerBuilder.Builder.class, invocation ->
                invocation.getMethod().getReturnType() == ContainerBuilder.Builder.class ? invocation.getMock() : null);
        lenient().when(builder.newContainer(anyString())).thenReturn(spec);
        lenient().when(builder.resolveImage(anyString())).thenAnswer(call -> call.getArgument(0));
        lenient().when(spec.build()).thenReturn(new ContainerSpec("busybox"));
        lifecycle = mock(ContainerLifecycleManager.class, RETURNS_DEEP_STUBS);
        lenient().when(lifecycle.create(any())).thenReturn("created-id");
        lenient().doAnswer(call -> {
            copied.add(untar(Files.readAllBytes(call.getArgument(1, Path.class))));
            return null;
        }).when(lifecycle).copyToContainer(anyString(), any(), anyString());
        images = mock(ImageCacheService.class);
        manager = new ContainerInstanceManager(config, builder, lifecycle, images);
    }

    private static StoredContainerInstance instance(List<Map<String, Object>> volumes) {
        StoredContainerInstance instance = new StoredContainerInstance();
        instance.setId("ocid1.computecontainerinstance.oc1.iad.unit");
        instance.setCompartmentId("ocid1.compartment.oc1..unit");
        instance.setRegion("us-ashburn-1");
        instance.getAttributes().put("volumes", volumes);
        return instance;
    }

    private static StoredContainer container(Map<String, Object> attributes) {
        StoredContainer container = new StoredContainer();
        container.setId("ocid1.computecontainer.oc1.iad.unit");
        container.setImageUrl("iad.ocir.localhost.floci.io/ns/app:1");
        container.setAttributes(new LinkedHashMap<>(attributes));
        return container;
    }

    @Test
    void containersJoinThePauseContainersNetworkAndGetTheirSettings() {
        StoredContainerInstance instance = instance(List.of(Map.of("name", "scratch", "volumeType", "EMPTYDIR",
                "backingStore", "EPHEMERAL_STORAGE")));
        StoredContainer container = container(Map.of(
                "command", List.of("httpd"), "arguments", List.of("-f", "-p", "8080"),
                "workingDirectory", "/srv", "environmentVariables", Map.of("MODE", "test"),
                "resourceConfig", Map.of("vcpusLimit", 0.5, "memoryLimitInGBs", 1.0),
                "volumeMounts", List.of(Map.of("volumeName", "scratch", "mountPath", "/data"))));

        manager.startPod(instance, List.of(container), image -> "localhost:5200/iad/ns/app:1");

        verify(builder).newContainer("registry.k8s.io/pause:3.10");
        verify(spec).withDockerNetwork(Optional.empty());
        verify(builder).newContainer("localhost:5200/iad/ns/app:1");
        verify(images).ensureImageExists("localhost:5200/iad/ns/app:1");
        verify(spec).withNetworkMode("container:" + manager.podName(instance));
        verify(spec).withEntrypoint(List.of("httpd"));
        verify(spec).withCmd(List.of("-f", "-p", "8080"));
        verify(spec).withWorkingDir("/srv");
        verify(spec).withEnv("MODE", "test");
        verify(spec).withNanoCpus(500_000_000L);
        verify(spec).withMemoryBytes(1024L * 1024L * 1024L);
        String volume = manager.volumeName(instance, "scratch");
        verify(lifecycle).ensureVolume(volume, Map.of());
        verify(spec).withNamedVolume(volume, "/data", false);
        verify(lifecycle).startCreated(eq("created-id"), any());
        assertEquals(manager.containerName(container), container.getDockerName());
    }

    @Test
    void theSecurityContextAndFsGroupReachTheContainer() {
        StoredContainerInstance instance = instance(List.of());
        instance.getAttributes().put("securityContext", Map.of("securityContextType", "LINUX", "fsGroup", 3000L));
        StoredContainer container = container(Map.of("securityContext", Map.of("securityContextType", "LINUX",
                "runAsUser", 1000L, "runAsGroup", 2000L, "isRootFileSystemReadonly", true,
                "capabilities", Map.of("dropCapabilities", List.of("ALL"),
                        "addCapabilities", List.of("CAP_NET_BIND_SERVICE", "CAP_CHOWN")))));

        manager.startPod(instance, List.of(container), image -> image);

        verify(spec).withUser("1000:2000");
        verify(spec).withReadonlyRootfs(true);
        verify(spec).withCapDrop("ALL");
        verify(spec).withCapAdd("NET_BIND_SERVICE", "CHOWN");
        verify(spec).withGroupAdd("3000");
    }

    @Test
    void runAsUserAloneIsTheDockerUserAndNothingElseIsSet() {
        StoredContainer container = container(Map.of("securityContext", Map.of("securityContextType", "LINUX",
                "runAsUser", 1000L)));

        manager.startPod(instance(List.of()), List.of(container), image -> image);

        verify(spec).withUser("1000");
        verify(spec, never()).withReadonlyRootfs(anyBoolean());
        verify(spec, never()).withCapDrop(any(String[].class));
        verify(spec, never()).withGroupAdd(anyString());
    }

    @Test
    void theDnsConfigGoesOnThePauseContainer() {
        StoredContainerInstance instance = instance(List.of());
        instance.getAttributes().put("dnsConfig", Map.of("nameservers", List.of("10.0.0.2"),
                "searches", List.of("corp.example"), "options", List.of("ndots:2", "edns0")));

        manager.startPod(instance, List.of(container(Map.of())), image -> image);

        InOrder order = inOrder(spec);
        order.verify(spec).withEmbeddedDns();
        order.verify(spec).withDnsServers(List.of("10.0.0.2"));
        order.verify(spec).withDnsSearch(List.of("corp.example"));
        order.verify(spec).withDnsOptions(List.of("ndots:2", "edns0"));
        order.verify(spec).build();
    }

    @Test
    void withoutNameserversThePodKeepsTheEmbeddedDns() {
        manager.startPod(instance(List.of()), List.of(container(Map.of())), image -> image);

        verify(spec).withEmbeddedDns();
        verify(spec, never()).withDnsServers(anyList());
    }

    @Test
    void theNonRootCheckFailsTheStartOfAnImageThatRunsAsRoot() {
        StoredContainer checked = container(Map.of("securityContext", Map.of("securityContextType", "LINUX",
                "isNonRootUserCheckEnabled", true)));
        for (String user : List.of("", "root", "0", "0:0", "root:staff")) {
            when(lifecycle.imageUser(anyString())).thenReturn(user);
            IllegalStateException e = assertThrows(IllegalStateException.class,
                    () -> manager.startPod(instance(List.of()), List.of(checked), image -> image), user);
            assertTrue(e.getMessage().contains("isNonRootUserCheckEnabled"), e.getMessage());
        }
        verify(lifecycle, never()).createAndStart(any());

        when(lifecycle.imageUser(anyString())).thenReturn("nginx");
        manager.startPod(instance(List.of()), List.of(checked), image -> image);
        when(lifecycle.imageUser(anyString())).thenReturn("101:101");
        manager.startPod(instance(List.of()), List.of(checked), image -> image);
    }

    @Test
    void theNonRootCheckUsesRunAsUserOverTheImage() {
        when(lifecycle.imageUser(anyString())).thenReturn("");
        StoredContainer nonRoot = container(Map.of("securityContext", Map.of("securityContextType", "LINUX",
                "isNonRootUserCheckEnabled", true, "runAsUser", 1000L)));
        manager.startPod(instance(List.of()), List.of(nonRoot), image -> image);

        StoredContainer root = container(Map.of("securityContext", Map.of("securityContextType", "LINUX",
                "isNonRootUserCheckEnabled", true, "runAsUser", 0L)));
        assertThrows(IllegalStateException.class,
                () -> manager.startPod(instance(List.of()), List.of(root), image -> image));
    }

    @Test
    void aPodWithHealthChecksGetsTheProbeHelperOnItsNetwork() {
        lenient().when(config.services().containerinstances().helperImage()).thenReturn("busybox:1.36");
        StoredContainerInstance instance = instance(List.of());
        StoredContainer container = container(Map.of("healthChecks", List.of(Map.of("healthCheckType", "TCP",
                "port", 8080))));

        manager.startPod(instance, List.of(container), image -> image);

        verify(builder).newContainer("busybox:1.36");
        verify(spec).withName(manager.probeName(instance));
        verify(spec).withEntrypoint(List.of("sleep"));
        verify(spec, times(2)).withNetworkMode("container:" + manager.podName(instance));
        verify(lifecycle, times(2)).createAndStart(any());
    }

    @Test
    void aPodWithoutHealthChecksHasNoProbeHelper() {
        manager.startPod(instance(List.of()), List.of(container(Map.of())), image -> image);

        verify(builder, never()).newContainer("busybox:1.36");
        verify(lifecycle, times(1)).createAndStart(any());
    }

    @Test
    void anHttpCheckIsAWgetOfLocalhostWithItsHeaders() {
        StoredContainerInstance instance = instance(List.of());
        Map<String, Object> check = Map.of("healthCheckType", "HTTP", "path", "healthz", "port", 8080,
                "headers", List.of(Map.of("name", "X-Probe", "value", "a b")));
        ContainerHealthChecks.Settings settings = ContainerHealthChecks.Settings.of(Map.of("timeoutInSeconds", 2,
                "healthCheckType", "HTTP"), 0);
        when(lifecycle.exec(anyString(), anyList(), anyList(), any()))
                .thenReturn(new ContainerLifecycleManager.ExecResult(0, "", ""));

        assertTrue(manager.probe(instance, check, settings).healthy());

        verify(lifecycle).exec(manager.probeName(instance), List.of(), List.of("wget", "-q", "-O", "/dev/null",
                "-T", "2", "--header", "X-Probe: a b", "http://127.0.0.1:8080/healthz"), Duration.ofSeconds(7));
    }

    @Test
    void aTcpCheckIsAConnectAndAFailureCarriesItsOutput() {
        StoredContainerInstance instance = instance(List.of());
        Map<String, Object> check = Map.of("healthCheckType", "TCP", "port", 5432);
        ContainerHealthChecks.Settings settings = ContainerHealthChecks.Settings.of(check, 0);
        when(lifecycle.exec(anyString(), anyList(), anyList(), any()))
                .thenReturn(new ContainerLifecycleManager.ExecResult(1, "", ""),
                        new ContainerLifecycleManager.ExecResult(-1, "", "timed out"));

        ContainerHealthChecks.Result refused = manager.probe(instance, check, settings);
        ContainerHealthChecks.Result timedOut = manager.probe(instance, check, settings);

        verify(lifecycle, times(2)).exec(manager.probeName(instance), List.of(),
                List.of("nc", "-z", "-w", "1", "127.0.0.1", "5432"), Duration.ofSeconds(6));
        assertFalse(refused.healthy());
        assertEquals("TCP health check 1 of port 5432: failed with exit code 1", refused.details());
        assertEquals("TCP health check 1 of port 5432: timed out after 1s", timedOut.details());
    }

    private static Map<String, Object> fssVolume(String export) {
        return Map.of("name", "shared", "volumeType", "OCI_FSS_FILE_SYSTEM",
                "mountTarget", Map.of("ociFssMountTargetType", "OCID", "id", "ocid1.mounttarget.oc1.iad.mt"),
                "export", Map.of("ociFssExportType", "OCID", "id", export));
    }

    @Test
    void aFileStorageVolumeIsTheExportsVolumeSharedAcrossInstancesAndKeptOnDelete() {
        StoredContainerInstance first = instance(List.of(fssVolume("ocid1.export.oc1.iad.a")));
        first.setTenancyId("ocid1.tenancy.oc1..unit");
        StoredContainerInstance second = instance(List.of(fssVolume("ocid1.export.oc1.iad.a")));
        second.setId("ocid1.computecontainerinstance.oc1.iad.other");
        second.setTenancyId("ocid1.tenancy.oc1..unit");
        StoredContainerInstance otherExport = instance(List.of(fssVolume("ocid1.export.oc1.iad.b")));
        otherExport.setTenancyId("ocid1.tenancy.oc1..unit");
        StoredContainerInstance otherTenancy = instance(List.of(fssVolume("ocid1.export.oc1.iad.a")));
        otherTenancy.setTenancyId("ocid1.tenancy.oc1..other");
        String volume = manager.fssVolumeNames(first).get(0);
        assertEquals(volume, manager.fssVolumeNames(second).get(0));
        assertNotEquals(volume, manager.fssVolumeNames(otherExport).get(0));
        assertNotEquals(volume, manager.fssVolumeNames(otherTenancy).get(0));

        StoredContainer container = container(Map.of(
                "volumeMounts", List.of(Map.of("volumeName", "shared", "mountPath", "/mnt/fss", "isReadOnly", true))));
        manager.startPod(first, List.of(container), image -> image);
        manager.removePod(first, List.of(container));

        verify(lifecycle).ensureVolume(volume);
        verify(spec).withNamedVolume(volume, "/mnt/fss", true);
        verify(lifecycle, never()).deleteVolume(volume);
    }

    @Test
    void fsGroupOwnsAFileStorageVolumeRootWithSetgid() {
        lenient().when(config.services().containerinstances().helperImage()).thenReturn("busybox:1.36");
        StoredContainerInstance instance = instance(List.of(fssVolume("ocid1.export.oc1.iad.a")));
        instance.getAttributes().put("securityContext", Map.of("securityContextType", "LINUX", "fsGroup", 3000L));
        StoredContainer container = container(Map.of(
                "volumeMounts", List.of(Map.of("volumeName", "shared", "mountPath", "/mnt/fss"))));

        manager.startPod(instance, List.of(container), image -> image);

        verify(lifecycle).ensureSharedVolume(manager.fssVolumeNames(instance).get(0), OptionalLong.of(0),
                OptionalLong.of(3000), Optional.of("2775"), "busybox:1.36");
    }

    @Test
    void aGroupIdAboveTheIntRangeStaysPositive() {
        lenient().when(config.services().containerinstances().helperImage()).thenReturn("busybox:1.36");
        StoredContainerInstance instance = instance(List.of(fssVolume("ocid1.export.oc1.iad.a")));
        instance.getAttributes().put("securityContext", Map.of("securityContextType", "LINUX",
                "fsGroup", 4_294_967_294L));
        StoredContainer container = container(Map.of("securityContext", Map.of("securityContextType", "LINUX",
                        "runAsUser", 4_000_000_000L, "runAsGroup", 4_294_967_294L),
                "volumeMounts", List.of(Map.of("volumeName", "shared", "mountPath", "/mnt/fss"))));

        manager.startPod(instance, List.of(container), image -> image);

        verify(lifecycle).ensureSharedVolume(manager.fssVolumeNames(instance).get(0), OptionalLong.of(0),
                OptionalLong.of(4_294_967_294L), Optional.of("2775"), "busybox:1.36");
        verify(spec).withUser("4000000000:4294967294");
        verify(spec).withGroupAdd("4294967294");
    }

    @Test
    void configFilesAreSeededIntoTheVolumeBeforeAnyContainerStarts() {
        String data = Base64.getEncoder().encodeToString("port=8080\n".getBytes(StandardCharsets.UTF_8));
        StoredContainerInstance instance = instance(List.of(Map.of("name", "conf", "volumeType", "CONFIGFILE",
                "configs", List.of(Map.of("fileName", "app.conf", "data", data, "path", "nested")))));
        StoredContainer container = container(Map.of(
                "volumeMounts", List.of(Map.of("volumeName", "conf", "mountPath", "/etc/app"))));

        manager.startPod(instance, List.of(container), image -> image);

        String volume = manager.volumeName(instance, "conf");
        assertEquals(1, copied.size());
        assertArrayEquals("port=8080\n".getBytes(StandardCharsets.UTF_8),
                copied.get(0).get("floci-config/nested/app.conf"));
        InOrder order = inOrder(lifecycle, spec);
        order.verify(spec).withNamedVolume(volume, "/floci-config", false);
        order.verify(lifecycle).copyToContainer(eq("created-id"), any(), eq("/"));
        order.verify(lifecycle).forceRemove(manager.seedName(instance, "conf"));
        order.verify(spec).withNamedVolume(volume, "/etc/app", false);
        order.verify(lifecycle).startCreated(eq("created-id"), any());
    }

    @Test
    void aSeedHelperDockerCannotRemoveFailsTheStartAndIsRemovedBeforeItsVolume() {
        String data = Base64.getEncoder().encodeToString("x".getBytes(StandardCharsets.UTF_8));
        StoredContainerInstance instance = instance(List.of(Map.of("name", "conf", "volumeType", "CONFIGFILE",
                "configs", List.of(Map.of("fileName", "a", "data", data)))));
        StoredContainer container = container(Map.of());
        String seed = manager.seedName(instance, "conf");
        String volume = manager.volumeName(instance, "conf");
        assertEquals(seed, manager.seedName(instance, "conf"));
        doNothing().doThrow(new InternalServerErrorException("removal failed")).doNothing()
                .when(lifecycle).forceRemove(seed);

        InternalServerErrorException e = assertThrows(InternalServerErrorException.class,
                () -> manager.startPod(instance, List.of(container), i -> i));

        assertTrue(e.getMessage().contains("removal failed"), e.getMessage());
        verify(lifecycle, never()).startCreated(any(), any());
        verify(lifecycle, never()).deleteVolume(anyString());

        manager.removePod(instance, List.of(container));
        InOrder order = inOrder(lifecycle);
        order.verify(lifecycle).forceRemove(seed);
        order.verify(lifecycle).deleteVolume(volume);
    }

    @Test
    void aMemoryVolumeIsOneTmpfsVolumeSharedByEveryContainerThatMountsIt() {
        StoredContainerInstance instance = instance(List.of(Map.of("name", "shm", "volumeType", "EMPTYDIR",
                "backingStore", "MEMORY")));
        StoredContainer writer = container(Map.of(
                "volumeMounts", List.of(Map.of("volumeName", "shm", "mountPath", "/out"))));
        StoredContainer reader = container(Map.of(
                "volumeMounts", List.of(Map.of("volumeName", "shm", "mountPath", "/in"))));
        reader.setId("ocid1.computecontainer.oc1.iad.reader");

        manager.startPod(instance, List.of(writer, reader), image -> image);

        String volume = manager.volumeName(instance, "shm");
        verify(lifecycle, times(2)).ensureVolume(volume, Map.of("type", "tmpfs", "device", "tmpfs"));
        verify(spec).withNamedVolume(volume, "/out", false);
        verify(spec).withNamedVolume(volume, "/in", false);
        verify(spec, never()).withMount(any());
    }

    @Test
    void isReadOnlyMountsEveryVolumeTypeReadOnly() {
        String data = Base64.getEncoder().encodeToString("x".getBytes(StandardCharsets.UTF_8));
        StoredContainerInstance instance = instance(List.of(
                Map.of("name", "shm", "volumeType", "EMPTYDIR", "backingStore", "MEMORY"),
                Map.of("name", "disk", "volumeType", "EMPTYDIR", "backingStore", "EPHEMERAL_STORAGE"),
                Map.of("name", "conf", "volumeType", "CONFIGFILE",
                        "configs", List.of(Map.of("fileName", "a", "data", data)))));
        StoredContainer container = container(Map.of("volumeMounts", List.of(
                Map.of("volumeName", "shm", "mountPath", "/shm", "isReadOnly", true),
                Map.of("volumeName", "disk", "mountPath", "/disk", "isReadOnly", true),
                Map.of("volumeName", "conf", "mountPath", "/conf", "isReadOnly", true))));

        manager.startPod(instance, List.of(container), image -> image);

        verify(spec).withNamedVolume(manager.volumeName(instance, "shm"), "/shm", true);
        verify(spec).withNamedVolume(manager.volumeName(instance, "disk"), "/disk", true);
        verify(spec).withNamedVolume(manager.volumeName(instance, "conf"), "/conf", true);
    }

    @Test
    void volumesWhoseNamesDifferOnlyInCaseOrPunctuationGetTheirOwnDockerVolume() {
        StoredContainerInstance instance = instance(List.of());
        String upper = manager.volumeName(instance, "Cache");
        String lower = manager.volumeName(instance, "cache");
        String punctuated = manager.volumeName(instance, "cache!");
        assertNotEquals(upper, lower);
        assertNotEquals(lower, punctuated);
        assertEquals(upper, manager.volumeName(instance, "Cache"));
    }

    @Test
    void basicCredentialsAreUsedForTheirRegistry() {
        StoredContainerInstance instance = instance(List.of());
        instance.getPullCredentials().add(new StoredContainerInstance.PullCredential("iad.ocir.io", "u", "p"));
        StoredContainer container = container(Map.of());
        container.setImageUrl("iad.ocir.io/ns/app:1");

        manager.startPod(instance, List.of(container), image -> image);

        verify(images).ensureImageExists("iad.ocir.io/ns/app:1", "u", "p");
    }

    @Test
    void onlyThePauseContainerSetsTheEmbeddedDnsTheOthersJoin() {
        ContainerBuilder.Builder pauseSpec = mock(ContainerBuilder.Builder.class, invocation ->
                invocation.getMethod().getReturnType() == ContainerBuilder.Builder.class ? invocation.getMock() : null);
        when(pauseSpec.build()).thenReturn(new ContainerSpec("registry.k8s.io/pause:3.10"));
        when(builder.newContainer("registry.k8s.io/pause:3.10")).thenReturn(pauseSpec);

        manager.startPod(instance(List.of()), List.of(container(Map.of())), image -> image);

        verify(pauseSpec).withEmbeddedDns();
        verify(spec, never()).withEmbeddedDns();
        verify(spec).withNetworkMode("container:" + manager.podName(instance(List.of())));
    }

    @Test
    void aFailedStartRemovesWhatWasStarted() {
        StoredContainerInstance instance = instance(List.of());
        StoredContainer container = container(Map.of());
        when(lifecycle.create(any())).thenThrow(new IllegalStateException("no such image"));

        assertThrows(IllegalStateException.class, () -> manager.startPod(instance, List.of(container), i -> i));

        verify(lifecycle).forceRemove(manager.podName(instance));
        verify(lifecycle).forceRemove(manager.containerName(container));
    }

    @Test
    void aFailedRebuildOfAStoppedPodKeepsItsVolumes() {
        StoredContainerInstance instance = instance(List.of(Map.of("name", "data", "volumeType", "EMPTYDIR")));
        StoredContainer container = container(Map.of());
        when(lifecycle.findByName(anyString())).thenReturn(Optional.empty());
        doThrow(new IllegalStateException("pull failed")).when(images).ensureImageExists(anyString());

        assertThrows(IllegalStateException.class, () -> manager.restartPod(instance, List.of(container), i -> i));

        verify(lifecycle).forceRemove(manager.podName(instance));
        verify(lifecycle, never()).deleteVolume(anyString());
    }

    @Test
    void imagesArePulledThroughTheConfiguredMirror() {
        when(builder.resolveImage("busybox:1.36")).thenReturn("mirror.example/busybox:1.36");
        StoredContainer container = container(Map.of());
        container.setImageUrl("busybox:1.36");

        manager.startPod(instance(List.of()), List.of(container), image -> image);

        verify(images).ensureImageExists("mirror.example/busybox:1.36");
        verify(images, never()).ensureImageExists("busybox:1.36");
    }

    @Test
    void removeTriesEverythingAndThrowsWhatDockerCouldNotRemove() {
        StoredContainerInstance instance = instance(List.of(Map.of("name", "shm", "volumeType", "EMPTYDIR",
                "backingStore", "MEMORY")));
        StoredContainer container = container(Map.of());
        String name = manager.containerName(container);
        doThrow(new InternalServerErrorException("device busy")).when(lifecycle).forceRemove(name);

        InternalServerErrorException e = assertThrows(InternalServerErrorException.class,
                () -> manager.removePod(instance, List.of(container)));

        assertTrue(e.getMessage().contains("device busy"), e.getMessage());
        verify(lifecycle).forceRemove(manager.podName(instance));
        verify(lifecycle).deleteVolume(manager.volumeName(instance, "shm"));
    }

    @Test
    void stopToleratesGoneAndStoppedContainersButNotOtherFailures() {
        StoredContainerInstance instance = instance(List.of());
        StoredContainer container = container(Map.of());
        String name = manager.containerName(container);
        String pause = manager.podName(instance);
        doThrow(new NotModifiedException("already stopped")).when(lifecycle).stop(eq(name), anyInt());
        doThrow(new NotFoundException("gone")).when(lifecycle).stop(eq(pause), anyInt());
        manager.stopPod(instance, List.of(container));

        doThrow(new InternalServerErrorException("daemon error")).when(lifecycle).stop(eq(pause), anyInt());
        assertThrows(InternalServerErrorException.class, () -> manager.stopPod(instance, List.of(container)));
    }

    @Test
    void aStartOfAStoppedPodThatDockerRejectsFails() {
        StoredContainerInstance instance = instance(List.of());
        StoredContainer container = container(Map.of());
        String name = manager.containerName(container);
        when(lifecycle.findByName(anyString())).thenReturn(Optional.of(new Container()));
        doThrow(new InternalServerErrorException("cannot start")).when(lifecycle).start(name);

        assertThrows(InternalServerErrorException.class, () -> manager.restartPod(instance, List.of(container), i -> i));
    }

    @Test
    void registryHostIsTheFirstPathSegmentWhenItLooksLikeAHost() {
        assertEquals("iad.ocir.io", ContainerInstanceManager.registryHost("iad.ocir.io/ns/app:1"));
        assertEquals("localhost:5200", ContainerInstanceManager.registryHost("localhost:5200/iad/ns/app"));
        assertEquals("docker.io", ContainerInstanceManager.registryHost("busybox:1.36"));
        assertEquals("docker.io", ContainerInstanceManager.registryHost("library/busybox"));
    }

    @Test
    void longPathsUseTheUstarPrefix() {
        String path = "/" + "d".repeat(120) + "/file.txt";
        Map<String, byte[]> files = untar(ContainerInstanceManager.tar(Map.of(path, new byte[]{1, 2, 3})));
        assertArrayEquals(new byte[]{1, 2, 3}, files.get(path.substring(1)));
    }

    @Test
    void namesAreMeasuredInUtf8Bytes() {
        String fits = "/etc/" + "é".repeat(45) + ".conf";
        Map<String, byte[]> files = untar(ContainerInstanceManager.tar(Map.of(fits, new byte[]{7})));
        assertArrayEquals(new byte[]{7}, files.get(fits.substring(1)));

        String tooLong = "/etc/" + "é".repeat(60);
        assertThrows(IllegalArgumentException.class,
                () -> ContainerInstanceManager.tar(Map.of(tooLong, new byte[]{7})));
    }

    /** Reads back what {@link ContainerInstanceManager#tar} writes: name (with prefix) to content. */
    private static Map<String, byte[]> untar(byte[] tar) {
        Map<String, byte[]> files = new LinkedHashMap<>();
        int offset = 0;
        while (offset + 512 <= tar.length && tar[offset] != 0) {
            String name = field(tar, offset, 100);
            String prefix = field(tar, offset + 345, 155);
            int size = Integer.parseInt(field(tar, offset + 124, 12).trim(), 8);
            long checksum = 0;
            for (int i = 0; i < 512; i++) {
                checksum += (i >= 148 && i < 156) ? ' ' : tar[offset + i] & 0xFF;
            }
            assertEquals(checksum, Long.parseLong(field(tar, offset + 148, 6), 8), "header checksum");
            byte[] data = new byte[size];
            System.arraycopy(tar, offset + 512, data, 0, size);
            files.put(prefix.isEmpty() ? name : prefix + "/" + name, data);
            offset += 512 + ((size + 511) / 512) * 512;
        }
        return files;
    }

    private static String field(byte[] tar, int offset, int length) {
        int end = offset;
        while (end < offset + length && tar[end] != 0) {
            end++;
        }
        return new String(tar, offset, end - offset, StandardCharsets.UTF_8);
    }

    @Test
    void stopStopsTheContainersBeforeThePauseContainerWithTheGracefulShutdownTimeout() {
        StoredContainerInstance instance = instance(List.of());
        instance.getAttributes().put("gracefulShutdownTimeoutInSeconds", 30L);
        StoredContainer container = container(Map.of());
        manager.stopPod(instance, List.of(container));
        ArgumentCaptor<String> stopped = ArgumentCaptor.forClass(String.class);
        verify(lifecycle, times(2)).stop(stopped.capture(), eq(30));
        assertEquals(List.of(manager.containerName(container), manager.podName(instance)), stopped.getAllValues());

        manager.restartContainer(instance, container);
        verify(lifecycle).restart(manager.containerName(container), 30);
    }
}
