package io.floci.oci.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CopyArchiveToContainerCmd;
import com.github.dockerjava.api.exception.NotFoundException;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.DockerRetry;
import io.floci.oci.config.EmulatorConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ContainerLifecycleManagerCopyTest {

    private static final String CONTAINER = "floci-oci-db";

    private DockerClient dockerClient;
    private CopyArchiveToContainerCmd copyCmd;
    private ContainerLifecycleManager manager;

    @BeforeEach
    void setUp() {
        dockerClient = mock(DockerClient.class);
        copyCmd = mock(CopyArchiveToContainerCmd.class, RETURNS_SELF);
        when(dockerClient.copyArchiveToContainerCmd(CONTAINER)).thenReturn(copyCmd);
        manager = new ContainerLifecycleManager(dockerClient, mock(ImageCacheService.class),
                mock(ContainerDetector.class), mock(EmulatorConfig.class));
    }

    @Test
    void copyToContainerStreamsArchiveAndReopensItOnRetry(@TempDir Path dir) throws Exception {
        byte[] archiveBytes = "dump-archive-bytes-for-retry-verification".getBytes(StandardCharsets.UTF_8);
        Path archive = dir.resolve("dump.tar");
        Files.write(archive, archiveBytes);

        AtomicReference<InputStream> currentStream = new AtomicReference<>();
        when(copyCmd.withTarInputStream(any(InputStream.class))).thenAnswer(invocation -> {
            currentStream.set(invocation.getArgument(0));
            return copyCmd;
        });

        AtomicInteger attempts = new AtomicInteger();
        List<byte[]> received = new ArrayList<>();
        doAnswer(invocation -> {
            int attempt = attempts.incrementAndGet();
            InputStream in = currentStream.get();
            if (attempt == 1) {
                byte[] prefix = new byte[4];
                in.read(prefix);
                throw new RuntimeException(new IOException("Broken pipe"));
            }
            received.add(in.readAllBytes());
            return null;
        }).when(copyCmd).exec();

        manager.copyToContainer(CONTAINER, archive, "/tmp", 3, 0L);

        assertEquals(2, attempts.get());
        assertEquals(1, received.size());
        assertArrayEquals(archiveBytes, received.get(0));
        verify(copyCmd, times(2)).withRemotePath("/tmp");
    }

    @Test
    void copyToContainerDoesNotRetryLocalReadFailure(@TempDir Path dir) {
        Path missing = dir.resolve("missing.tar");
        AtomicReference<InputStream> currentStream = new AtomicReference<>();
        when(copyCmd.withTarInputStream(any(InputStream.class))).thenAnswer(invocation -> {
            currentStream.set(invocation.getArgument(0));
            return copyCmd;
        });
        doAnswer(invocation -> {
            currentStream.get().readAllBytes();
            return null;
        }).when(copyCmd).exec();

        RuntimeException thrown = assertThrows(RuntimeException.class,
                () -> manager.copyToContainer(CONTAINER, missing, "/tmp", 3, 0L));

        DockerRetry.LocalFailure local = assertInstanceOf(DockerRetry.LocalFailure.class, thrown.getCause());
        assertInstanceOf(NoSuchFileException.class, local.getCause());
        verify(dockerClient, times(1)).copyArchiveToContainerCmd(anyString());
    }

    @Test
    void copyToContainerDoesNotRetryDaemonRejection(@TempDir Path dir) throws Exception {
        Path archive = dir.resolve("dump.tar");
        Files.writeString(archive, "archive");
        doAnswer(invocation -> {
            throw new NotFoundException("No such container");
        }).when(copyCmd).exec();

        RuntimeException thrown = assertThrows(RuntimeException.class,
                () -> manager.copyToContainer(CONTAINER, archive, "/tmp", 3, 0L));

        assertInstanceOf(NotFoundException.class, thrown.getCause());
        verify(dockerClient, times(1)).copyArchiveToContainerCmd(anyString());
    }
}
