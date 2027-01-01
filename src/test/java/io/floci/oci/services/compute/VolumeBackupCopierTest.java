package io.floci.oci.services.compute;

import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.docker.ContainerBuilder;
import io.floci.oci.core.common.docker.ContainerLifecycleManager;
import io.floci.oci.core.common.docker.ContainerLifecycleManager.ExecResult;
import io.floci.oci.core.common.docker.ContainerSpec;
import io.floci.oci.core.common.docker.ImageCacheService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class VolumeBackupCopierTest {

    private static final String VOLUME = "ocid1.volume.oc1.iad.unit";
    private static final String BACKUP = "ocid1.volumebackup.oc1.iad.unit";

    private ContainerBuilder.Builder spec;
    private ContainerLifecycleManager lifecycle;
    private VolumeBackupCopier copier;
    private String backupName;
    private String copyContainer;

    @BeforeEach
    void setUp() {
        ContainerBuilder builder = mock(ContainerBuilder.class);
        spec = mock(ContainerBuilder.Builder.class, invocation ->
                invocation.getMethod().getReturnType() == ContainerBuilder.Builder.class ? invocation.getMock() : null);
        when(builder.newContainer(any())).thenReturn(spec);
        lenient().when(spec.build()).thenReturn(new ContainerSpec("oraclelinux:9"));
        lifecycle = mock(ContainerLifecycleManager.class);
        ComputeInstanceManager instances = mock(ComputeInstanceManager.class);
        when(instances.volumeName(VOLUME)).thenReturn("the-volume");
        copier = new VolumeBackupCopier(mock(EmulatorConfig.class, RETURNS_DEEP_STUBS), builder, lifecycle,
                mock(ImageCacheService.class), instances);
        backupName = copier.backupName(BACKUP);
        copyContainer = backupName + "-copy";
    }

    private void copyAnswers(ExecResult result) {
        when(lifecycle.exec(anyString(), anyList(), anyList(), any())).thenReturn(result);
    }

    @Test
    void theVolumeIsReadOnlyAndFrozenOnlyWhileItIsCopied() {
        copyAnswers(new ExecResult(0, "12\n", ""));
        assertEquals(12 * 1024, copier.backUp(VOLUME, true, BACKUP, copy -> {
            verify(lifecycle).createAndStart(any());
            verify(lifecycle, never()).exec(anyString(), anyList(), anyList(), any());
            copy.run();
        }));
        verify(spec).withNamedVolume(eq("the-volume"), anyString(), eq(true));
        verify(spec).withNamedVolume(eq(backupName), anyString());
        InOrder order = inOrder(lifecycle);
        order.verify(lifecycle).exec(eq(copyContainer), eq(List.of()), anyList(), any());
        order.verify(lifecycle).removeIfExists(copyContainer);
    }

    @Test
    void aFailedCopyIsReportedAndItsContainerRemoved() {
        copyAnswers(new ExecResult(1, "", "cp: No space left on device"));
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> copier.backUp(VOLUME, true, BACKUP, Runnable::run));
        assertTrue(e.getMessage().contains("No space left on device"));
        verify(lifecycle, times(2)).removeIfExists(copyContainer);
    }

    @Test
    void aVolumeWithoutADockerVolumeIsAnEmptyBackupOnlyWhenItNeverHadOne() {
        when(lifecycle.volumeConfirmedAbsent("the-volume")).thenReturn(true);
        assertThrows(IllegalStateException.class, () -> copier.backUp(VOLUME, true, BACKUP, Runnable::run));
        verify(lifecycle, never()).ensureVolume(anyString());

        assertEquals(0, copier.backUp(VOLUME, false, BACKUP, Runnable::run));
        verify(lifecycle).ensureVolume(backupName);
        verify(lifecycle, never()).ensureVolume("the-volume");
        verify(lifecycle, never()).createAndStart(any());
    }

    @Test
    void aBackupWhoseFilesAreGoneIsNotRestoredAsAnEmptyVolume() {
        when(lifecycle.volumeConfirmedAbsent(backupName)).thenReturn(true);
        assertThrows(IllegalStateException.class, () -> copier.restore(BACKUP, VOLUME));
        verify(lifecycle, never()).createAndStart(any());
    }

    @Test
    void removeEndsACopyThatStillRunsFirst() {
        copier.remove(BACKUP);
        InOrder order = inOrder(lifecycle);
        order.verify(lifecycle).removeIfExists(copyContainer);
        order.verify(lifecycle).deleteVolume(backupName);
    }
}
