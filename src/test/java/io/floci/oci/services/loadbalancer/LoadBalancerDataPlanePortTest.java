package io.floci.oci.services.loadbalancer;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.ListContainersCmd;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ContainerPort;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.common.docker.CurrentContainerNetworkResolver;
import io.floci.oci.core.common.docker.PortAllocator;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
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
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().loadbalancer().listenerBasePort()).thenReturn(BASE);
        when(config.services().loadbalancer().listenerMaxPort()).thenReturn(MAX);
        CurrentContainerNetworkResolver resolver = mock(CurrentContainerNetworkResolver.class);
        when(resolver.resolveContainerId()).thenReturn(ownContainerId);
        return new LoadBalancerDataPlane(null, config, allocator, null, resolver);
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
}
