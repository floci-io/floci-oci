package io.floci.oci.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.InspectImageCmd;
import com.github.dockerjava.api.command.InspectImageResponse;
import com.github.dockerjava.api.command.LogContainerCmd;
import com.github.dockerjava.api.command.RestartContainerCmd;
import com.github.dockerjava.api.command.StopContainerCmd;
import com.github.dockerjava.api.exception.InternalServerErrorException;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.StreamType;
import io.floci.core.docker.ContainerDetector;
import io.floci.oci.config.EmulatorConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ContainerLifecycleManagerContainerOpsTest {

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
    void imageExistsOnlyReadsADefiniteNotFoundAsAbsent() {
        InspectImageCmd present = mock(InspectImageCmd.class);
        InspectImageCmd missing = mock(InspectImageCmd.class);
        InspectImageCmd failing = mock(InspectImageCmd.class);
        when(dockerClient.inspectImageCmd("present")).thenReturn(present);
        when(dockerClient.inspectImageCmd("missing")).thenReturn(missing);
        when(dockerClient.inspectImageCmd("failing")).thenReturn(failing);
        when(present.exec()).thenReturn(mock(InspectImageResponse.class));
        when(missing.exec()).thenThrow(new NotFoundException("No such image"));
        when(failing.exec()).thenThrow(new InternalServerErrorException("daemon busy"));

        assertTrue(manager.imageExists("present"));
        assertFalse(manager.imageExists("missing"));
        assertThrows(InternalServerErrorException.class, () -> manager.imageExists("failing"));
    }

    @Test
    void inspectIsEmptyForAMissingContainer() {
        InspectContainerCmd cmd = mock(InspectContainerCmd.class);
        when(dockerClient.inspectContainerCmd("gone")).thenReturn(cmd);
        when(cmd.exec()).thenThrow(new NotFoundException("No such container"));

        assertEquals(Optional.empty(), manager.inspect("gone"));
    }

    @Test
    void inspectReturnsWhatDockerReports() {
        InspectContainerCmd cmd = mock(InspectContainerCmd.class);
        InspectContainerResponse response = mock(InspectContainerResponse.class);
        when(dockerClient.inspectContainerCmd("web")).thenReturn(cmd);
        when(cmd.exec()).thenReturn(response);

        assertSame(response, manager.inspect("web").orElseThrow());
    }

    @Test
    void stopAndRestartPassTheTimeout() {
        StopContainerCmd stop = mock(StopContainerCmd.class);
        RestartContainerCmd restart = mock(RestartContainerCmd.class);
        when(dockerClient.stopContainerCmd("web")).thenReturn(stop);
        when(stop.withTimeout(5)).thenReturn(stop);
        when(dockerClient.restartContainerCmd("web")).thenReturn(restart);
        when(restart.withTimeout(5)).thenReturn(restart);

        manager.stop("web", 5);
        manager.restart("web", 5);

        verify(stop).exec();
        verify(restart).exec();
    }

    @Test
    void logsOfAMissingContainerAreEmpty() {
        LogContainerCmd cmd = mock(LogContainerCmd.class);
        when(dockerClient.logContainerCmd("gone")).thenReturn(cmd);
        when(cmd.withStdOut(true)).thenReturn(cmd);
        when(cmd.withStdErr(true)).thenReturn(cmd);
        when(cmd.exec(any())).thenThrow(new NotFoundException("No such container"));

        assertEquals("", manager.logs("gone", 1024, Duration.ofSeconds(1)));
    }

    @Test
    void aLogLineSplitOverFramesIsReadWhole() {
        LogContainerCmd cmd = mock(LogContainerCmd.class, RETURNS_SELF);
        when(dockerClient.logContainerCmd("web")).thenReturn(cmd);
        when(cmd.exec(any())).thenAnswer(call -> {
            ResultCallback<Frame> callback = call.getArgument(0);
            callback.onNext(frame(StreamType.STDERR, "one\ntw"));
            callback.onNext(frame(StreamType.STDOUT, "other\n"));
            callback.onNext(frame(StreamType.STDERR, "o\nlast"));
            callback.onComplete();
            return callback;
        });
        List<String> lines = new ArrayList<>();

        assertTrue(manager.readLogLines("web", Instant.ofEpochSecond(7), Duration.ofSeconds(1), lines::add));

        assertEquals(List.of("one", "other", "two", "last"), lines);
        verify(cmd).withSince(7);
    }

    private static Frame frame(StreamType stream, String text) {
        return new Frame(stream, text.getBytes(StandardCharsets.UTF_8));
    }
}
