package io.floci.oci.services.loadbalancer.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A load balancer (LoadBalancer in oci-go-sdk/loadbalancer). Backend sets, listeners and certificates are kept
 * embedded and name-keyed, as the wire shape carries them. The fields after {@code etag} are
 * emulator internals and never reach the wire: controllers serialize through {@link #toWire()}.
 */
@RegisterForReflection
public class StoredLoadBalancer {

    private String id;
    private String compartmentId;
    private String displayName;
    private String lifecycleState;
    private String timeCreated;
    private String shapeName;
    private Map<String, Object> shapeDetails;
    private boolean isPrivate;
    private boolean deleteProtectionEnabled;
    private boolean requestIdEnabled;
    private String requestIdHeader;
    private String ipMode;
    private List<String> ipAddresses = new ArrayList<>();
    private List<String> subnetIds = new ArrayList<>();
    private List<String> networkSecurityGroupIds = new ArrayList<>();
    private Map<String, StoredBackendSet> backendSets = new LinkedHashMap<>();
    private Map<String, StoredListener> listeners = new LinkedHashMap<>();
    private Map<String, StoredCertificate> certificates = new LinkedHashMap<>();
    /** The rules of each rule set by its name, in their wire shape. They are replaced and never changed. */
    private Map<String, List<Map<String, Object>>> ruleSets = new LinkedHashMap<>();
    /** The routes of each path route set by its name, in their wire shape. They are replaced and never changed. */
    private Map<String, List<Map<String, Object>>> pathRouteSets = new LinkedHashMap<>();
    /** Each routing policy by its name, in its wire shape. They are replaced and never changed. */
    private Map<String, Map<String, Object>> routingPolicies = new LinkedHashMap<>();
    private Map<String, String> freeformTags = new LinkedHashMap<>();
    private Map<String, Map<String, Object>> definedTags = new LinkedHashMap<>();
    private Map<String, Map<String, Object>> securityAttributes = new LinkedHashMap<>();
    private String etag;

    private String tenancyId;
    private String region;

    public StoredLoadBalancer() {
    }

    /** A deep copy, so a change is built aside and only stored once every check has passed. */
    public StoredLoadBalancer(StoredLoadBalancer other) {
        this.id = other.id;
        this.compartmentId = other.compartmentId;
        this.displayName = other.displayName;
        this.lifecycleState = other.lifecycleState;
        this.timeCreated = other.timeCreated;
        this.shapeName = other.shapeName;
        this.shapeDetails = other.shapeDetails == null ? null : new LinkedHashMap<>(other.shapeDetails);
        this.isPrivate = other.isPrivate;
        this.deleteProtectionEnabled = other.deleteProtectionEnabled;
        this.requestIdEnabled = other.requestIdEnabled;
        this.requestIdHeader = other.requestIdHeader;
        this.ipMode = other.ipMode;
        this.ipAddresses = new ArrayList<>(other.ipAddresses);
        this.subnetIds = new ArrayList<>(other.subnetIds);
        this.networkSecurityGroupIds = new ArrayList<>(other.networkSecurityGroupIds);
        other.backendSets.forEach((key, set) -> this.backendSets.put(key, new StoredBackendSet(set)));
        other.listeners.forEach((key, listener) -> this.listeners.put(key, new StoredListener(listener)));
        other.certificates.forEach((key, certificate) ->
                this.certificates.put(key, new StoredCertificate(certificate)));
        this.ruleSets = new LinkedHashMap<>(other.ruleSets);
        this.pathRouteSets = new LinkedHashMap<>(other.pathRouteSets);
        this.routingPolicies = new LinkedHashMap<>(other.routingPolicies);
        this.freeformTags = new LinkedHashMap<>(other.freeformTags);
        this.definedTags = new LinkedHashMap<>(other.definedTags);
        this.securityAttributes = new LinkedHashMap<>(other.securityAttributes);
        this.etag = other.etag;
        this.tenancyId = other.tenancyId;
        this.region = other.region;
    }

    public Map<String, Object> toWire() {
        Map<String, Object> wire = new LinkedHashMap<>();
        wire.put("id", id);
        wire.put("compartmentId", compartmentId);
        wire.put("displayName", displayName);
        wire.put("lifecycleState", lifecycleState);
        wire.put("timeCreated", timeCreated);
        List<Map<String, Object>> addresses = new ArrayList<>();
        for (String address : ipAddresses) {
            Map<String, Object> ip = new LinkedHashMap<>();
            ip.put("ipAddress", address);
            ip.put("isPublic", !isPrivate);
            addresses.add(ip);
        }
        wire.put("ipAddresses", addresses);
        wire.put("shapeName", shapeName);
        if (shapeDetails != null) {
            wire.put("shapeDetails", shapeDetails);
        }
        wire.put("isPrivate", isPrivate);
        wire.put("isDeleteProtectionEnabled", deleteProtectionEnabled);
        wire.put("isRequestIdEnabled", requestIdEnabled);
        if (requestIdEnabled) {
            wire.put("requestIdHeader", requestIdHeader);
        }
        wire.put("ipMode", ipMode);
        wire.put("subnetIds", subnetIds);
        wire.put("networkSecurityGroupIds", networkSecurityGroupIds);
        Map<String, Object> listenerWire = new LinkedHashMap<>();
        listeners.forEach((key, listener) -> listenerWire.put(key, listener.toWire()));
        wire.put("listeners", listenerWire);
        wire.put("hostnames", Map.of());
        wire.put("sslCipherSuites", Map.of());
        Map<String, Object> certificateWire = new LinkedHashMap<>();
        certificates.forEach((key, certificate) -> certificateWire.put(key, certificate.toWire()));
        wire.put("certificates", certificateWire);
        Map<String, Object> backendSetWire = new LinkedHashMap<>();
        backendSets.forEach((key, set) -> backendSetWire.put(key, set.toWire()));
        wire.put("backendSets", backendSetWire);
        Map<String, Object> pathRouteSetWire = new LinkedHashMap<>();
        pathRouteSets.forEach((name, routes) -> pathRouteSetWire.put(name, pathRouteSetWire(name, routes)));
        wire.put("pathRouteSets", pathRouteSetWire);
        wire.put("freeformTags", freeformTags);
        wire.put("definedTags", definedTags);
        wire.put("securityAttributes", securityAttributes);
        wire.put("systemTags", Map.of());
        Map<String, Object> ruleSetWire = new LinkedHashMap<>();
        ruleSets.forEach((name, items) -> ruleSetWire.put(name, ruleSetWire(name, items)));
        wire.put("ruleSets", ruleSetWire);
        wire.put("routingPolicies", new LinkedHashMap<>(routingPolicies));
        return wire;
    }

    /** A RuleSet of oci-go-sdk/loadbalancer. */
    public static Map<String, Object> ruleSetWire(String name, List<Map<String, Object>> items) {
        Map<String, Object> wire = new LinkedHashMap<>();
        wire.put("name", name);
        wire.put("items", items);
        return wire;
    }

    /** A PathRouteSet of oci-go-sdk/loadbalancer. */
    public static Map<String, Object> pathRouteSetWire(String name, List<Map<String, Object>> pathRoutes) {
        Map<String, Object> wire = new LinkedHashMap<>();
        wire.put("name", name);
        wire.put("pathRoutes", pathRoutes);
        return wire;
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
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

    public String getShapeName() {
        return shapeName;
    }

    public void setShapeName(String shapeName) {
        this.shapeName = shapeName;
    }

    public Map<String, Object> getShapeDetails() {
        return shapeDetails;
    }

    public void setShapeDetails(Map<String, Object> shapeDetails) {
        this.shapeDetails = shapeDetails;
    }

    public boolean isPrivate() {
        return isPrivate;
    }

    public void setPrivate(boolean isPrivate) {
        this.isPrivate = isPrivate;
    }

    public boolean isDeleteProtectionEnabled() {
        return deleteProtectionEnabled;
    }

    public void setDeleteProtectionEnabled(boolean deleteProtectionEnabled) {
        this.deleteProtectionEnabled = deleteProtectionEnabled;
    }

    public boolean isRequestIdEnabled() {
        return requestIdEnabled;
    }

    public void setRequestIdEnabled(boolean requestIdEnabled) {
        this.requestIdEnabled = requestIdEnabled;
    }

    public String getRequestIdHeader() {
        return requestIdHeader;
    }

    public void setRequestIdHeader(String requestIdHeader) {
        this.requestIdHeader = requestIdHeader;
    }

    public String getIpMode() {
        return ipMode;
    }

    public void setIpMode(String ipMode) {
        this.ipMode = ipMode;
    }

    public List<String> getIpAddresses() {
        return ipAddresses;
    }

    public void setIpAddresses(List<String> ipAddresses) {
        this.ipAddresses = ipAddresses;
    }

    public List<String> getSubnetIds() {
        return subnetIds;
    }

    public void setSubnetIds(List<String> subnetIds) {
        this.subnetIds = subnetIds;
    }

    public List<String> getNetworkSecurityGroupIds() {
        return networkSecurityGroupIds;
    }

    public void setNetworkSecurityGroupIds(List<String> networkSecurityGroupIds) {
        this.networkSecurityGroupIds = networkSecurityGroupIds;
    }

    public Map<String, StoredBackendSet> getBackendSets() {
        return backendSets;
    }

    public void setBackendSets(Map<String, StoredBackendSet> backendSets) {
        this.backendSets = backendSets;
    }

    public Map<String, StoredListener> getListeners() {
        return listeners;
    }

    public void setListeners(Map<String, StoredListener> listeners) {
        this.listeners = listeners;
    }

    public Map<String, StoredCertificate> getCertificates() {
        return certificates;
    }

    public void setCertificates(Map<String, StoredCertificate> certificates) {
        this.certificates = certificates;
    }

    public Map<String, List<Map<String, Object>>> getRuleSets() {
        return ruleSets;
    }

    public void setRuleSets(Map<String, List<Map<String, Object>>> ruleSets) {
        this.ruleSets = ruleSets;
    }

    public Map<String, List<Map<String, Object>>> getPathRouteSets() {
        return pathRouteSets;
    }

    public void setPathRouteSets(Map<String, List<Map<String, Object>>> pathRouteSets) {
        this.pathRouteSets = pathRouteSets;
    }

    public Map<String, Map<String, Object>> getRoutingPolicies() {
        return routingPolicies;
    }

    public void setRoutingPolicies(Map<String, Map<String, Object>> routingPolicies) {
        this.routingPolicies = routingPolicies;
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

    public String getEtag() {
        return etag;
    }

    public void setEtag(String etag) {
        this.etag = etag;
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
}
