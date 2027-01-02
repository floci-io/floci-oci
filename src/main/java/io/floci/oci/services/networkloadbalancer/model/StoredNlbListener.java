package io.floci.oci.services.networkloadbalancer.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A listener (Listener in oci-go-sdk/networkloadbalancer). The idle timeouts are in seconds, and only those of
 * the protocols it takes are set. {@code hostPort} is where the data plane serves it: null when it carries no
 * traffic, and not part of the wire shape.
 */
@RegisterForReflection
public record StoredNlbListener(String name, String defaultBackendSetName, int port, String protocol,
                                String ipVersion, boolean ppv2, Integer tcpIdleTimeout, Integer udpIdleTimeout,
                                Integer l3IpIdleTimeout, Integer hostPort) {

    public StoredNlbListener withHostPort(Integer changed) {
        return new StoredNlbListener(name, defaultBackendSetName, port, protocol, ipVersion, ppv2, tcpIdleTimeout,
                udpIdleTimeout, l3IpIdleTimeout, changed);
    }

    public boolean takesTcp() {
        return !"UDP".equals(protocol);
    }

    public boolean takesUdp() {
        return !"TCP".equals(protocol);
    }

    /**
     * Whether floci-oci can forward its traffic: a listener for any port, or for IP packets, needs the network
     * interface a real network load balancer has.
     */
    public boolean served() {
        return port > 0 && !"ANY".equals(protocol) && !"L3IP".equals(protocol);
    }

    public Map<String, Object> toWire() {
        Map<String, Object> wire = new LinkedHashMap<>();
        wire.put("name", name);
        wire.put("defaultBackendSetName", defaultBackendSetName);
        wire.put("port", port);
        wire.put("protocol", protocol);
        wire.put("ipVersion", ipVersion);
        wire.put("isPpv2Enabled", ppv2);
        if (tcpIdleTimeout != null) {
            wire.put("tcpIdleTimeout", tcpIdleTimeout);
        }
        if (udpIdleTimeout != null) {
            wire.put("udpIdleTimeout", udpIdleTimeout);
        }
        if (l3IpIdleTimeout != null) {
            wire.put("l3IpIdleTimeout", l3IpIdleTimeout);
        }
        return wire;
    }
}
