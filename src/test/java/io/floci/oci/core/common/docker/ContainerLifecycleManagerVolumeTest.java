package io.floci.oci.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.*;
import com.github.dockerjava.api.exception.DockerException;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.core.command.WaitContainerResultCallback;
import io.floci.core.docker.ContainerDetector;
import io.floci.oci.config.EmulatorConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;
import java.util.OptionalLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ContainerLifecycleManagerVolumeTest {

    @Mock
    private DockerClient dockerClient;

    @Mock
    private ImageCacheService imageCacheService;

    @Mock
    private ContainerDetector containerDetector;

    @Mock
    private EmulatorConfig config;

    private ContainerLifecycleManager manager;

    @BeforeEach
    void setUp() {
        manager = new ContainerLifecycleManager(dockerClient, imageCacheService, containerDetector, config);
    }

    @Test
    void removeIfExists_alsoRemovesTheContainersAnonymousVolumes() {
        RemoveContainerCmd cmd = mock(RemoveContainerCmd.class, RETURNS_SELF);
        when(dockerClient.removeContainerCmd("floci-oci-oke-x")).thenReturn(cmd);

        manager.removeIfExists("floci-oci-oke-x");

        verify(cmd).withForce(true);
        verify(cmd).withRemoveVolumes(true);
        verify(cmd).exec();
    }

    @Test
    void volumeExists_returnsTrue_whenVolumeExists() {
        InspectVolumeCmd cmd = mock(InspectVolumeCmd.class);
        when(dockerClient.inspectVolumeCmd("my-volume")).thenReturn(cmd);
        when(cmd.exec()).thenReturn(mock(InspectVolumeResponse.class));

        assertTrue(manager.volumeExists("my-volume"));
    }

    @Test
    void volumeExists_returnsFalse_whenVolumeNotFound() {
        InspectVolumeCmd cmd = mock(InspectVolumeCmd.class);
        when(dockerClient.inspectVolumeCmd("nonexistent")).thenReturn(cmd);
        when(cmd.exec()).thenThrow(new NotFoundException("No such volume"));

        assertFalse(manager.volumeExists("nonexistent"));
    }

    @Test
    void volumeExists_returnsFalse_forNullName() {
        assertFalse(manager.volumeExists(null));
        verifyNoInteractions(dockerClient);
    }

    @Test
    void volumeExists_returnsFalse_forBlankName() {
        assertFalse(manager.volumeExists("  "));
        verifyNoInteractions(dockerClient);
    }

    @Test
    void volumeExists_returnsFalse_forAbsolutePath() {
        assertFalse(manager.volumeExists("/var/lib/data"));
        verifyNoInteractions(dockerClient);
    }

    @Test
    void volumeExists_returnsFalse_forRelativePath() {
        assertFalse(manager.volumeExists("./data"));
        verifyNoInteractions(dockerClient);
    }

    @Test
    void volumeExists_returnsFalse_forWindowsAbsolutePathBackslash() {
        assertFalse(manager.volumeExists("C:\\Users\\data"));
        verifyNoInteractions(dockerClient);
    }

    @Test
    void volumeExists_returnsFalse_forWindowsAbsolutePathForwardSlash() {
        assertFalse(manager.volumeExists("D:/sources/data"));
        verifyNoInteractions(dockerClient);
    }

    @Test
    void volumeExists_returnsFalse_onDockerException() {
        InspectVolumeCmd cmd = mock(InspectVolumeCmd.class);
        when(dockerClient.inspectVolumeCmd("some-volume")).thenReturn(cmd);
        when(cmd.exec()).thenThrow(new DockerException("Connection refused", 500));

        assertFalse(manager.volumeExists("some-volume"));
    }

    @Test
    void volumeConfirmedAbsent_onlyOnADefiniteNotFound() {
        InspectVolumeCmd missing = mock(InspectVolumeCmd.class);
        when(dockerClient.inspectVolumeCmd("missing")).thenReturn(missing);
        when(missing.exec()).thenThrow(new NotFoundException("No such volume"));
        InspectVolumeCmd present = mock(InspectVolumeCmd.class);
        when(dockerClient.inspectVolumeCmd("present")).thenReturn(present);
        when(present.exec()).thenReturn(mock(InspectVolumeResponse.class));
        InspectVolumeCmd unreachable = mock(InspectVolumeCmd.class);
        when(dockerClient.inspectVolumeCmd("unreachable")).thenReturn(unreachable);
        when(unreachable.exec()).thenThrow(new DockerException("Connection refused", 500));

        assertTrue(manager.volumeConfirmedAbsent("missing"));
        assertFalse(manager.volumeConfirmedAbsent("present"));
        assertFalse(manager.volumeConfirmedAbsent("unreachable"), "a failed inspection must not read as absent");
    }

    @Test
    void ensureSharedVolume_noOwnershipConfig_createsVolumeButNoHelperContainer() {
        InspectVolumeCmd cmd = mock(InspectVolumeCmd.class);
        when(dockerClient.inspectVolumeCmd("shared")).thenReturn(cmd);
        when(cmd.exec()).thenReturn(mock(InspectVolumeResponse.class)); // volume already exists

        manager.ensureSharedVolume("shared", OptionalLong.empty(), OptionalLong.empty(),
                Optional.empty(), "busybox:stable");

        // No ownership requested -> degrades to a plain named volume: no helper container is
        // spun up and no init image is pulled (proves the clean-source default is a no-op).
        verify(dockerClient, never()).createContainerCmd(anyString());
        verifyNoInteractions(imageCacheService);
    }

    @Test
    void ensureSharedVolume_withOwnership_runsChownChmodHelperExactlyOnce() {
        InspectVolumeCmd ivc = mock(InspectVolumeCmd.class);
        when(dockerClient.inspectVolumeCmd("shared")).thenReturn(ivc);
        when(ivc.exec()).thenReturn(mock(InspectVolumeResponse.class));

        CreateContainerCmd ccc = mock(CreateContainerCmd.class, RETURNS_SELF);
        when(dockerClient.createContainerCmd("busybox:stable")).thenReturn(ccc);
        CreateContainerResponse resp = mock(CreateContainerResponse.class);
        when(resp.getId()).thenReturn("helper-id");
        when(ccc.exec()).thenReturn(resp);

        StartContainerCmd scc = mock(StartContainerCmd.class);
        when(dockerClient.startContainerCmd("helper-id")).thenReturn(scc);

        WaitContainerCmd wcc = mock(WaitContainerCmd.class);
        when(dockerClient.waitContainerCmd("helper-id")).thenReturn(wcc);
        WaitContainerResultCallback wcb = mock(WaitContainerResultCallback.class);
        when(wcc.exec(any(WaitContainerResultCallback.class))).thenReturn(wcb);
        when(wcb.awaitStatusCode(anyLong(), any())).thenReturn(0);

        RemoveContainerCmd rcc = mock(RemoveContainerCmd.class, RETURNS_SELF);
        when(dockerClient.removeContainerCmd("helper-id")).thenReturn(rcc);

        manager.ensureSharedVolume("shared", OptionalLong.of(1001), OptionalLong.of(1001),
                Optional.of("2775"), "busybox:stable");
        // Second call is a no-op thanks to the run-once guard.
        manager.ensureSharedVolume("shared", OptionalLong.of(1001), OptionalLong.of(1001),
                Optional.of("2775"), "busybox:stable");

        verify(imageCacheService, times(1)).ensureImageExists("busybox:stable");
        // The setgid bit is carried by the 4-digit octal (2775) rather than a separate chmod g+s.
        verify(ccc, times(1)).withCmd("sh", "-c",
                "chown 1001:1001 /floci-shared-volume && chmod 2775 /floci-shared-volume && true");
        verify(dockerClient, times(1)).createContainerCmd("busybox:stable");
        verify(dockerClient, times(1)).removeContainerCmd("helper-id");
    }

    @Test
    void ensureSharedVolume_afterTheVolumeIsDeleted_setsOwnershipUpAgain() {
        InspectVolumeCmd ivc = mock(InspectVolumeCmd.class);
        when(dockerClient.inspectVolumeCmd("shared")).thenReturn(ivc);
        when(ivc.exec()).thenReturn(mock(InspectVolumeResponse.class));
        CreateContainerCmd ccc = mock(CreateContainerCmd.class, RETURNS_SELF);
        when(dockerClient.createContainerCmd("busybox:stable")).thenReturn(ccc);
        CreateContainerResponse resp = mock(CreateContainerResponse.class);
        when(resp.getId()).thenReturn("helper-id");
        when(ccc.exec()).thenReturn(resp);
        when(dockerClient.startContainerCmd("helper-id")).thenReturn(mock(StartContainerCmd.class));
        WaitContainerCmd wcc = mock(WaitContainerCmd.class);
        when(dockerClient.waitContainerCmd("helper-id")).thenReturn(wcc);
        WaitContainerResultCallback wcb = mock(WaitContainerResultCallback.class);
        when(wcc.exec(any(WaitContainerResultCallback.class))).thenReturn(wcb);
        when(wcb.awaitStatusCode(anyLong(), any())).thenReturn(0);
        when(dockerClient.removeContainerCmd("helper-id")).thenReturn(mock(RemoveContainerCmd.class, RETURNS_SELF));
        when(dockerClient.removeVolumeCmd("shared")).thenReturn(mock(RemoveVolumeCmd.class));

        manager.ensureSharedVolume("shared", OptionalLong.of(0), OptionalLong.of(3000), Optional.of("2775"),
                "busybox:stable");
        manager.deleteVolume("shared");
        manager.ensureSharedVolume("shared", OptionalLong.of(0), OptionalLong.of(3000), Optional.of("2775"),
                "busybox:stable");

        verify(dockerClient, times(2)).createContainerCmd("busybox:stable");
    }

    @Test
    void ensureSharedVolume_withAGroupIdAboveTheIntRange_chownsItUnchanged() {
        InspectVolumeCmd ivc = mock(InspectVolumeCmd.class);
        when(dockerClient.inspectVolumeCmd("shared")).thenReturn(ivc);
        when(ivc.exec()).thenReturn(mock(InspectVolumeResponse.class));
        CreateContainerCmd ccc = mock(CreateContainerCmd.class, RETURNS_SELF);
        when(dockerClient.createContainerCmd("busybox:stable")).thenReturn(ccc);
        CreateContainerResponse resp = mock(CreateContainerResponse.class);
        when(resp.getId()).thenReturn("helper-id");
        when(ccc.exec()).thenReturn(resp);
        when(dockerClient.startContainerCmd("helper-id")).thenReturn(mock(StartContainerCmd.class));
        WaitContainerCmd wcc = mock(WaitContainerCmd.class);
        when(dockerClient.waitContainerCmd("helper-id")).thenReturn(wcc);
        WaitContainerResultCallback wcb = mock(WaitContainerResultCallback.class);
        when(wcc.exec(any(WaitContainerResultCallback.class))).thenReturn(wcb);
        when(wcb.awaitStatusCode(anyLong(), any())).thenReturn(0);
        when(dockerClient.removeContainerCmd("helper-id")).thenReturn(mock(RemoveContainerCmd.class, RETURNS_SELF));

        manager.ensureSharedVolume("shared", OptionalLong.of(0), OptionalLong.of(4_294_967_294L),
                Optional.of("2775"), "busybox:stable");

        verify(ccc).withCmd("sh", "-c",
                "chown 0:4294967294 /floci-shared-volume && chmod 2775 /floci-shared-volume && true");
    }

    @Test
    void ensureSharedVolume_partialOwnershipConfig_isRejected() {
        InspectVolumeCmd cmd = mock(InspectVolumeCmd.class);
        when(dockerClient.inspectVolumeCmd("shared")).thenReturn(cmd);
        when(cmd.exec()).thenReturn(mock(InspectVolumeResponse.class));

        // owner-uid without owner-gid is not a valid CreationInfo — reject rather than emit
        // a malformed `chown 1001:` that fails in busybox.
        assertThrows(IllegalArgumentException.class, () ->
                manager.ensureSharedVolume("shared", OptionalLong.of(1001), OptionalLong.empty(),
                        Optional.empty(), "busybox:stable"));
        verify(dockerClient, never()).createContainerCmd(anyString());
    }

    @Test
    void ensureSharedVolume_invalidRootPermissions_isRejected() {
        InspectVolumeCmd cmd = mock(InspectVolumeCmd.class);
        when(dockerClient.inspectVolumeCmd("shared")).thenReturn(cmd);
        when(cmd.exec()).thenReturn(mock(InspectVolumeResponse.class));

        // Non-octal permissions must be rejected before being spliced into the helper's sh -c.
        assertThrows(IllegalArgumentException.class, () ->
                manager.ensureSharedVolume("shared", OptionalLong.of(1001), OptionalLong.of(1001),
                        Optional.of("999"), "busybox:stable"));
        verify(dockerClient, never()).createContainerCmd(anyString());
    }

    @Test
    void ensureSharedVolume_helperNonZeroExit_retriesOnNextLaunch() {
        InspectVolumeCmd ivc = mock(InspectVolumeCmd.class);
        when(dockerClient.inspectVolumeCmd("shared")).thenReturn(ivc);
        when(ivc.exec()).thenReturn(mock(InspectVolumeResponse.class));

        CreateContainerCmd ccc = mock(CreateContainerCmd.class, RETURNS_SELF);
        when(dockerClient.createContainerCmd("busybox:stable")).thenReturn(ccc);
        CreateContainerResponse resp = mock(CreateContainerResponse.class);
        when(resp.getId()).thenReturn("helper-id");
        when(ccc.exec()).thenReturn(resp);
        when(dockerClient.startContainerCmd("helper-id")).thenReturn(mock(StartContainerCmd.class));
        WaitContainerCmd wcc = mock(WaitContainerCmd.class);
        when(dockerClient.waitContainerCmd("helper-id")).thenReturn(wcc);
        WaitContainerResultCallback wcb = mock(WaitContainerResultCallback.class);
        when(wcc.exec(any(WaitContainerResultCallback.class))).thenReturn(wcb);
        when(wcb.awaitStatusCode(anyLong(), any())).thenReturn(1); // helper fails
        when(dockerClient.removeContainerCmd("helper-id")).thenReturn(mock(RemoveContainerCmd.class, RETURNS_SELF));

        // A non-zero helper exit must not memoise the volume as initialised — the next launch
        // retries rather than leaving the root root:root 0755 forever.
        manager.ensureSharedVolume("shared", OptionalLong.of(1001), OptionalLong.of(1001),
                Optional.of("0777"), "busybox:stable");
        manager.ensureSharedVolume("shared", OptionalLong.of(1001), OptionalLong.of(1001),
                Optional.of("0777"), "busybox:stable");

        verify(dockerClient, times(2)).createContainerCmd("busybox:stable");
    }
}

