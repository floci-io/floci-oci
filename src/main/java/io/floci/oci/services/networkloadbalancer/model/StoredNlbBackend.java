package io.floci.oci.services.networkloadbalancer.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A backend of a backend set (Backend in oci-go-sdk/networkloadbalancer). It is reached at the workload behind
 * {@code targetId}, the OCID of an instance or a private IP, or at {@code ipAddress}; one of them is set.
 */
@RegisterForReflection
public record StoredNlbBackend(String name, String ipAddress, String targetId, int port, int weight, boolean drain,
                               boolean backup, boolean offline) {

    public Map<String, Object> toWire() {
        Map<String, Object> wire = new LinkedHashMap<>();
        wire.put("name", name);
        if (ipAddress != null) {
            wire.put("ipAddress", ipAddress);
        }
        if (targetId != null) {
            wire.put("targetId", targetId);
        }
        wire.put("port", port);
        wire.put("weight", weight);
        wire.put("isDrain", drain);
        wire.put("isBackup", backup);
        wire.put("isOffline", offline);
        return wire;
    }
}
