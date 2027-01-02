package io.floci.oci.services.networkloadbalancer;

import io.floci.oci.services.networkloadbalancer.NetworkLoadBalancerListener.Route;
import io.floci.oci.services.networkloadbalancer.model.StoredNlbBackend;
import io.floci.oci.services.networkloadbalancer.model.StoredNlbBackendSet;
import io.floci.oci.services.networkloadbalancer.model.StoredNlbListener;
import org.junit.jupiter.api.Test;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;

class NetworkLoadBalancerListenerTest {

    private static Route route(boolean firstIsOffline) {
        List<Map<String, Object>> backends = List.of(
                Map.of("name", "first", "ipAddress", "127.0.0.1", "port", 1, "isOffline", firstIsOffline),
                Map.of("name", "second", "ipAddress", "127.0.0.1", "port", 2));
        StoredNlbBackendSet set = NetworkLoadBalancerRequests.backendSet("set", Map.of("policy", "FIVE_TUPLE",
                "healthChecker", Map.of("protocol", "TCP"), "backends", backends), null);
        StoredNlbListener listener = NetworkLoadBalancerRequests.listener("udp",
                Map.of("defaultBackendSetName", "set", "protocol", "UDP", "port", 53), null);
        return new Route("nlb", listener, set);
    }

    /** The update comes after the datagram's backend is chosen and before its session is there to be closed. */
    @Test
    void aBackendThatGoesOfflineWhileItIsChosenGetsNoDatagram() throws Exception {
        AtomicReference<NetworkLoadBalancerListener> running = new AtomicReference<>();
        InetAddress loopback = InetAddress.getLoopbackAddress();
        try (DatagramSocket backend = new DatagramSocket(0, loopback);
             DatagramSocket client = new DatagramSocket(0, loopback)) {
            backend.setSoTimeout(5000);
            NetworkLoadBalancerListener.Backends backends = new NetworkLoadBalancerListener.Backends() {
                @Override
                public Optional<StoredNlbBackend> choose(Route route, NetworkLoadBalancerFlow flow) {
                    StoredNlbBackend first = route.backendSet().backends().get("first");
                    if (first.offline()) {
                        return Optional.of(route.backendSet().backends().get("second"));
                    }
                    running.get().update(route(true));
                    return Optional.of(first);
                }

                @Override
                public InetSocketAddress address(Route route, StoredNlbBackend chosen) {
                    return new InetSocketAddress(loopback, backend.getLocalPort());
                }
            };
            int port;
            try (DatagramSocket free = new DatagramSocket(0)) {
                port = free.getLocalPort();
            }
            try (NetworkLoadBalancerListener listener = new NetworkLoadBalancerListener(port, route(false), backends)) {
                running.set(listener);

                client.send(new DatagramPacket(new byte[] {1}, 1, loopback, port));
                client.send(new DatagramPacket(new byte[] {2}, 1, loopback, port));

                DatagramPacket received = new DatagramPacket(new byte[16], 16);
                backend.receive(received);
                assertEquals(2, received.getData()[0], "the first datagram is lost, not sent to an offline backend");
            }
        }
    }
}
