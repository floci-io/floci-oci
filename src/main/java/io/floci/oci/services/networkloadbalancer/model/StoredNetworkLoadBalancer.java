package io.floci.oci.services.networkloadbalancer.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A network load balancer (NetworkLoadBalancer in oci-go-sdk/networkloadbalancer). Backend sets and listeners
 * are immutable, so a copy shares them.
 */
@RegisterForReflection
public class StoredNetworkLoadBalancer {

    private String id;
    private String tenancyId;
    private String region;
    private String compartmentId;
    private String displayName;
    private String lifecycleState;
    private String timeCreated;
    private String timeUpdated;
    private String nlbIpVersion;
    private boolean privateAddress;
    private boolean preserveSourceDestination;
    private boolean symmetricHashEnabled;
    private String subnetId;
    private String etag;
    private List<String> networkSecurityGroupIds = new ArrayList<>();
    private Map<String, StoredNlbListener> listeners = new LinkedHashMap<>();
    private Map<String, StoredNlbBackendSet> backendSets = new LinkedHashMap<>();
    private Map<String, String> freeformTags = new LinkedHashMap<>();
    private Map<String, Map<String, Object>> definedTags = new LinkedHashMap<>();
    private Map<String, Map<String, Object>> securityAttributes = new LinkedHashMap<>();

    public StoredNetworkLoadBalancer() {
    }

    public StoredNetworkLoadBalancer(StoredNetworkLoadBalancer other) {
        this.id = other.id;
        this.tenancyId = other.tenancyId;
        this.region = other.region;
        this.compartmentId = other.compartmentId;
        this.displayName = other.displayName;
        this.lifecycleState = other.lifecycleState;
        this.timeCreated = other.timeCreated;
        this.timeUpdated = other.timeUpdated;
        this.nlbIpVersion = other.nlbIpVersion;
        this.privateAddress = other.privateAddress;
        this.preserveSourceDestination = other.preserveSourceDestination;
        this.symmetricHashEnabled = other.symmetricHashEnabled;
        this.subnetId = other.subnetId;
        this.etag = other.etag;
        this.networkSecurityGroupIds = new ArrayList<>(other.networkSecurityGroupIds);
        this.listeners = new LinkedHashMap<>(other.listeners);
        this.backendSets = new LinkedHashMap<>(other.backendSets);
        this.freeformTags = new LinkedHashMap<>(other.freeformTags);
        this.definedTags = new LinkedHashMap<>(other.definedTags);
        this.securityAttributes = new LinkedHashMap<>(other.securityAttributes);
    }

    /**
     * The NetworkLoadBalancer shape, and the same one for a NetworkLoadBalancerSummary. Every address is the
     * loopback one floci-oci is reached at, as for a load balancer.
     */
    public Map<String, Object> toWire() {
        Map<String, Object> wire = new LinkedHashMap<>();
        wire.put("id", id);
        wire.put("compartmentId", compartmentId);
        wire.put("displayName", displayName);
        wire.put("lifecycleState", lifecycleState);
        wire.put("nlbIpVersion", nlbIpVersion);
        wire.put("timeCreated", timeCreated);
        if (timeUpdated != null) {
            wire.put("timeUpdated", timeUpdated);
        }
        List<Map<String, Object>> addresses = new ArrayList<>();
        if (!"IPV6".equals(nlbIpVersion)) {
            addresses.add(address("127.0.0.1", "IPV4"));
        }
        if (!"IPV4".equals(nlbIpVersion)) {
            addresses.add(address("::1", "IPV6"));
        }
        wire.put("ipAddresses", addresses);
        wire.put("isPrivate", privateAddress);
        wire.put("isPreserveSourceDestination", preserveSourceDestination);
        wire.put("isSymmetricHashEnabled", symmetricHashEnabled);
        wire.put("subnetId", subnetId);
        wire.put("networkSecurityGroupIds", networkSecurityGroupIds);
        Map<String, Object> listenersWire = new LinkedHashMap<>();
        listeners.forEach((name, listener) -> listenersWire.put(name, listener.toWire()));
        wire.put("listeners", listenersWire);
        Map<String, Object> backendSetsWire = new LinkedHashMap<>();
        backendSets.forEach((name, set) -> backendSetsWire.put(name, set.toWire()));
        wire.put("backendSets", backendSetsWire);
        wire.put("freeformTags", freeformTags);
        wire.put("definedTags", definedTags);
        wire.put("securityAttributes", securityAttributes);
        wire.put("systemTags", Map.of());
        return wire;
    }

    private Map<String, Object> address(String address, String version) {
        Map<String, Object> wire = new LinkedHashMap<>();
        wire.put("ipAddress", address);
        wire.put("isPublic", !privateAddress);
        wire.put("ipVersion", version);
        return wire;
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getTenancyId() {
        return tenancyId;
    }

    public void setTenancyId(String tenancyId) {
        this.tenancyId = tenancyId;
    }

    public String getRegion() {
        return region;
    }

    public void setRegion(String region) {
        this.region = region;
    }

    public String getCompartmentId() {
        return compartmentId;
    }

    public void setCompartmentId(String compartmentId) {
        this.compartmentId = compartmentId;
    }

    public String getDisplayName() {
        return displayName;
    }

    public void setDisplayName(String displayName) {
        this.displayName = displayName;
    }

    public String getLifecycleState() {
        return lifecycleState;
    }

    public void setLifecycleState(String lifecycleState) {
        this.lifecycleState = lifecycleState;
    }

    public String getTimeCreated() {
        return timeCreated;
    }

    public void setTimeCreated(String timeCreated) {
        this.timeCreated = timeCreated;
    }

    public String getTimeUpdated() {
        return timeUpdated;
    }

    public void setTimeUpdated(String timeUpdated) {
        this.timeUpdated = timeUpdated;
    }

    public String getNlbIpVersion() {
        return nlbIpVersion;
    }

    public void setNlbIpVersion(String nlbIpVersion) {
        this.nlbIpVersion = nlbIpVersion;
    }

    public boolean isPrivate() {
        return privateAddress;
    }

    public void setPrivate(boolean privateAddress) {
        this.privateAddress = privateAddress;
    }

    public boolean isPreserveSourceDestination() {
        return preserveSourceDestination;
    }

    public void setPreserveSourceDestination(boolean preserveSourceDestination) {
        this.preserveSourceDestination = preserveSourceDestination;
    }

    public boolean isSymmetricHashEnabled() {
        return symmetricHashEnabled;
    }

    public void setSymmetricHashEnabled(boolean symmetricHashEnabled) {
        this.symmetricHashEnabled = symmetricHashEnabled;
    }

    public String getSubnetId() {
        return subnetId;
    }

    public void setSubnetId(String subnetId) {
        this.subnetId = subnetId;
    }

    public String getEtag() {
        return etag;
    }

    public void setEtag(String etag) {
        this.etag = etag;
    }

    public List<String> getNetworkSecurityGroupIds() {
        return networkSecurityGroupIds;
    }

    public void setNetworkSecurityGroupIds(List<String> networkSecurityGroupIds) {
        this.networkSecurityGroupIds = networkSecurityGroupIds;
    }

    public Map<String, StoredNlbListener> getListeners() {
        return listeners;
    }

    public void setListeners(Map<String, StoredNlbListener> listeners) {
        this.listeners = listeners;
    }

    public Map<String, StoredNlbBackendSet> getBackendSets() {
        return backendSets;
    }

    public void setBackendSets(Map<String, StoredNlbBackendSet> backendSets) {
        this.backendSets = backendSets;
    }

    public Map<String, String> getFreeformTags() {
        return freeformTags;
    }

    public void setFreeformTags(Map<String, String> freeformTags) {
        this.freeformTags = freeformTags;
    }

    public Map<String, Map<String, Object>> getDefinedTags() {
        return definedTags;
    }

    public void setDefinedTags(Map<String, Map<String, Object>> definedTags) {
        this.definedTags = definedTags;
    }

    public Map<String, Map<String, Object>> getSecurityAttributes() {
        return securityAttributes;
    }

    public void setSecurityAttributes(Map<String, Map<String, Object>> securityAttributes) {
        this.securityAttributes = securityAttributes;
    }
}
