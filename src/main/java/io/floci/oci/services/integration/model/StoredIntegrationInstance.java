package io.floci.oci.services.integration.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * An Integration instance (IntegrationInstance in oci-go-sdk/integration). {@code etag} is an emulator internal
 * and never reaches the body: the controller serializes through {@link #toWire()}. The nested objects are kept as
 * the maps they are on the wire; a change replaces such a map and never edits one.
 */
@RegisterForReflection
public class StoredIntegrationInstance {

    private String id;
    private String displayName;
    private String compartmentId;
    private String integrationInstanceType;
    private boolean byol;
    private String instanceUrl;
    private String instanceDesignTimeUrl;
    private int messagePacks;
    private String timeCreated;
    private String timeUpdated;
    private String lifecycleState;
    private Map<String, String> freeformTags = new LinkedHashMap<>();
    private Map<String, Map<String, Object>> definedTags = new LinkedHashMap<>();
    private Map<String, Map<String, Object>> securityAttributes = new LinkedHashMap<>();
    private boolean fileServerEnabled;
    private boolean visualBuilderEnabled;
    private Map<String, Object> customEndpoint;
    private List<Map<String, Object>> alternateCustomEndpoints = new ArrayList<>();
    private String consumptionModel;
    private Map<String, Object> networkEndpointDetails;
    private Map<String, Object> idcsInfo;
    private String shape;
    private String dataRetentionPeriod;
    private String etag;

    public StoredIntegrationInstance() {
    }

    /** A copy, so a change is built aside and only stored once every check has passed. */
    public StoredIntegrationInstance(StoredIntegrationInstance other) {
        this.id = other.id;
        this.displayName = other.displayName;
        this.compartmentId = other.compartmentId;
        this.integrationInstanceType = other.integrationInstanceType;
        this.byol = other.byol;
        this.instanceUrl = other.instanceUrl;
        this.instanceDesignTimeUrl = other.instanceDesignTimeUrl;
        this.messagePacks = other.messagePacks;
        this.timeCreated = other.timeCreated;
        this.timeUpdated = other.timeUpdated;
        this.lifecycleState = other.lifecycleState;
        this.freeformTags = copyOf(other.freeformTags);
        this.definedTags = copyOf(other.definedTags);
        this.securityAttributes = copyOf(other.securityAttributes);
        this.fileServerEnabled = other.fileServerEnabled;
        this.visualBuilderEnabled = other.visualBuilderEnabled;
        this.customEndpoint = copyOf(other.customEndpoint);
        this.alternateCustomEndpoints = copyOf(other.alternateCustomEndpoints);
        this.consumptionModel = other.consumptionModel;
        this.networkEndpointDetails = copyOf(other.networkEndpointDetails);
        this.idcsInfo = copyOf(other.idcsInfo);
        this.shape = other.shape;
        this.dataRetentionPeriod = other.dataRetentionPeriod;
        this.etag = other.etag;
    }

    /** The maps and lists of a value all the way down, as new ones, so that a copy shares nothing that can change. */
    @SuppressWarnings("unchecked")
    private static <T> T copyOf(T value) {
        if (value instanceof Map<?, ?> map) {
            Map<Object, Object> copy = new LinkedHashMap<>();
            map.forEach((key, item) -> copy.put(key, copyOf(item)));
            return (T) copy;
        }
        if (value instanceof List<?> list) {
            List<Object> copy = new ArrayList<>();
            list.forEach(item -> copy.add(copyOf(item)));
            return (T) copy;
        }
        return value;
    }

    /**
     * The IntegrationInstance body: the summary, the tags and {@code idcsInfo}. The SDK declares more fields, such
     * as {@code attachments} and {@code isDisasterRecoveryEnabled}, which OCI leaves out of an instance without them.
     */
    public Map<String, Object> toWire() {
        Map<String, Object> wire = toSummary();
        wire.put("freeformTags", freeformTags);
        wire.put("definedTags", definedTags);
        wire.put("idcsInfo", idcsInfo);
        return wire;
    }

    /** The IntegrationInstanceSummary body, an entry of a list. A setting never made is left out. */
    public Map<String, Object> toSummary() {
        Map<String, Object> wire = new LinkedHashMap<>();
        wire.put("id", id);
        wire.put("displayName", displayName);
        wire.put("compartmentId", compartmentId);
        wire.put("integrationInstanceType", integrationInstanceType);
        wire.put("isByol", byol);
        wire.put("instanceUrl", instanceUrl);
        wire.put("instanceDesignTimeUrl", instanceDesignTimeUrl);
        wire.put("messagePacks", messagePacks);
        wire.put("timeCreated", timeCreated);
        wire.put("timeUpdated", timeUpdated);
        wire.put("lifecycleState", lifecycleState);
        wire.put("lifecycleDetails", lifecycleState);
        wire.put("stateMessage", null);
        wire.put("securityAttributes", securityAttributes);
        wire.put("isFileServerEnabled", fileServerEnabled);
        wire.put("isVisualBuilderEnabled", visualBuilderEnabled);
        if (customEndpoint != null) {
            wire.put("customEndpoint", customEndpoint);
        }
        if (!alternateCustomEndpoints.isEmpty()) {
            wire.put("alternateCustomEndpoints", alternateCustomEndpoints);
        }
        wire.put("consumptionModel", consumptionModel);
        if (networkEndpointDetails != null) {
            wire.put("networkEndpointDetails", networkEndpointDetails);
        }
        wire.put("shape", shape);
        wire.put("dataRetentionPeriod", dataRetentionPeriod);
        return wire;
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getDisplayName() {
        return displayName;
    }

    public void setDisplayName(String displayName) {
        this.displayName = displayName;
    }

    public String getCompartmentId() {
        return compartmentId;
    }

    public void setCompartmentId(String compartmentId) {
        this.compartmentId = compartmentId;
    }

    public String getIntegrationInstanceType() {
        return integrationInstanceType;
    }

    public void setIntegrationInstanceType(String integrationInstanceType) {
        this.integrationInstanceType = integrationInstanceType;
    }

    public boolean isByol() {
        return byol;
    }

    public void setByol(boolean byol) {
        this.byol = byol;
    }

    public String getInstanceUrl() {
        return instanceUrl;
    }

    public void setInstanceUrl(String instanceUrl) {
        this.instanceUrl = instanceUrl;
    }

    public String getInstanceDesignTimeUrl() {
        return instanceDesignTimeUrl;
    }

    public void setInstanceDesignTimeUrl(String instanceDesignTimeUrl) {
        this.instanceDesignTimeUrl = instanceDesignTimeUrl;
    }

    public int getMessagePacks() {
        return messagePacks;
    }

    public void setMessagePacks(int messagePacks) {
        this.messagePacks = messagePacks;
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

    public boolean isFileServerEnabled() {
        return fileServerEnabled;
    }

    public void setFileServerEnabled(boolean fileServerEnabled) {
        this.fileServerEnabled = fileServerEnabled;
    }

    public boolean isVisualBuilderEnabled() {
        return visualBuilderEnabled;
    }

    public void setVisualBuilderEnabled(boolean visualBuilderEnabled) {
        this.visualBuilderEnabled = visualBuilderEnabled;
    }

    public Map<String, Object> getCustomEndpoint() {
        return customEndpoint;
    }

    public void setCustomEndpoint(Map<String, Object> customEndpoint) {
        this.customEndpoint = customEndpoint;
    }

    public List<Map<String, Object>> getAlternateCustomEndpoints() {
        return alternateCustomEndpoints;
    }

    public void setAlternateCustomEndpoints(List<Map<String, Object>> alternateCustomEndpoints) {
        this.alternateCustomEndpoints = alternateCustomEndpoints;
    }

    public String getConsumptionModel() {
        return consumptionModel;
    }

    public void setConsumptionModel(String consumptionModel) {
        this.consumptionModel = consumptionModel;
    }

    public Map<String, Object> getNetworkEndpointDetails() {
        return networkEndpointDetails;
    }

    public void setNetworkEndpointDetails(Map<String, Object> networkEndpointDetails) {
        this.networkEndpointDetails = networkEndpointDetails;
    }

    public Map<String, Object> getIdcsInfo() {
        return idcsInfo;
    }

    public void setIdcsInfo(Map<String, Object> idcsInfo) {
        this.idcsInfo = idcsInfo;
    }

    public String getShape() {
        return shape;
    }

    public void setShape(String shape) {
        this.shape = shape;
    }

    public String getDataRetentionPeriod() {
        return dataRetentionPeriod;
    }

    public void setDataRetentionPeriod(String dataRetentionPeriod) {
        this.dataRetentionPeriod = dataRetentionPeriod;
    }

    public String getEtag() {
        return etag;
    }

    public void setEtag(String etag) {
        this.etag = etag;
    }
}
