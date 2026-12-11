package io.floci.oci.services.recovery.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A Recovery Service subnet (RecoveryServiceSubnet in oci-go-sdk/recovery). {@code etag} is an
 * emulator internal and never reaches the body: controllers serialize through {@link #toWire()}.
 */
@RegisterForReflection
public class StoredRecoveryServiceSubnet {

    private String id;
    private String compartmentId;
    private String vcnId;
    private String subnetId;
    private String displayName;
    private List<String> subnets = new ArrayList<>();
    private List<String> nsgIds = new ArrayList<>();
    private Map<String, Map<String, Object>> securityAttributes = new LinkedHashMap<>();
    private String timeCreated;
    private String timeUpdated;
    private String lifecycleState;
    private String lifecycleDetails;
    private Map<String, String> freeformTags = new LinkedHashMap<>();
    private Map<String, Map<String, Object>> definedTags = new LinkedHashMap<>();
    private String etag;

    public StoredRecoveryServiceSubnet() {
    }

    /** A deep copy, so a change is built aside and only stored once every check has passed. */
    public StoredRecoveryServiceSubnet(StoredRecoveryServiceSubnet other) {
        this.id = other.id;
        this.compartmentId = other.compartmentId;
        this.vcnId = other.vcnId;
        this.subnetId = other.subnetId;
        this.displayName = other.displayName;
        this.subnets = new ArrayList<>(other.subnets);
        this.nsgIds = new ArrayList<>(other.nsgIds);
        this.securityAttributes = copy(other.securityAttributes);
        this.timeCreated = other.timeCreated;
        this.timeUpdated = other.timeUpdated;
        this.lifecycleState = other.lifecycleState;
        this.lifecycleDetails = other.lifecycleDetails;
        this.freeformTags = new LinkedHashMap<>(other.freeformTags);
        this.definedTags = copy(other.definedTags);
        this.etag = other.etag;
    }

    private static Map<String, Map<String, Object>> copy(Map<String, Map<String, Object>> nested) {
        Map<String, Map<String, Object>> copy = new LinkedHashMap<>();
        nested.forEach((namespace, values) -> copy.put(namespace, new LinkedHashMap<>(values)));
        return copy;
    }

    /**
     * The RecoveryServiceSubnet body. RecoveryServiceSubnetSummary carries the same fields, so
     * lists use it too. {@code systemTags} is always present because Terraform reads it back as a
     * computed attribute.
     */
    public Map<String, Object> toWire() {
        Map<String, Object> wire = new LinkedHashMap<>();
        wire.put("id", id);
        wire.put("compartmentId", compartmentId);
        wire.put("vcnId", vcnId);
        wire.put("subnetId", subnetId);
        wire.put("displayName", displayName);
        wire.put("subnets", subnets);
        wire.put("nsgIds", nsgIds);
        wire.put("securityAttributes", securityAttributes);
        wire.put("timeCreated", timeCreated);
        wire.put("timeUpdated", timeUpdated);
        wire.put("lifecycleState", lifecycleState);
        wire.put("lifecycleDetails", lifecycleDetails);
        wire.put("freeformTags", freeformTags);
        wire.put("definedTags", definedTags);
        wire.put("systemTags", Map.of());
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

    public String getVcnId() {
        return vcnId;
    }

    public void setVcnId(String vcnId) {
        this.vcnId = vcnId;
    }

    public String getSubnetId() {
        return subnetId;
    }

    public void setSubnetId(String subnetId) {
        this.subnetId = subnetId;
    }

    public String getDisplayName() {
        return displayName;
    }

    public void setDisplayName(String displayName) {
        this.displayName = displayName;
    }

    public List<String> getSubnets() {
        return subnets;
    }

    public void setSubnets(List<String> subnets) {
        this.subnets = subnets;
    }

    public List<String> getNsgIds() {
        return nsgIds;
    }

    public void setNsgIds(List<String> nsgIds) {
        this.nsgIds = nsgIds;
    }

    public Map<String, Map<String, Object>> getSecurityAttributes() {
        return securityAttributes;
    }

    public void setSecurityAttributes(Map<String, Map<String, Object>> securityAttributes) {
        this.securityAttributes = securityAttributes;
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

    public String getLifecycleDetails() {
        return lifecycleDetails;
    }

    public void setLifecycleDetails(String lifecycleDetails) {
        this.lifecycleDetails = lifecycleDetails;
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
}
