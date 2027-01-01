package io.floci.oci.services.loadbalancer.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** A listener (Listener in oci-go-sdk/loadbalancer). There is no GetListener: it is read from its load balancer. */
@RegisterForReflection
public class StoredListener {

    private String name;
    private String defaultBackendSetName;
    private int port;
    private String protocol;
    private Map<String, Object> connectionConfiguration;
    private Map<String, Object> sslConfiguration;
    private List<String> ruleSetNames = new ArrayList<>();
    private String pathRouteSetName;
    private String routingPolicyName;
    /** The host port the data plane serves this listener on. Not part of the wire shape. */
    private Integer hostPort;

    public StoredListener() {
    }

    public StoredListener(StoredListener other) {
        this.name = other.name;
        this.defaultBackendSetName = other.defaultBackendSetName;
        this.port = other.port;
        this.protocol = other.protocol;
        this.connectionConfiguration = other.connectionConfiguration == null ? null
                : new LinkedHashMap<>(other.connectionConfiguration);
        this.sslConfiguration = other.sslConfiguration == null ? null : new LinkedHashMap<>(other.sslConfiguration);
        this.ruleSetNames = new ArrayList<>(other.ruleSetNames);
        this.pathRouteSetName = other.pathRouteSetName;
        this.routingPolicyName = other.routingPolicyName;
        this.hostPort = other.hostPort;
    }

    public Map<String, Object> toWire() {
        Map<String, Object> wire = new LinkedHashMap<>();
        wire.put("name", name);
        wire.put("defaultBackendSetName", defaultBackendSetName);
        wire.put("port", port);
        wire.put("protocol", protocol);
        wire.put("hostnameNames", List.of());
        wire.put("ruleSetNames", ruleSetNames);
        if (connectionConfiguration != null) {
            wire.put("connectionConfiguration", connectionConfiguration);
        }
        if (sslConfiguration != null) {
            wire.put("sslConfiguration", sslConfiguration);
        }
        if (pathRouteSetName != null) {
            wire.put("pathRouteSetName", pathRouteSetName);
        }
        if (routingPolicyName != null) {
            wire.put("routingPolicyName", routingPolicyName);
        }
        return wire;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getDefaultBackendSetName() {
        return defaultBackendSetName;
    }

    public void setDefaultBackendSetName(String defaultBackendSetName) {
        this.defaultBackendSetName = defaultBackendSetName;
    }

    public int getPort() {
        return port;
    }

    public void setPort(int port) {
        this.port = port;
    }

    public String getProtocol() {
        return protocol;
    }

    public void setProtocol(String protocol) {
        this.protocol = protocol;
    }

    public Map<String, Object> getConnectionConfiguration() {
        return connectionConfiguration;
    }

    public void setConnectionConfiguration(Map<String, Object> connectionConfiguration) {
        this.connectionConfiguration = connectionConfiguration;
    }

    public Map<String, Object> getSslConfiguration() {
        return sslConfiguration;
    }

    public void setSslConfiguration(Map<String, Object> sslConfiguration) {
        this.sslConfiguration = sslConfiguration;
    }

    public List<String> getRuleSetNames() {
        return ruleSetNames;
    }

    public void setRuleSetNames(List<String> ruleSetNames) {
        this.ruleSetNames = ruleSetNames;
    }

    public String getPathRouteSetName() {
        return pathRouteSetName;
    }

    public void setPathRouteSetName(String pathRouteSetName) {
        this.pathRouteSetName = pathRouteSetName;
    }

    public String getRoutingPolicyName() {
        return routingPolicyName;
    }

    public void setRoutingPolicyName(String routingPolicyName) {
        this.routingPolicyName = routingPolicyName;
    }

    public Integer getHostPort() {
        return hostPort;
    }

    public void setHostPort(Integer hostPort) {
        this.hostPort = hostPort;
    }
}
