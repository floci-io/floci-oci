package io.floci.oci.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.ListContainersCmd;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ContainerPort;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A port another container publishes on the Docker host is free as far as this process's own
 * socket probe can tell when floci-oci runs in a container, so only the Docker API can rule it
 * out. Two floci-oci instances on one host collided this way on the first port of every range.
 */
class PortAllocatorDockerAwareTest {

    private static DockerClient dockerPublishing(Integer... publicPorts) {
        DockerClient dockerClient = mock(DockerClient.class);
        ListContainersCmd listCmd = mock(ListContainersCmd.class);
        when(dockerClient.listContainersCmd()).thenReturn(listCmd);
        ContainerPort[] ports = new ContainerPort[publicPorts.length];
        for (int i = 0; i < publicPorts.length; i++) {
            ports[i] = new ContainerPort().withPublicPort(publicPorts[i]);
        }
        Container sibling = mock(Container.class);
        when(sibling.getPorts()).thenReturn(ports);
        when(listCmd.exec()).thenReturn(List.of(sibling));
        return dockerClient;
    }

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

    @Test
    void allocateForOwnListener_toleratesThePortsFlociOcisOwnContainerPublishes() {
        DockerClient dockerClient = mock(DockerClient.class);
        ListContainersCmd listCmd = mock(ListContainersCmd.class);
        when(dockerClient.listContainersCmd()).thenReturn(listCmd);
        List<Container> containers = List.of(
                containerPublishing("own-container", 19930, 19931, 19932),
                containerPublishing("sibling", 19931));
        when(listCmd.exec()).thenReturn(containers);
        PortAllocator allocator = new PortAllocator(dockerClient);

        assertThrows(RuntimeException.class, () -> allocator.allocate(19930, 19932),
                "without the own id every port of the range counts as taken");
        int allocated = allocator.allocate(19930, 19932, "own-container");
        assertEquals(19930, allocated);
        assertFalse(allocator.reclaim(19931, "own-container"), "another container still publishes 19931");
        assertTrue(allocator.reclaim(19932, "own-container"));
        assertFalse(allocator.reclaim(19932, "own-container"), "now reserved by this process");
        allocator.release(allocated);
        allocator.release(19932);
    }

    @Test
    void allocateSkipsAPortAnotherContainerPublishes() {
        PortAllocator allocator = new PortAllocator(dockerPublishing(19900));

        int allocated = allocator.allocate(19900, 19999);

        assertNotEquals(19900, allocated);
        allocator.release(allocated);
    }

    @Test
    void allocateAsksDockerOncePerAllocation() {
        DockerClient dockerClient = dockerPublishing(19900, 19901, 19902);
        PortAllocator allocator = new PortAllocator(dockerClient);

        int allocated = allocator.allocate(19900, 19999);

        assertEquals(19903, allocated, "the first port neither published nor bound");
        verify(dockerClient, times(1)).listContainersCmd();
        allocator.release(allocated);
    }

    @Test
    void reclaimRefusesAPortAnotherContainerPublishes() {
        PortAllocator allocator = new PortAllocator(dockerPublishing(19910));

        assertFalse(allocator.reclaim(19910));
    }

    @Test
    void reclaimRefusesAPortThisProcessAlreadyReserved() {
        PortAllocator allocator = new PortAllocator(dockerPublishing());
        int allocated = allocator.allocate(19920, 19999);

        assertFalse(allocator.reclaim(allocated));
        allocator.release(allocated);
    }

    @Test
    void reclaimReservesAFreePortSoAllocateSkipsIt() {
        PortAllocator allocator = new PortAllocator(dockerPublishing());

        assertTrue(allocator.reclaim(19930));
        assertEquals(19931, allocator.allocate(19930, 19999));
        allocator.release(19930);
        allocator.release(19931);
    }

    @Test
    void aDockerErrorDoesNotBlockAllocation() {
        DockerClient dockerClient = mock(DockerClient.class);
        when(dockerClient.listContainersCmd()).thenThrow(new RuntimeException("docker daemon unreachable"));
        PortAllocator allocator = new PortAllocator(dockerClient);

        int allocated = allocator.allocate(19900, 19999);

        assertEquals(19900, allocated);
        allocator.release(allocated);
    }

    @Test
    void withoutDockerOnlyTheLocalProbeCounts() {
        PortAllocator allocator = new PortAllocator();

        int allocated = allocator.allocate(19900, 19999);

        assertEquals(19900, allocated);
        allocator.release(allocated);
    }
}
