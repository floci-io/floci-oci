package io.floci.oci.services.compute;

import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.docker.ContainerBuilder;
import io.floci.oci.core.common.docker.ContainerLifecycleManager;
import io.floci.oci.core.common.docker.ContainerLifecycleManager.ExecResult;
import io.floci.oci.core.common.docker.ContainerReachableEndpoint;
import io.floci.oci.core.common.docker.ContainerSpec;
import io.floci.oci.core.common.docker.ImageCacheService;
import io.floci.oci.core.common.docker.PortAllocator;
import io.floci.oci.services.compute.model.StoredInstance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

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
        return instance;
    }

    @Test
    void theImageFamilyPicksTheDockerImage() {
        assertEquals("oraclelinux:9", manager.dockerImage(ComputeCatalog.IMAGES.get(0)));
        assertEquals("ubuntu:24.04", manager.dockerImage(ComputeCatalog.IMAGES.get(2)));
    }

    @Test
    void startPullsFirstThenPublishesSshAndLimitsTheContainer() {
        ComputeInstanceManager.Started started = manager.start(instance(), ComputeCatalog.IMAGES.get(0),
                Map.of("memoryInGBs", 2.0, "vcpus", 16));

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
        manager.start(instance(), ComputeCatalog.IMAGES.get(0), Map.of());

        verify(spec).withCapAdd("NET_ADMIN");
        verify(spec, never()).withPrivileged(anyBoolean());
    }

    @Test
    void withoutTheMetadataProxyTheGuestGetsNoExtraCapability() {
        when(config.services().compute().metadataProxy()).thenReturn(false);
        manager.start(instance(), ComputeCatalog.IMAGES.get(0), Map.of());

        verify(spec, never()).withCapAdd(any(String[].class));
        verify(spec, never()).withPrivileged(anyBoolean());
    }

    @Test
    void aFailedStartRemovesTheContainerAndReleasesThePort() {
        when(lifecycle.createAndStart(any())).thenThrow(new IllegalStateException("boom"));

        assertThrows(IllegalStateException.class,
                () -> manager.start(instance(), ComputeCatalog.IMAGES.get(0), Map.of()));
        verify(ports).release(12201);
        verify(lifecycle, times(2)).removeIfExists(manager.containerName(instance()));
    }

    @Test
    void removeReleasesTheSshPortItClaimed() {
        StoredInstance instance = instance();
        instance.setSshHostPort(manager.start(instance, ComputeCatalog.IMAGES.get(0), Map.of()).sshHostPort());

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
    void withoutTheMetadataProxyNoRelayStarts() {
        when(config.services().compute().metadataProxy()).thenReturn(false);
        manager.provision(instance(), "ubuntu", null);
        verify(lifecycle, times(2)).exec(anyString(), anyList(), anyList(), any());
    }

    @Test
    void userDataRunsAsAScriptAndReportsItsExitCode() {
        when(lifecycle.exec(anyString(), anyList(), anyList(), any())).thenReturn(new ExecResult(3, "", "failed"));
        assertEquals(3, manager.runUserData(instance(), "#!/bin/sh\nexit 3\n"));
        verify(lifecycle).exec(eq(manager.containerName(instance())), eq(List.of("FLOCI_USER_DATA=#!/bin/sh\nexit 3\n")),
                anyList(), any());
    }

    @Test
    void userDataRunsUnderTheGuestsTimeoutSoTheScriptAndItsChildrenStop() {
        manager.runUserData(instance(), "#!/bin/sh\nsleep 900\n");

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
        instance.setSshHostPort(manager.start(instance, ComputeCatalog.IMAGES.get(0), Map.of()).sshHostPort());

        assertEquals(12201, manager.start(instance, ComputeCatalog.IMAGES.get(0), Map.of()).sshHostPort());
        verify(ports, times(1)).allocate(12200, 12299);
        verify(ports, never()).reclaim(anyInt());
        verify(ports, never()).release(anyInt());
    }

    @Test
    void aReservedPortIsTheOneTheInstanceStartsOnAfterARestart() {
        StoredInstance instance = instance();
        instance.setSshHostPort(12250);
        manager.reservePort(12250, instance.getId());

        assertEquals(12250, manager.start(instance, ComputeCatalog.IMAGES.get(0), Map.of()).sshHostPort());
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
}
