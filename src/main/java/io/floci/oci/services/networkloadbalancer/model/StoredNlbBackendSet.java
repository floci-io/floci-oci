package io.floci.oci.services.networkloadbalancer.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.LinkedHashMap;
import java.util.Map;

/** A backend set with its backends by name, in the order they were added (BackendSet in oci-go-sdk/networkloadbalancer). */
@RegisterForReflection
public record StoredNlbBackendSet(String name, String policy, StoredNlbHealthChecker healthChecker,
                                  boolean preserveSource, boolean failOpen, boolean instantFailover,
                                  boolean instantFailoverTcpReset, boolean activeBackendPreferred, String ipVersion,
                                  Map<String, StoredNlbBackend> backends) {

    public StoredNlbBackendSet withBackends(Map<String, StoredNlbBackend> changed) {
        return new StoredNlbBackendSet(name, policy, healthChecker, preserveSource, failOpen, instantFailover,
                instantFailoverTcpReset, activeBackendPreferred, ipVersion, changed);
    }

    public StoredNlbBackendSet withHealthChecker(StoredNlbHealthChecker changed) {
        return new StoredNlbBackendSet(name, policy, changed, preserveSource, failOpen, instantFailover,
                instantFailoverTcpReset, activeBackendPreferred, ipVersion, backends);
    }

    public Map<String, Object> toWire() {
        Map<String, Object> wire = new LinkedHashMap<>();
        wire.put("name", name);
        wire.put("policy", policy);
        wire.put("healthChecker", healthChecker.toWire());
        wire.put("isPreserveSource", preserveSource);
        wire.put("isFailOpen", failOpen);
        wire.put("isInstantFailoverEnabled", instantFailover);
        wire.put("isInstantFailoverTcpResetEnabled", instantFailoverTcpReset);
        wire.put("areOperationallyActiveBackendsPreferred", activeBackendPreferred);
        wire.put("ipVersion", ipVersion);
        wire.put("backends", backends.values().stream().map(StoredNlbBackend::toWire).toList());
        return wire;
    }
}
