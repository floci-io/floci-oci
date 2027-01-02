package io.floci.oci.services.database.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * One database's side of a Data Guard association (DataGuardAssociation in oci-go-sdk/database). Both databases have
 * one, each with an OCID and an etag of its own, and each names the other. {@code etag} never reaches the body.
 */
@RegisterForReflection
public class StoredDataGuardAssociation {

    private String id;
    private String role;
    private String lifecycleState;
    private String peerDbSystemId;
    private String peerAssociationId;
    private String peerRole;
    private String protectionMode;
    private String transportType;
    private boolean activeDataGuardEnabled;
    private String timeCreated;
    private String etag;

    public StoredDataGuardAssociation() {
    }

    /** A copy whose fields can be replaced without touching the stored side. */
    public StoredDataGuardAssociation(StoredDataGuardAssociation other) {
        this.id = other.id;
        this.role = other.role;
        this.lifecycleState = other.lifecycleState;
        this.peerDbSystemId = other.peerDbSystemId;
        this.peerAssociationId = other.peerAssociationId;
        this.peerRole = other.peerRole;
        this.protectionMode = other.protectionMode;
        this.transportType = other.transportType;
        this.activeDataGuardEnabled = other.activeDataGuardEnabled;
        this.timeCreated = other.timeCreated;
        this.etag = other.etag;
    }

    /** The association as the database of {@code own} sees it. {@code peer} has the other database. */
    public static Map<String, Object> toWire(StoredDbSystem own, StoredDbSystem peer) {
        StoredDataGuardAssociation side = own.getDataGuard();
        Map<String, Object> wire = new LinkedHashMap<>();
        wire.put("id", side.id);
        wire.put("databaseId", own.getDatabase().getId());
        wire.put("role", side.role);
        wire.put("lifecycleState", side.lifecycleState);
        wire.put("peerDbSystemId", peer.getId());
        wire.put("peerDbHomeId", peer.getDbHome().getId());
        wire.put("peerDatabaseId", peer.getDatabase().getId());
        wire.put("peerDataGuardAssociationId", side.peerAssociationId);
        wire.put("peerRole", side.peerRole);
        wire.put("protectionMode", side.protectionMode);
        wire.put("transportType", side.transportType);
        wire.put("isActiveDataGuardEnabled", side.activeDataGuardEnabled);
        wire.put("timeCreated", side.timeCreated);
        return wire;
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getRole() {
        return role;
    }

    public void setRole(String role) {
        this.role = role;
    }

    public String getLifecycleState() {
        return lifecycleState;
    }

    public void setLifecycleState(String lifecycleState) {
        this.lifecycleState = lifecycleState;
    }

    public String getPeerDbSystemId() {
        return peerDbSystemId;
    }

    public void setPeerDbSystemId(String peerDbSystemId) {
        this.peerDbSystemId = peerDbSystemId;
    }

    public String getPeerAssociationId() {
        return peerAssociationId;
    }

    public void setPeerAssociationId(String peerAssociationId) {
        this.peerAssociationId = peerAssociationId;
    }

    public String getPeerRole() {
        return peerRole;
    }

    public void setPeerRole(String peerRole) {
        this.peerRole = peerRole;
    }

    public String getProtectionMode() {
        return protectionMode;
    }

    public void setProtectionMode(String protectionMode) {
        this.protectionMode = protectionMode;
    }

    public String getTransportType() {
        return transportType;
    }

    public void setTransportType(String transportType) {
        this.transportType = transportType;
    }

    public boolean isActiveDataGuardEnabled() {
        return activeDataGuardEnabled;
    }

    public void setActiveDataGuardEnabled(boolean activeDataGuardEnabled) {
        this.activeDataGuardEnabled = activeDataGuardEnabled;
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
}
