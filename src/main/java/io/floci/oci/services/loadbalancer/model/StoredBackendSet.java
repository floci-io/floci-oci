package io.floci.oci.services.loadbalancer.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A backend set (BackendSet in oci-go-sdk/loadbalancer). The health checker and the session
 * persistence configurations are kept in their wire shape; backends are keyed by name.
 */
@RegisterForReflection
public class StoredBackendSet {

    private String name;
    private String policy;
    private Map<String, StoredBackend> backends = new LinkedHashMap<>();
    private Map<String, Object> healthChecker;
    private Integer backendMaxConnections;
    private Map<String, Object> sessionPersistenceConfiguration;
    private Map<String, Object> lbCookieSessionPersistenceConfiguration;

    public StoredBackendSet() {
    }

    public StoredBackendSet(StoredBackendSet other) {
        this.name = other.name;
        this.policy = other.policy;
        other.backends.forEach((key, backend) -> this.backends.put(key, new StoredBackend(backend)));
        this.healthChecker = copy(other.healthChecker);
        this.backendMaxConnections = other.backendMaxConnections;
        this.sessionPersistenceConfiguration = copy(other.sessionPersistenceConfiguration);
        this.lbCookieSessionPersistenceConfiguration = copy(other.lbCookieSessionPersistenceConfiguration);
    }

    private static Map<String, Object> copy(Map<String, Object> map) {
        return map == null ? null : new LinkedHashMap<>(map);
    }

    public List<Map<String, Object>> backendsWire() {
        List<Map<String, Object>> wire = new ArrayList<>();
        for (StoredBackend backend : backends.values()) {
            wire.add(backend.toWire());
        }
        return wire;
    }

    public Map<String, Object> toWire() {
        Map<String, Object> wire = new LinkedHashMap<>();
        wire.put("name", name);
        wire.put("policy", policy);
        wire.put("backends", backendsWire());
        wire.put("healthChecker", healthChecker);
        if (backendMaxConnections != null) {
            wire.put("backendMaxConnections", backendMaxConnections);
        }
        if (sessionPersistenceConfiguration != null) {
            wire.put("sessionPersistenceConfiguration", sessionPersistenceConfiguration);
        }
        if (lbCookieSessionPersistenceConfiguration != null) {
            wire.put("lbCookieSessionPersistenceConfiguration", lbCookieSessionPersistenceConfiguration);
        }
        return wire;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getPolicy() {
        return policy;
    }

    public void setPolicy(String policy) {
        this.policy = policy;
    }

    public Map<String, StoredBackend> getBackends() {
        return backends;
    }

    public void setBackends(Map<String, StoredBackend> backends) {
        this.backends = backends;
    }

    public Map<String, Object> getHealthChecker() {
        return healthChecker;
    }

    public void setHealthChecker(Map<String, Object> healthChecker) {
        this.healthChecker = healthChecker;
    }

    public Integer getBackendMaxConnections() {
        return backendMaxConnections;
    }

    public void setBackendMaxConnections(Integer backendMaxConnections) {
        this.backendMaxConnections = backendMaxConnections;
    }

    public Map<String, Object> getSessionPersistenceConfiguration() {
        return sessionPersistenceConfiguration;
    }

    public void setSessionPersistenceConfiguration(Map<String, Object> sessionPersistenceConfiguration) {
        this.sessionPersistenceConfiguration = sessionPersistenceConfiguration;
    }

    public Map<String, Object> getLbCookieSessionPersistenceConfiguration() {
        return lbCookieSessionPersistenceConfiguration;
    }

    public void setLbCookieSessionPersistenceConfiguration(Map<String, Object> lbCookieSessionPersistenceConfiguration) {
        this.lbCookieSessionPersistenceConfiguration = lbCookieSessionPersistenceConfiguration;
    }
}
