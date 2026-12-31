package io.floci.oci.services.loadbalancer;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.ListContainersCmd;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ContainerPort;
import io.floci.core.docker.CurrentContainerNetworkResolver;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.common.docker.PortAllocator;
import io.floci.oci.services.loadbalancer.model.StoredListener;
import io.floci.oci.services.loadbalancer.model.StoredLoadBalancer;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServerOptions;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Run in Docker, floci-oci publishes the listener range on its own container, and the Docker API
 * lists those ports as taken. A listener is served by floci-oci itself, so its own container's
 * published ports must not count against it.
 */
class LoadBalancerDataPlanePortTest {

    private static final int BASE = 19950;
    private static final int MAX = 19952;
    private static final Duration WAIT = Duration.ofSeconds(20);

    private static Container containerPublishing(String id, Integer... publicPorts) {
        ContainerPort[] ports = new ContainerPort[publicPorts.length];
        for (int i = 0; i < publicPorts.length; i++) {
            ports[i] = new ContainerPort().withPublicPort(publicPorts[i]);
        }
        Container container = mock(Container.class);
        when(container.getId()).thenReturn(id);
        when(container.getPorts()).thenReturn(ports);
        return container;
    }

    private static LoadBalancerDataPlane dataPlane(PortAllocator allocator, Optional<String> ownContainerId) {
        return dataPlane(null, allocator, ownContainerId);
    }

    private static LoadBalancerDataPlane dataPlane(Vertx vertx, PortAllocator allocator,
                                                   Optional<String> ownContainerId) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().loadbalancer().listenerBasePort()).thenReturn(BASE);
        when(config.services().loadbalancer().listenerMaxPort()).thenReturn(MAX);
        CurrentContainerNetworkResolver resolver = mock(CurrentContainerNetworkResolver.class);
        when(resolver.resolveContainerId()).thenReturn(ownContainerId);
        return new LoadBalancerDataPlane(vertx, config, allocator, null, resolver);
    }

    private static PortAllocator allocatorSeeing(List<Container> containers) {
        DockerClient dockerClient = mock(DockerClient.class);
        ListContainersCmd listCmd = mock(ListContainersCmd.class);
        when(dockerClient.listContainersCmd()).thenReturn(listCmd);
        when(listCmd.exec()).thenReturn(containers);
        return new PortAllocator(dockerClient);
    }

    @Test
    void claimPort_ignoresThePortsFlociOcisOwnContainerPublishes() {
        PortAllocator allocator = allocatorSeeing(List.of(
                containerPublishing("own-container", 19950, 19951, 19952),
                containerPublishing("sibling", 19951)));
        LoadBalancerDataPlane dataPlane = dataPlane(allocator, Optional.of("own-container"));
        try {
            assertEquals(19950, dataPlane.claimPort(null));
            assertEquals(19952, dataPlane.claimPort(19952), "a persisted port the own container publishes is reclaimed");
            OciException exhausted = assertThrows(OciException.class, () -> dataPlane.claimPort(19951),
                    "another container publishes 19951 and the rest of the range is reserved");
            assertEquals(400, exhausted.getHttpStatus());
            assertEquals("LimitExceeded", exhausted.getCode());
        } finally {
            allocator.release(19950);
            allocator.release(19952);
        }
    }

    @Test
    void claimPort_outsideAContainerCountsEveryPublishedPortAsTaken() {
        PortAllocator allocator = allocatorSeeing(List.of(containerPublishing("other", 19950, 19951, 19952)));
        LoadBalancerDataPlane dataPlane = dataPlane(allocator, Optional.empty());

        OciException exhausted = assertThrows(OciException.class, () -> dataPlane.claimPort(null));
        assertEquals("LimitExceeded", exhausted.getCode());
    }

    @Test
    void anUpdatedListenerWaitsForItsOwnPort() throws Exception {
        try (RestartedListener listener = new RestartedListener()) {
            listener.restartWhilePortIsHeld();
            Thread.sleep(300);
            assertEquals(listener.port, listener.hostPort(), "the listener does not move while the port may still come free");

            listener.held.get().close();

            await().atMost(WAIT).until(() -> accepts(listener.port));
            assertEquals(listener.port, listener.hostPort());
        }
    }

    @Test
    void anUpdatedListenerMovesWhenItsPortStaysTaken() throws Exception {
        try (RestartedListener listener = new RestartedListener()) {
            listener.restartWhilePortIsHeld();

            await().atMost(WAIT).until(() -> listener.hostPort() != listener.port && accepts(listener.hostPort()));
        }
    }

    private static boolean accepts(int port) {
        try (Socket ignored = new Socket(InetAddress.getLoopbackAddress(), port)) {
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** A served listener whose port something else takes between the close of its server and the next bind. */
    private static final class RestartedListener implements AutoCloseable {
        private final Vertx vertx = Vertx.vertx();
        private final AtomicBoolean hold = new AtomicBoolean();
        private final AtomicReference<ServerSocket> held = new AtomicReference<>();
        private final StoredLoadBalancer loadBalancer = new StoredLoadBalancer();
        private final StoredListener listener = new StoredListener();
        private final LoadBalancerDataPlane dataPlane;
        private final int port;

        private RestartedListener() {
            Vertx holding = mock(Vertx.class, delegatesTo(vertx));
            doAnswer(call -> {
                HttpServerOptions options = call.getArgument(0);
                if (hold.compareAndSet(true, false)) {
                    held.set(take(options.getPort()));
                }
                return vertx.createHttpServer(options);
            }).when(holding).createHttpServer(any(HttpServerOptions.class));
            dataPlane = dataPlane(holding, allocatorSeeing(List.of()), Optional.empty());
            listener.setName("http");
            listener.setProtocol("HTTP");
            listener.setPort(80);
            listener.setDefaultBackendSetName("web");
            loadBalancer.setId("lb");
            loadBalancer.setBackendSets(Map.of());
            loadBalancer.setListeners(Map.of("http", listener));
            dataPlane.publish(loadBalancer);
            port = hostPort();
            await().atMost(WAIT).until(() -> accepts(port));
        }

        /** The old server may let go of the port a moment after its close is reported. */
        private static ServerSocket take(int port) throws Exception {
            for (int attempt = 0; ; attempt++) {
                ServerSocket socket = new ServerSocket();
                try {
                    socket.bind(new InetSocketAddress("0.0.0.0", port));
                    return socket;
                } catch (BindException e) {
                    socket.close();
                    if (attempt == 100) {
                        throw e;
                    }
                    Thread.sleep(10);
                }
            }
        }

        private void restartWhilePortIsHeld() {
            hold.set(true);
            listener.setConnectionConfiguration(Map.of("idleTimeout", 30));
            dataPlane.publish(loadBalancer);
            await().atMost(WAIT).until(() -> held.get() != null);
        }

        private int hostPort() {
            return dataPlane.hostPort("lb", "http").orElseThrow();
        }

        @Override
        public void close() throws Exception {
            if (held.get() != null) {
                held.get().close();
            }
            dataPlane.clear();
            vertx.close().toCompletionStage().toCompletableFuture().get();
        }
    }
}
