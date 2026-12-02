package io.floci.oci.services.compute.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A custom Image (oci-go-sdk/core/image.go) made by CreateImage from an instance. In real mode a
 * Docker image committed from the instance's container holds its filesystem. {@code platformImageId}
 * is floci-oci's own: the platform image at the root of its lineage, whose family picks the default
 * user and the package manager of the instances launched from it.
 */
@RegisterForReflection
public class StoredImage {

    private String id;
    private String tenancyId;
    private String region;
    private String compartmentId;
    private String displayName;
    private String operatingSystem;
    private String operatingSystemVersion;
    private String baseImageId;
    private String platformImageId;
    private String instanceId;
    private String launchMode;
    private String lifecycleState;
    private String timeCreated;
    private String timeDeleted;
    private long sizeInMBs;
    private String etag;
    private String workRequestId;
    private Map<String, String> freeformTags = new LinkedHashMap<>();
    private Map<String, Map<String, Object>> definedTags = new LinkedHashMap<>();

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

    public String getOperatingSystem() {
        return operatingSystem;
    }

    public void setOperatingSystem(String operatingSystem) {
        this.operatingSystem = operatingSystem;
    }

    public String getOperatingSystemVersion() {
        return operatingSystemVersion;
    }

    public void setOperatingSystemVersion(String operatingSystemVersion) {
        this.operatingSystemVersion = operatingSystemVersion;
    }

    public String getBaseImageId() {
        return baseImageId;
    }

    public void setBaseImageId(String baseImageId) {
        this.baseImageId = baseImageId;
    }

    public String getPlatformImageId() {
        return platformImageId;
    }

    public void setPlatformImageId(String platformImageId) {
        this.platformImageId = platformImageId;
    }

    public String getInstanceId() {
        return instanceId;
    }

    public void setInstanceId(String instanceId) {
        this.instanceId = instanceId;
    }

    public String getLaunchMode() {
        return launchMode;
    }

    public void setLaunchMode(String launchMode) {
        this.launchMode = launchMode;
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

    public String getTimeDeleted() {
        return timeDeleted;
    }

    public void setTimeDeleted(String timeDeleted) {
        this.timeDeleted = timeDeleted;
    }

    public long getSizeInMBs() {
        return sizeInMBs;
    }

    public void setSizeInMBs(long sizeInMBs) {
        this.sizeInMBs = sizeInMBs;
    }

    public String getEtag() {
        return etag;
    }

    public void setEtag(String etag) {
        this.etag = etag;
    }

    public String getWorkRequestId() {
        return workRequestId;
    }

    public void setWorkRequestId(String workRequestId) {
        this.workRequestId = workRequestId;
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
}
