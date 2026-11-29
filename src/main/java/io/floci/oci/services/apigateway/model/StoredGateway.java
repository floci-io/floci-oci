package io.floci.oci.services.apigateway.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * An API gateway (oci-go-sdk/apigateway Gateway). {@code settings} holds the optional wire fields
 * floci-oci stores and returns as sent ({@code certificateId}, {@code responseCacheDetails},
 * {@code caBundles}, {@code ipMode} and the address configurations). {@code label}, the first label
 * of {@code hostname}, {@code tenancyId} and {@code region} are emulator internals the data plane
 * routes on; they never reach the wire on their own.
 */
@RegisterForReflection
public class StoredGateway {

    private String id;
    private String compartmentId;
    private String endpointType;
    private String displayName;
    private String subnetId;
    private List<String> networkSecurityGroupIds = new ArrayList<>();
    private String timeCreated;
    private String timeUpdated;
    private String lifecycleState;
    private String hostname;
    private String label;
    private Map<String, Object> settings = new LinkedHashMap<>();
    private List<Map<String, Object>> locks = new ArrayList<>();
    private Map<String, String> freeformTags = new LinkedHashMap<>();
    private Map<String, Map<String, Object>> definedTags = new LinkedHashMap<>();
    private String etag;
    private String tenancyId;
    private String region;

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

    public String getEndpointType() {
        return endpointType;
    }

    public void setEndpointType(String endpointType) {
        this.endpointType = endpointType;
    }

    public String getDisplayName() {
        return displayName;
    }

    public void setDisplayName(String displayName) {
        this.displayName = displayName;
    }

    public String getSubnetId() {
        return subnetId;
    }

    public void setSubnetId(String subnetId) {
        this.subnetId = subnetId;
    }

    public List<String> getNetworkSecurityGroupIds() {
        return networkSecurityGroupIds;
    }

    public void setNetworkSecurityGroupIds(List<String> networkSecurityGroupIds) {
        this.networkSecurityGroupIds = networkSecurityGroupIds;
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

    public String getLifecycleState() {
        return lifecycleState;
    }

    public void setLifecycleState(String lifecycleState) {
        this.lifecycleState = lifecycleState;
    }

    public String getHostname() {
        return hostname;
    }

    public void setHostname(String hostname) {
        this.hostname = hostname;
    }

    public String getLabel() {
        return label;
    }

    public void setLabel(String label) {
        this.label = label;
    }

    public Map<String, Object> getSettings() {
        return settings;
    }

    public void setSettings(Map<String, Object> settings) {
        this.settings = settings;
    }

    public List<Map<String, Object>> getLocks() {
        return locks;
    }

    public void setLocks(List<Map<String, Object>> locks) {
        this.locks = locks;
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
