package io.floci.oci.services.database.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A DB system (DbSystem in oci-go-sdk/database) with the DB home, database and nodes it was launched with.
 * {@code etag} is an emulator internal and never reaches the body: controllers serialize through the wire methods.
 */
@RegisterForReflection
public class StoredDbSystem {

    private String id;
    private String compartmentId;
    private String displayName;
    private String lifecycleState;
    private String timeCreated;
    private String etag;
    private Map<String, Object> attributes = new LinkedHashMap<>();
    private StoredDbSystemPart dbHome;
    private StoredDbSystemPart database;
    private List<StoredDbSystemPart> nodes = new ArrayList<>();
    private StoredDataGuardAssociation dataGuard;

    public StoredDbSystem() {
    }

    /** A copy, so a change is built aside and only stored once every check has passed. */
    public StoredDbSystem(StoredDbSystem other) {
        this.id = other.id;
        this.compartmentId = other.compartmentId;
        this.displayName = other.displayName;
        this.lifecycleState = other.lifecycleState;
        this.timeCreated = other.timeCreated;
        this.etag = other.etag;
        this.attributes = new LinkedHashMap<>(other.attributes);
        this.dbHome = new StoredDbSystemPart(other.dbHome);
        this.database = new StoredDbSystemPart(other.database);
        other.nodes.forEach(node -> this.nodes.add(new StoredDbSystemPart(node)));
        this.dataGuard = other.dataGuard == null ? null : new StoredDataGuardAssociation(other.dataGuard);
    }

    /** The DbSystem body, which DbSystemSummary shares field for field. */
    public Map<String, Object> toWire() {
        Map<String, Object> wire = new LinkedHashMap<>();
        wire.put("id", id);
        wire.put("compartmentId", compartmentId);
        wire.put("displayName", displayName);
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

    public Map<String, Object> dbHomeWire() {
        Map<String, Object> wire = dbHome.toWire(id);
        wire.put("compartmentId", compartmentId);
        return wire;
    }

    public Map<String, Object> databaseWire() {
        Map<String, Object> wire = database.toWire(id);
        wire.put("compartmentId", compartmentId);
        wire.put("dbHomeId", dbHome.getId());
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

    public StoredDbSystemPart getDbHome() {
        return dbHome;
    }

    public void setDbHome(StoredDbSystemPart dbHome) {
        this.dbHome = dbHome;
    }

    public StoredDbSystemPart getDatabase() {
        return database;
    }

    public void setDatabase(StoredDbSystemPart database) {
        this.database = database;
    }

    public List<StoredDbSystemPart> getNodes() {
        return nodes;
    }

    public void setNodes(List<StoredDbSystemPart> nodes) {
        this.nodes = nodes;
    }

    /** The database's side of its last Data Guard association, or null when it never had one. */
    public StoredDataGuardAssociation getDataGuard() {
        return dataGuard;
    }

    public void setDataGuard(StoredDataGuardAssociation dataGuard) {
        this.dataGuard = dataGuard;
    }
}
