package io.floci.oci.services.loadbalancer.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.LinkedHashMap;
import java.util.Map;

/** A backend server of a backend set, named {@code ipAddress:port} (Backend in oci-go-sdk/loadbalancer). */
@RegisterForReflection
public class StoredBackend {

    private String ipAddress;
    private int port;
    private int weight = 1;
    private boolean drain;
    private boolean backup;
    private boolean offline;
    private Integer maxConnections;

    public StoredBackend() {
    }

    public StoredBackend(StoredBackend other) {
        this.ipAddress = other.ipAddress;
        this.port = other.port;
        this.weight = other.weight;
        this.drain = other.drain;
        this.backup = other.backup;
        this.offline = other.offline;
        this.maxConnections = other.maxConnections;
    }

    public static String name(String ipAddress, int port) {
        return ipAddress + ":" + port;
    }

    public String name() {
        return name(ipAddress, port);
    }

    public Map<String, Object> toWire() {
        Map<String, Object> wire = new LinkedHashMap<>();
        wire.put("name", name());
        wire.put("ipAddress", ipAddress);
        wire.put("port", port);
        wire.put("weight", weight);
        if (maxConnections != null) {
            wire.put("maxConnections", maxConnections);
        }
        wire.put("drain", drain);
        wire.put("backup", backup);
        wire.put("offline", offline);
        return wire;
    }

    public String getIpAddress() {
        return ipAddress;
    }

    public void setIpAddress(String ipAddress) {
        this.ipAddress = ipAddress;
    }

    public int getPort() {
        return port;
    }

    public void setPort(int port) {
        this.port = port;
    }

    public int getWeight() {
        return weight;
    }

    public void setWeight(int weight) {
        this.weight = weight;
    }

    public boolean isDrain() {
        return drain;
    }

    public void setDrain(boolean drain) {
        this.drain = drain;
    }

    public boolean isBackup() {
        return backup;
    }

    public void setBackup(boolean backup) {
        this.backup = backup;
    }

    public boolean isOffline() {
        return offline;
    }

    public void setOffline(boolean offline) {
        this.offline = offline;
    }

    public Integer getMaxConnections() {
        return maxConnections;
    }

    public void setMaxConnections(Integer maxConnections) {
        this.maxConnections = maxConnections;
    }
}
