package io.floci.oci.services.compute;

import com.github.dockerjava.api.command.CopyArchiveToContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Container;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.docker.ContainerBuilder;
import io.floci.oci.core.common.docker.ContainerLifecycleManager;
import io.floci.oci.core.common.docker.ContainerLifecycleManager.ExecResult;
import io.floci.oci.core.common.docker.ContainerReachableEndpoint;
import io.floci.oci.core.common.docker.ContainerSpec;
import io.floci.oci.core.common.docker.ImageCacheService;
import io.floci.oci.core.common.docker.PortAllocator;
import io.floci.oci.services.compute.model.StoredInstance;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class ComputeInstanceManagerTest {

    private EmulatorConfig config;
    private ContainerBuilder builder;
    private ContainerBuilder.Builder spec;
    private ContainerLifecycleManager lifecycle;
    private CopyArchiveToContainerCmd copyCmd;
    private ImageCacheService images;
    private PortAllocator ports;
    private ComputeInstanceManager manager;

    @BeforeEach
    void setUp() {
        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        lenient().when(config.services().compute().oracleLinuxImage()).thenReturn("oraclelinux:{version}");
        lenient().when(config.services().compute().ubuntuImage()).thenReturn("ubuntu:{version}");
        lenient().when(config.services().compute().sshBasePort()).thenReturn(12200);
        lenient().when(config.services().compute().sshMaxPort()).thenReturn(12299);
        lenient().when(config.services().compute().metadataProxy()).thenReturn(true);
        lenient().when(config.services().compute().userDataTimeoutSeconds()).thenReturn(600);
        builder = mock(ContainerBuilder.class);
        spec = mock(ContainerBuilder.Builder.class, invocation ->
                invocation.getMethod().getReturnType() == ContainerBuilder.Builder.class ? invocation.getMock() : null);
        lenient().when(builder.newContainer(anyString())).thenReturn(spec);
        lenient().when(builder.resolveImage(anyString())).thenAnswer(call -> call.getArgument(0));
        lenient().when(spec.build()).thenReturn(new ContainerSpec("oraclelinux:9"));
        lifecycle = mock(ContainerLifecycleManager.class, RETURNS_DEEP_STUBS);
        copyCmd = mock(CopyArchiveToContainerCmd.class, RETURNS_SELF);
        lenient().when(lifecycle.getDockerClient().copyArchiveToContainerCmd(anyString())).thenReturn(copyCmd);
        lenient().when(lifecycle.getDockerClient().infoCmd().exec().getNCPU()).thenReturn(8);
        lenient().when(lifecycle.exec(anyString(), anyList(), anyList(), any())).thenReturn(new ExecResult(0, "", ""));
        images = mock(ImageCacheService.class);
        ports = mock(PortAllocator.class);
        lenient().when(ports.allocate(12200, 12299)).thenReturn(12201);
        ContainerReachableEndpoint endpoint = mock(ContainerReachableEndpoint.class);
        lenient().when(endpoint.baseUrl()).thenReturn("http://host.docker.internal:4599");
        manager = new ComputeInstanceManager(config, builder, lifecycle, images, ports, endpoint);
    }

    private static StoredInstance instance() {
        StoredInstance instance = new StoredInstance();
        instance.setId("ocid1.instance.oc1.iad.unit");
        instance.setCompartmentId("ocid1.compartment.oc1..unit");
        instance.setRegion("us-ashburn-1");
        instance.setBootVolumeId("ocid1.bootvolume.oc1.iad.unit");
        return instance;
    }

    @Test
    void startMountsEachAttachedVolumeAndPrefersTheCommittedBootVolume() {
        when(lifecycle.imageExists("floci-oci-compute-boot-ocid1.bootvolume.oc1.iad.unit:latest")).thenReturn(true);

        manager.start(instance(), ComputeCatalog.IMAGES.get(0), Map.of(),
                List.of(new ComputeInstanceManager.VolumeMount("ocid1.volume.oc1.iad.data", "/mnt/oraclevdb", false),
                        new ComputeInstanceManager.VolumeMount("ocid1.volume.oc1.iad.logs", "/mnt/oraclevdc", true)));

        verify(images, never()).ensureImageExists(anyString());
        verify(builder).newContainer("floci-oci-compute-boot-ocid1.bootvolume.oc1.iad.unit:latest");
        verify(lifecycle).ensureVolume("floci-oci-compute-volume-ocid1.volume.oc1.iad.data");
        verify(spec).withNamedVolume("floci-oci-compute-volume-ocid1.volume.oc1.iad.data", "/mnt/oraclevdb", false);
        verify(spec).withNamedVolume("floci-oci-compute-volume-ocid1.volume.oc1.iad.logs", "/mnt/oraclevdc", true);
    }

    @Test
    void provisioningAgainKeepsKeysAddedInTheGuest(@TempDir Path home) throws Exception {
        Files.createDirectories(home.resolve(".ssh"));
        Files.writeString(home.resolve(".ssh/authorized_keys"), "ssh-ed25519 AAAA from-cloud-config\n");
        String script = "set -u\nhome=" + home + "\n" + String.join("\n", ComputeInstanceManager.authorizedKeysLines());

        ProcessBuilder withKeys = new ProcessBuilder("sh", "-c", script).redirectErrorStream(true);
        withKeys.environment().put("FLOCI_SSH_KEYS", "ssh-ed25519 AAAA metadata\nssh-ed25519 AAAA from-cloud-config");
        for (int run = 0; run < 2; run++) {
            Process process = withKeys.start();
            assertTrue(process.waitFor(10, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue(), new String(process.getInputStream().readAllBytes()));
        }

        assertEquals(List.of("ssh-ed25519 AAAA from-cloud-config", "ssh-ed25519 AAAA metadata"),
                Files.readAllLines(home.resolve(".ssh/authorized_keys")));
    }

    @Test
    void aFailedBootImageInspectionFailsTheStartInsteadOfUsingTheCleanImage() {
        when(lifecycle.imageExists(anyString())).thenThrow(new IllegalStateException("daemon busy"));

        assertThrows(IllegalStateException.class,
                () -> manager.start(instance(), ComputeCatalog.IMAGES.get(0), Map.of(), List.of()));
        verify(builder, never()).newContainer(anyString());
        verify(lifecycle, never()).removeIfExists(anyString());
    }

    @Test
    void commitBootVolumeCommitsTheContainerToTheBootVolumeImage() {
        when(lifecycle.findByName(anyString())).thenReturn(Optional.of(new Container()));

        manager.commitBootVolume(instance());

        verify(lifecycle).commit(manager.containerName(instance()), "floci-oci-compute-boot-ocid1.bootvolume.oc1.iad.unit",
                "latest");
    }

    @Test
    void commitBootVolumeLeavesTheImageWhenTheContainerIsGone() {
        when(lifecycle.findByName(anyString())).thenReturn(Optional.empty());

        manager.commitBootVolume(instance());

        verify(lifecycle, never()).commit(anyString(), anyString(), anyString());
    }

    @Test
    void theImageFamilyPicksTheDockerImage() {
        assertEquals("oraclelinux:9", manager.dockerImage(ComputeCatalog.IMAGES.get(0)));
        assertEquals("ubuntu:24.04", manager.dockerImage(ComputeCatalog.IMAGES.get(2)));
    }

    @Test
    void startPullsFirstThenPublishesSshAndLimitsTheContainer() {
        ComputeInstanceManager.Started started = manager.start(instance(), ComputeCatalog.IMAGES.get(0),
                Map.of("memoryInGBs", 2.0, "vcpus", 16), List.of());

        assertEquals(12201, started.sshHostPort());
        InOrder order = inOrder(images, ports, lifecycle);
        order.verify(images).ensureImageExists("oraclelinux:9");
        order.verify(ports).allocate(12200, 12299);
        order.verify(lifecycle).createAndStart(any());
        verify(spec).withPortBinding(22, 12201);
        verify(spec).withCmd(List.of("tail", "-f", "/dev/null"));
        verify(spec).withMemoryBytes(2L * 1024 * 1024 * 1024);
        verify(spec).withNanoCpus(8_000_000_000L);
        verify(spec).withEnv("OCI_METADATA_BASE_URL", "http://host.docker.internal:4599/opc/v2");
    }

    @Test
    void theMetadataRelayGetsNetAdminAndTheGuestIsNeverPrivileged() {
        manager.start(instance(), ComputeCatalog.IMAGES.get(0), Map.of(), List.of());

        verify(spec).withCapAdd("NET_ADMIN");
        verify(spec, never()).withPrivileged(anyBoolean());
    }

    @Test
    void withoutTheMetadataProxyTheGuestGetsNoExtraCapability() {
        when(config.services().compute().metadataProxy()).thenReturn(false);
        manager.start(instance(), ComputeCatalog.IMAGES.get(0), Map.of(), List.of());

        verify(spec, never()).withCapAdd(any(String[].class));
        verify(spec, never()).withPrivileged(anyBoolean());
    }

    @Test
    void aFailedStartRemovesTheContainerAndReleasesThePort() {
        when(lifecycle.createAndStart(any())).thenThrow(new IllegalStateException("boom"));

        assertThrows(IllegalStateException.class,
                () -> manager.start(instance(), ComputeCatalog.IMAGES.get(0), Map.of(), List.of()));
        verify(ports).release(12201);
        verify(lifecycle, times(2)).removeIfExists(manager.containerName(instance()));
    }

    @Test
    void removeReleasesTheSshPortItClaimed() {
        StoredInstance instance = instance();
        instance.setSshHostPort(manager.start(instance, ComputeCatalog.IMAGES.get(0), Map.of(), List.of()).sshHostPort());

        manager.remove(instance);
        verify(lifecycle).forceRemove(manager.containerName(instance));
        verify(ports).release(12201);
    }

    @Test
    void provisionInstallsCreatesTheUserThenStartsSshdAndTheRelay() {
        manager.provision(instance(), "opc", "ssh-ed25519 AAAA");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> env = ArgumentCaptor.forClass(List.class);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> command = ArgumentCaptor.forClass(List.class);
        verify(lifecycle, times(3)).exec(anyString(), env.capture(), command.capture(), any());
        assertEquals(List.of("FLOCI_USER=opc", "FLOCI_SSH_KEYS=ssh-ed25519 AAAA", "FLOCI_IMDS=1"), env.getAllValues().get(0));
        assertTrue(command.getAllValues().get(0).get(2).contains("useradd -m"));
        assertTrue(command.getAllValues().get(1).get(2).contains("/usr/sbin/sshd"));
        assertEquals(List.of("FLOCI_HOST=host.docker.internal", "FLOCI_PORT=4599"), env.getAllValues().get(2));
        assertTrue(command.getAllValues().get(2).get(2).contains("ip addr add 169.254.169.254/32 dev lo"));
    }

    @Test
    void theInstallRunsUnderTheGuestsTimeoutAndBeforeFlociStopsWaiting() {
        manager.provision(instance(), "opc", null);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> command = ArgumentCaptor.forClass(List.class);
        verify(lifecycle).exec(anyString(), anyList(), command.capture(), eq(Duration.ofSeconds(360)));
        String script = command.getValue().get(2);
        assertTrue(script.contains("timeout -k 30 300 sh -c '" + ComputeInstanceManager.installScript() + "'"), script);
        assertFalse(ComputeInstanceManager.installScript().contains("'"), "it is passed to sh -c in single quotes");
    }

    @Test
    void aFailedInstallIsTriedOnceMoreAndDropsSlowConnections(@TempDir Path bin) throws Exception {
        Path calls = bin.resolve("calls");
        Path dnf = bin.resolve("dnf");
        Files.writeString(dnf, "#!/bin/sh\necho \"$*\" >> " + calls + "\n[ \"$(wc -l < " + calls + ")\" -ge 2 ]\n");
        assertTrue(dnf.toFile().setExecutable(true));
        ProcessBuilder install = new ProcessBuilder("sh", "-c", ComputeInstanceManager.installScript())
                .redirectErrorStream(true);
        install.environment().merge("PATH", bin.toString(), (path, first) -> first + ":" + path);

        Process process = install.start();
        assertTrue(process.waitFor(10, TimeUnit.SECONDS));
        assertEquals(0, process.exitValue(), new String(process.getInputStream().readAllBytes()));
        List<String> attempts = Files.readAllLines(calls);
        assertEquals(2, attempts.size(), attempts.toString());
        assertEquals(attempts.get(0), attempts.get(1));
        assertTrue(attempts.get(0).startsWith("install -y --setopt=timeout=10 --setopt=minrate=200k openssh-server "),
                attempts.get(0));
    }

    @Test
    void anAptInstallDownloadsOnlyUnderTheTimeLimit(@TempDir Path bin) throws Exception {
        Path calls = bin.resolve("calls");
        Path aptGet = bin.resolve("apt-get");
        Path timeout = bin.resolve("timeout");
        Files.writeString(aptGet, "#!/bin/sh\necho \"$*\" >> " + calls + "\nexit 1\n");
        Files.writeString(timeout, "#!/bin/sh\nshift 3\necho \"limited $*\" >> " + calls + "\nexit 124\n");
        assertTrue(aptGet.toFile().setExecutable(true));
        assertTrue(timeout.toFile().setExecutable(true));
        ProcessBuilder install = new ProcessBuilder("/bin/sh", "-c", ComputeInstanceManager.installScript())
                .redirectErrorStream(true);
        install.environment().put("PATH", bin.toString());

        Process process = install.start();
        assertTrue(process.waitFor(10, TimeUnit.SECONDS));
        assertEquals(1, process.exitValue(), new String(process.getInputStream().readAllBytes()));
        List<String> attempts = Files.readAllLines(calls);
        assertEquals(5, attempts.size(), attempts.toString());
        assertTrue(attempts.subList(0, 4).stream().allMatch(call -> call.startsWith("limited apt-get ")),
                attempts.toString());
        assertTrue(attempts.get(4).startsWith("--no-download install -y "), attempts.get(4));
    }

    @Test
    void withoutTheMetadataProxyNoRelayStarts() {
        when(config.services().compute().metadataProxy()).thenReturn(false);
        manager.provision(instance(), "ubuntu", null);
        verify(lifecycle, times(2)).exec(anyString(), anyList(), anyList(), any());
    }

    @Test
    void userDataRunsAsAScriptAndReportsItsExitCode() {
        when(lifecycle.exec(anyString(), anyList(), anyList(), any())).thenReturn(new ExecResult(3, "", "failed"));
        assertEquals(3, manager.runUserData(instance(), "#!/bin/sh\nexit 3\n".getBytes(StandardCharsets.UTF_8)));
        verify(lifecycle.getDockerClient()).copyArchiveToContainerCmd(manager.containerName(instance()));
        verify(copyCmd).withRemotePath("/");
        verify(copyCmd).exec();
        verify(lifecycle).exec(eq(manager.containerName(instance())), eq(List.of()), anyList(), any());
    }

    @Test
    void userDataTravelsAsAFileSoItKeepsEveryByteAndHasNoSizeLimit() throws Exception {
        byte[] script = new byte[300 * 1024];
        Arrays.fill(script, (byte) 'x');
        System.arraycopy("#!/bin/sh\n# \u00ff".getBytes(StandardCharsets.ISO_8859_1), 0, script, 0, 13);
        script[20] = (byte) 0xc3;

        manager.runUserData(instance(), script);

        ArgumentCaptor<InputStream> tarStream = ArgumentCaptor.forClass(InputStream.class);
        verify(copyCmd).withRemotePath("/");
        verify(copyCmd).withTarInputStream(tarStream.capture());
        try (TarArchiveInputStream tar = new TarArchiveInputStream(tarStream.getValue())) {
            TarArchiveEntry entry = tar.getNextEntry();
            assertEquals("var/lib/floci/user-data", entry.getName());
            assertEquals(0700, entry.getMode() & 0777);
            assertArrayEquals(script, tar.readAllBytes());
        }
    }

    @Test
    void userDataThatCannotBeCopiedIsNotRun() {
        doThrow(new NotFoundException("container gone")).when(copyCmd).exec();
        assertEquals(-1, manager.runUserData(instance(), "#!/bin/sh\n".getBytes(StandardCharsets.UTF_8)));
        verify(lifecycle, never()).exec(anyString(), anyList(), anyList(), any());
    }

    @Test
    void userDataRunsUnderTheGuestsTimeoutSoTheScriptAndItsChildrenStop() {
        manager.runUserData(instance(), "#!/bin/sh\nsleep 900\n".getBytes(StandardCharsets.UTF_8));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> command = ArgumentCaptor.forClass(List.class);
        verify(lifecycle).exec(anyString(), anyList(), command.capture(), eq(Duration.ofSeconds(615)));
        String script = command.getValue().get(2);
        assertTrue(script.contains("exec timeout -k 5 600 /var/lib/floci/user-data >> /var/log/cloud-init-output.log 2>&1"),
                script);
        assertTrue(script.indexOf("command -v timeout") < script.indexOf("exec timeout"), script);
    }

    @Test
    void aRecreatedContainerKeepsThePortTheInstanceAlreadyHolds() {
        StoredInstance instance = instance();
        instance.setSshHostPort(manager.start(instance, ComputeCatalog.IMAGES.get(0), Map.of(), List.of()).sshHostPort());

        assertEquals(12201, manager.start(instance, ComputeCatalog.IMAGES.get(0), Map.of(), List.of()).sshHostPort());
        verify(ports, times(1)).allocate(12200, 12299);
        verify(ports, never()).reclaim(anyInt());
        verify(ports, never()).release(anyInt());
    }

    @Test
    void aReservedPortIsTheOneTheInstanceStartsOnAfterARestart() {
        StoredInstance instance = instance();
        instance.setSshHostPort(12250);
        manager.reservePort(12250, instance.getId());

        assertEquals(12250, manager.start(instance, ComputeCatalog.IMAGES.get(0), Map.of(), List.of()).sshHostPort());
        verify(ports).markReserved(12250);
        verify(ports, never()).allocate(anyInt(), anyInt());
        manager.remove(instance);
        verify(ports).release(12250);
    }

    @Test
    void resumeOfAMissingContainerAsksForANewOne() {
        when(lifecycle.findByName(anyString())).thenReturn(Optional.empty());
        assertTrue(manager.resume(instance()).isEmpty());
        verify(lifecycle, never()).start(anyString());
        verify(ports, never()).markReserved(anyInt());
    }

    @Test
    void freezePausesOnlyARunningContainer() {
        String name = manager.containerName(instance());
        InspectContainerResponse container = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        when(lifecycle.inspect(name)).thenReturn(Optional.of(container));
        when(container.getState().getRunning()).thenReturn(false);
        assertFalse(manager.freeze(instance()));
        verify(lifecycle, never()).pause(anyString());

        when(container.getState().getRunning()).thenReturn(true);
        assertTrue(manager.freeze(instance()));
        verify(lifecycle).pause(name);

        when(lifecycle.inspect(name)).thenReturn(Optional.empty());
        assertFalse(manager.freeze(instance()));
    }

    @Test
    void aCommandThatMeetsAPausedContainerRunsOnceItRunsAgain() {
        when(lifecycle.exec(anyString(), anyList(), anyList(), any()))
                .thenThrow(new IllegalStateException("Container abc is paused, unpause the container before exec"))
                .thenReturn(new ExecResult(0, "", ""));
        assertEquals(0, manager.runUserData(instance(), "#!/bin/sh\n".getBytes(StandardCharsets.UTF_8)));
        verify(lifecycle, times(2)).exec(anyString(), anyList(), anyList(), any());
    }

    @Test
    void resumeUnpausesAContainerThatAnInterruptedBackupLeftPaused() {
        String name = manager.containerName(instance());
        InspectContainerResponse container = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        when(container.getState().getPaused()).thenReturn(true);
        when(lifecycle.findByName(name)).thenReturn(Optional.of(new Container()));
        when(lifecycle.inspect(name)).thenReturn(Optional.of(container));

        manager.resume(instance());

        InOrder order = inOrder(lifecycle);
        order.verify(lifecycle).unpause(name);
        order.verify(lifecycle).start(name);
    }
}
