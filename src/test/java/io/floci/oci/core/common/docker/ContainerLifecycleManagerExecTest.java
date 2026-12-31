package io.floci.oci.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.ExecCreateCmd;
import com.github.dockerjava.api.command.ExecCreateCmdResponse;
import com.github.dockerjava.api.command.ExecStartCmd;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.StreamType;
import io.floci.core.docker.ContainerDetector;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.docker.ContainerLifecycleManager.ExecResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ContainerLifecycleManagerExecTest {

    private static final String CONTAINER = "floci-oci-db";
    private static final String EXEC_ID = "exec-1";

    private DockerClient dockerClient;
    private ExecStartCmd startCmd;
    private ContainerLifecycleManager manager;

    @BeforeEach
    void setUp() {
        dockerClient = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        ExecCreateCmd createCmd = mock(ExecCreateCmd.class, RETURNS_SELF);
        ExecCreateCmdResponse created = mock(ExecCreateCmdResponse.class);
        when(created.getId()).thenReturn(EXEC_ID);
        when(createCmd.exec()).thenReturn(created);
        when(dockerClient.execCreateCmd(CONTAINER)).thenReturn(createCmd);
        startCmd = mock(ExecStartCmd.class);
        when(dockerClient.execStartCmd(EXEC_ID)).thenReturn(startCmd);
        manager = new ContainerLifecycleManager(dockerClient, mock(ImageCacheService.class),
                mock(ContainerDetector.class), mock(EmulatorConfig.class));
    }

    @Test
    void execReturnsTheExitCodeAndBothStreams() {
        when(startCmd.exec(any())).thenAnswer(invocation -> {
            ResultCallback<Frame> callback = invocation.getArgument(0);
            callback.onNext(frame(StreamType.STDOUT, "1 row"));
            callback.onNext(frame(StreamType.STDERR, "NOTICE: done"));
            callback.onComplete();
            return callback;
        });
        when(dockerClient.inspectExecCmd(EXEC_ID).exec().getExitCodeLong()).thenReturn(3L);

        ExecResult result = manager.exec(CONTAINER, List.of("PGPASSWORD=x"), List.of("psql", "-c", "select 1"),
                Duration.ofSeconds(5));

        assertEquals(new ExecResult(3, "1 row", "NOTICE: done"), result);
    }

    @Test
    void execKeepsStderrWhenTheCommandTimesOut() {
        when(startCmd.exec(any())).thenAnswer(invocation -> {
            ResultCallback<Frame> callback = invocation.getArgument(0);
            callback.onNext(frame(StreamType.STDOUT, "partial"));
            callback.onNext(frame(StreamType.STDERR, "FATAL: connection refused"));
            return callback;
        });

        ExecResult result = manager.exec(CONTAINER, null, List.of("psql"), Duration.ofMillis(50));

        assertEquals(new ExecResult(-1, "partial", "FATAL: connection refused\nTimed out after 1s"), result);
    }

    @Test
    void execRoundsPositiveSubSecondTimeoutsUpToWholeSeconds() {
        assertEquals(0, ContainerLifecycleManager.timeoutSeconds(Duration.ZERO));
        assertEquals(0, ContainerLifecycleManager.timeoutSeconds(Duration.ofMillis(-50)));
        assertEquals(1, ContainerLifecycleManager.timeoutSeconds(Duration.ofMillis(1)));
        assertEquals(1, ContainerLifecycleManager.timeoutSeconds(Duration.ofMillis(50)));
        assertEquals(2, ContainerLifecycleManager.timeoutSeconds(Duration.ofMillis(1500)));
        assertEquals(5, ContainerLifecycleManager.timeoutSeconds(Duration.ofSeconds(5)));
        assertEquals(Integer.MAX_VALUE, ContainerLifecycleManager.timeoutSeconds(Duration.ofSeconds(Long.MAX_VALUE)));
    }

    @Test
    void execWaitsForCommandCompletingWithinPositiveSubSecondTimeout() {
        when(startCmd.exec(any())).thenAnswer(invocation -> {
            ResultCallback<Frame> callback = invocation.getArgument(0);
            CompletableFuture.delayedExecutor(50, TimeUnit.MILLISECONDS).execute(() -> {
                callback.onNext(frame(StreamType.STDOUT, "ok"));
                callback.onComplete();
            });
            return callback;
        });
        when(dockerClient.inspectExecCmd(EXEC_ID).exec().getExitCodeLong()).thenReturn(0L);

        ExecResult result = manager.exec(CONTAINER, List.of(), List.of("echo", "ok"), Duration.ofMillis(200));

        assertEquals(new ExecResult(0, "ok", ""), result);
    }

    @Test
    void execReturnsMinusOneAndPreservesInterruptFlagWhenInterrupted() {
        when(startCmd.exec(any())).thenAnswer(invocation -> invocation.getArgument(0));

        Thread.currentThread().interrupt();
        try {
            ExecResult result = manager.exec(CONTAINER, List.of(), List.of("sleep", "60"), Duration.ofSeconds(5));

            assertEquals(new ExecResult(-1, "", "interrupted while waiting for the command"), result);
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    private static Frame frame(StreamType stream, String text) {
        return new Frame(stream, text.getBytes(StandardCharsets.UTF_8));
    }
}
