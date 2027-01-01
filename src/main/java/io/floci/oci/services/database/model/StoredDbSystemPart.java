package io.floci.oci.services.database.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.LinkedHashMap;
import java.util.Map;

/** The DB home, the database or a node of a DB system. Each has an OCID, a state and an etag of its own. */
@RegisterForReflection
public class StoredDbSystemPart {

    private String id;
    private String lifecycleState;
    private String timeCreated;
    private String etag;
    private Map<String, Object> attributes = new LinkedHashMap<>();

    public StoredDbSystemPart() {
    }

    /** A copy whose fields can be replaced without touching the stored part. */
    public StoredDbSystemPart(StoredDbSystemPart other) {
        this.id = other.id;
        this.lifecycleState = other.lifecycleState;
        this.timeCreated = other.timeCreated;
        this.etag = other.etag;
        this.attributes = new LinkedHashMap<>(other.attributes);
    }

    /** The fields all parts have, then every attribute that has a value. */
    public Map<String, Object> toWire(String dbSystemId) {
        Map<String, Object> wire = new LinkedHashMap<>();
        wire.put("id", id);
        wire.put("dbSystemId", dbSystemId);
        wire.put("lifecycleState", lifecycleState);
        wire.put("timeCreated", timeCreated);
        attributes.forEach((key, value) -> {
            if (value != null) {
                wire.put(key, value);
            }
        });
        // Always present: Terraform treats a missing systemTags as a value still to be computed.
        wire.put("systemTags", Map.of());
        return wire;
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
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

    public Map<String, Object> getAttributes() {
        return attributes;
    }

    public void setAttributes(Map<String, Object> attributes) {
        this.attributes = attributes;
    }
}
