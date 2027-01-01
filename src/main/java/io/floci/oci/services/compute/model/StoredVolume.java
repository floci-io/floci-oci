package io.floci.oci.services.compute.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A block Volume (oci-go-sdk/core/volume.go). In real mode a Docker named volume backs it, created
 * the first time the volume is attached and removed once it is deleted and no instance container
 * mounts it any longer.
 */
@RegisterForReflection
public class StoredVolume {

    private String id;
    private String compartmentId;
    private String availabilityDomain;
    private String displayName;
    private long sizeInGBs;
    private long vpusPerGB;
    private String lifecycleState;
    private String timeCreated;
    private String etag;
    private String kmsKeyId;
    private Boolean autoTuneEnabled;
    private boolean backingCreated;
    private boolean backingRemoved;
    private Map<String, Object> sourceDetails;
    private Map<String, String> freeformTags = new LinkedHashMap<>();
    private Map<String, Map<String, Object>> definedTags = new LinkedHashMap<>();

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

    public String getAvailabilityDomain() {
        return availabilityDomain;
    }

    public void setAvailabilityDomain(String availabilityDomain) {
        this.availabilityDomain = availabilityDomain;
    }

    public String getDisplayName() {
        return displayName;
    }

    public void setDisplayName(String displayName) {
        this.displayName = displayName;
    }

    public long getSizeInGBs() {
        return sizeInGBs;
    }

    public void setSizeInGBs(long sizeInGBs) {
        this.sizeInGBs = sizeInGBs;
    }

    public long getVpusPerGB() {
        return vpusPerGB;
    }

    public void setVpusPerGB(long vpusPerGB) {
        this.vpusPerGB = vpusPerGB;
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

    public String getEtag() {
        return etag;
    }

    public void setEtag(String etag) {
        this.etag = etag;
    }

    public String getKmsKeyId() {
        return kmsKeyId;
    }

    public void setKmsKeyId(String kmsKeyId) {
        this.kmsKeyId = kmsKeyId;
    }

    public Boolean getAutoTuneEnabled() {
        return autoTuneEnabled;
    }

    public void setAutoTuneEnabled(Boolean autoTuneEnabled) {
        this.autoTuneEnabled = autoTuneEnabled;
    }

    /**
     * Whether the volume has had a Docker named volume: a container mounted it, or it was made from a backup. One
     * that never had any holds no files yet, while one whose Docker volume is missing has lost them.
     */
    public boolean isBackingCreated() {
        return backingCreated;
    }

    public void setBackingCreated(boolean backingCreated) {
        this.backingCreated = backingCreated;
    }

    /** Whether the Docker named volume of a TERMINATED volume is gone. */
    public boolean isBackingRemoved() {
        return backingRemoved;
    }

    public void setBackingRemoved(boolean backingRemoved) {
        this.backingRemoved = backingRemoved;
    }

    public Map<String, Object> getSourceDetails() {
        return sourceDetails;
    }

    public void setSourceDetails(Map<String, Object> sourceDetails) {
        this.sourceDetails = sourceDetails;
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

    /** A copy that later changes to this volume leave as it is. */
    public StoredVolume copy() {
        StoredVolume copy = new StoredVolume();
        copy.id = id;
        copy.compartmentId = compartmentId;
        copy.availabilityDomain = availabilityDomain;
        copy.displayName = displayName;
        copy.sizeInGBs = sizeInGBs;
        copy.vpusPerGB = vpusPerGB;
        copy.lifecycleState = lifecycleState;
        copy.timeCreated = timeCreated;
        copy.etag = etag;
        copy.kmsKeyId = kmsKeyId;
        copy.autoTuneEnabled = autoTuneEnabled;
        copy.backingCreated = backingCreated;
        copy.backingRemoved = backingRemoved;
        copy.sourceDetails = sourceDetails != null ? new LinkedHashMap<>(sourceDetails) : null;
        copy.freeformTags = freeformTags != null ? new LinkedHashMap<>(freeformTags) : null;
        copy.definedTags = definedTags != null ? new LinkedHashMap<>(definedTags) : null;
        return copy;
    }
}
