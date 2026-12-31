package io.floci.oci.services.connectorhub.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A connector (ServiceConnector in oci-go-sdk/sch). {@code etag}, {@code generation}, {@code readFrom} and
 * {@code positions} are emulator internals and never reach the body: controllers serialize through {@link #toWire()}.
 */
@RegisterForReflection
public class StoredServiceConnector {

    private String id;
    private String displayName;
    private String description;
    private String compartmentId;
    private String timeCreated;
    private String timeUpdated;
    private String lifecycleState;
    private Map<String, Object> source = new LinkedHashMap<>();
    private List<Map<String, Object>> tasks = new ArrayList<>();
    private Map<String, Object> target = new LinkedHashMap<>();
    private Map<String, Object> freeformTags = new LinkedHashMap<>();
    private Map<String, Object> definedTags = new LinkedHashMap<>();
    private String etag;
    /** Changes with the source, tasks or target, which reset the connector as if it were new. */
    private String generation;
    /** When this generation started: the data of a source is moved from here on. */
    private String readFrom;
    /** What has been delivered, per stream partition or log. */
    private Map<String, Long> positions = new LinkedHashMap<>();

    public StoredServiceConnector() {
    }

    /** A copy whose maps can be replaced without changing {@code other}; their values are never changed in place. */
    public StoredServiceConnector(StoredServiceConnector other) {
        this.id = other.id;
        this.displayName = other.displayName;
        this.description = other.description;
        this.compartmentId = other.compartmentId;
        this.timeCreated = other.timeCreated;
        this.timeUpdated = other.timeUpdated;
        this.lifecycleState = other.lifecycleState;
        this.source = other.source;
        this.tasks = other.tasks;
        this.target = other.target;
        this.freeformTags = other.freeformTags;
        this.definedTags = other.definedTags;
        this.etag = other.etag;
        this.generation = other.generation;
        this.readFrom = other.readFrom;
        this.positions = new LinkedHashMap<>(other.positions);
    }

    public Map<String, Object> toWire() {
        Map<String, Object> wire = toSummaryWire();
        wire.put("source", source);
        wire.put("tasks", tasks);
        wire.put("target", target);
        return wire;
    }

    /** ServiceConnectorSummary: the connector without its source, tasks and target. */
    public Map<String, Object> toSummaryWire() {
        Map<String, Object> wire = new LinkedHashMap<>();
        wire.put("id", id);
        wire.put("displayName", displayName);
        wire.put("description", description);
        wire.put("compartmentId", compartmentId);
        wire.put("timeCreated", timeCreated);
        wire.put("timeUpdated", timeUpdated);
        wire.put("lifecycleState", lifecycleState);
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

    public String getDisplayName() {
        return displayName;
    }

    public void setDisplayName(String displayName) {
        this.displayName = displayName;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public String getCompartmentId() {
        return compartmentId;
    }

    public void setCompartmentId(String compartmentId) {
        this.compartmentId = compartmentId;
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

    public Map<String, Object> getSource() {
        return source;
    }

    public void setSource(Map<String, Object> source) {
        this.source = source;
    }

    public List<Map<String, Object>> getTasks() {
        return tasks;
    }

    public void setTasks(List<Map<String, Object>> tasks) {
        this.tasks = tasks;
    }

    public Map<String, Object> getTarget() {
        return target;
    }

    public void setTarget(Map<String, Object> target) {
        this.target = target;
    }

    public Map<String, Object> getFreeformTags() {
        return freeformTags;
    }

    public void setFreeformTags(Map<String, Object> freeformTags) {
        this.freeformTags = freeformTags;
    }

    public Map<String, Object> getDefinedTags() {
        return definedTags;
    }

    public void setDefinedTags(Map<String, Object> definedTags) {
        this.definedTags = definedTags;
    }

    public String getEtag() {
        return etag;
    }

    public void setEtag(String etag) {
        this.etag = etag;
    }

    public String getGeneration() {
        return generation;
    }

    public void setGeneration(String generation) {
        this.generation = generation;
    }

    public String getReadFrom() {
        return readFrom;
    }

    public void setReadFrom(String readFrom) {
        this.readFrom = readFrom;
    }

    public Map<String, Long> getPositions() {
        return positions;
    }

    public void setPositions(Map<String, Long> positions) {
        this.positions = positions;
    }
}
