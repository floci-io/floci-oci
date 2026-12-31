package io.floci.oci.services.mysql.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A manual backup of a MySQL HeatWave DB system. The fields after {@code etag} are emulator internals
 * (the owning partition, the volume holding the data, and the operation under way) and never reach the
 * wire: controllers serialize through {@link #toWire()} and {@link #toSummaryWire()}.
 */
@RegisterForReflection
public class StoredMysqlBackup {

    public static final String CREATION_TYPE = "MANUAL";
    public static final String VALIDATION_STATUS = "NOT_VALIDATED";
    public static final String PREPARATION_STATUS = "NOT_PREPARED";

    private String id;
    private String displayName;
    private String description;
    private String compartmentId;
    private String timeCreated;
    private String timeUpdated;
    private String lifecycleState;
    private String lifecycleDetails;
    private String backupType;
    private String softDelete;
    private String dbSystemId;
    private Map<String, Object> dbSystemSnapshot;
    private int backupSizeInGBs;
    private int retentionInDays;
    private int dataStorageSizeInGBs;
    private String mysqlVersion;
    private String shapeName;
    private Map<String, String> freeformTags;
    private Map<String, Map<String, Object>> definedTags;
    private String etag;

    private String tenancyId;
    private String region;
    private String volumeName;
    private String workRequestId;
    private String sourceState;

    /** The Backup body. */
    public Map<String, Object> toWire() {
        Map<String, Object> wire = common();
        wire.put("timeUpdated", timeUpdated);
        wire.put("backupValidationDetails", Map.of("validationStatus", VALIDATION_STATUS,
                "backupPreparationStatus", PREPARATION_STATUS));
        wire.put("dbSystemSnapshot", dbSystemSnapshot);
        return wire;
    }

    /** The BackupSummary body returned by ListBackups. */
    public Map<String, Object> toSummaryWire() {
        Map<String, Object> wire = common();
        wire.put("validationStatus", VALIDATION_STATUS);
        wire.put("backupPreparationStatus", PREPARATION_STATUS);
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("id", dbSystemId);
        source.put("displayName", dbSystemSnapshot.get("displayName"));
        source.put("region", region);
        wire.put("dbSystemSnapshotSummary", source);
        return wire;
    }

    private Map<String, Object> common() {
        Map<String, Object> wire = new LinkedHashMap<>();
        wire.put("id", id);
        wire.put("displayName", displayName);
        if (description != null) {
            wire.put("description", description);
        }
        wire.put("compartmentId", compartmentId);
        wire.put("timeCreated", timeCreated);
        wire.put("lifecycleState", lifecycleState);
        wire.put("lifecycleDetails", lifecycleDetails != null ? lifecycleDetails : "");
        wire.put("backupType", backupType);
        wire.put("creationType", CREATION_TYPE);
        wire.put("softDelete", softDelete);
        wire.put("dbSystemId", dbSystemId);
        if (backupSizeInGBs > 0) {
            wire.put("backupSizeInGBs", backupSizeInGBs);
        }
        wire.put("retentionInDays", retentionInDays);
        wire.put("dataStorageSizeInGBs", dataStorageSizeInGBs);
        wire.put("mysqlVersion", mysqlVersion);
        wire.put("shapeName", shapeName);
        wire.put("freeformTags", freeformTags != null ? freeformTags : Map.of());
        wire.put("definedTags", definedTags != null ? definedTags : Map.of());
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

    public String getLifecycleDetails() {
        return lifecycleDetails;
    }

    public void setLifecycleDetails(String lifecycleDetails) {
        this.lifecycleDetails = lifecycleDetails;
    }

    public String getBackupType() {
        return backupType;
    }

    public void setBackupType(String backupType) {
        this.backupType = backupType;
    }

    public String getSoftDelete() {
        return softDelete;
    }

    public void setSoftDelete(String softDelete) {
        this.softDelete = softDelete;
    }

    public String getDbSystemId() {
        return dbSystemId;
    }

    public void setDbSystemId(String dbSystemId) {
        this.dbSystemId = dbSystemId;
    }

    public Map<String, Object> getDbSystemSnapshot() {
        return dbSystemSnapshot;
    }

    public void setDbSystemSnapshot(Map<String, Object> dbSystemSnapshot) {
        this.dbSystemSnapshot = dbSystemSnapshot;
    }

    public int getBackupSizeInGBs() {
        return backupSizeInGBs;
    }

    public void setBackupSizeInGBs(int backupSizeInGBs) {
        this.backupSizeInGBs = backupSizeInGBs;
    }

    public int getRetentionInDays() {
        return retentionInDays;
    }

    public void setRetentionInDays(int retentionInDays) {
        this.retentionInDays = retentionInDays;
    }

    public int getDataStorageSizeInGBs() {
        return dataStorageSizeInGBs;
    }

    public void setDataStorageSizeInGBs(int dataStorageSizeInGBs) {
        this.dataStorageSizeInGBs = dataStorageSizeInGBs;
    }

    public String getMysqlVersion() {
        return mysqlVersion;
    }

    public void setMysqlVersion(String mysqlVersion) {
        this.mysqlVersion = mysqlVersion;
    }

    public String getShapeName() {
        return shapeName;
    }

    public void setShapeName(String shapeName) {
        this.shapeName = shapeName;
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

    public String getVolumeName() {
        return volumeName;
    }

    public void setVolumeName(String volumeName) {
        this.volumeName = volumeName;
    }

    public String getWorkRequestId() {
        return workRequestId;
    }

    public void setWorkRequestId(String workRequestId) {
        this.workRequestId = workRequestId;
    }

    public String getSourceState() {
        return sourceState;
    }

    public void setSourceState(String sourceState) {
        this.sourceState = sourceState;
    }
}
