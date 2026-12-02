package io.floci.oci.services.compute.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One Compute instance. The fields floci-oci acts on are typed; the blocks it validates and echoes as
 * sent ({@code shapeConfig}, {@code sourceDetails}, {@code launchOptions}, {@code agentConfig}, ...)
 * live in {@link #attributes} in their Instance wire shape (oci-go-sdk/core/instance.go).
 * {@code privateIp} is the address of the primary VNIC; {@code containerIp} is the address of the
 * running container, set once it is up and cleared when it stops or goes away, which is how the
 * metadata service tells its callers apart; {@code sshHostPort} is the host port published for the
 * container's port 22.
 */
@RegisterForReflection
public class StoredInstance {

    private String id;
    private String tenancyId;
    private String region;
    private String compartmentId;
    private String displayName;
    private String availabilityDomain;
    private String faultDomain;
    private String shape;
    private String imageId;
    private String lifecycleState;
    private String lifecycleDetails;
    private String timeCreated;
    private String timeUpdated;
    private String timeTerminated;
    private String etag;
    private String workRequestId;
    private String subnetId;
    private List<String> nsgIds = new ArrayList<>();
    private String vnicId;
    private String vnicAttachmentId;
    private String bootVolumeId;
    private String bootVolumeAttachmentId;
    private boolean vnicAddressFromWorkload;
    private String privateIp;
    private String containerIp;
    private String dockerName;
    private int sshHostPort;
    private boolean userDataRan;
    private List<String> mountedAttachmentIds = new ArrayList<>();
    private Map<String, String> metadata = new LinkedHashMap<>();
    private Map<String, Object> extendedMetadata = new LinkedHashMap<>();
    private Map<String, String> freeformTags = new LinkedHashMap<>();
    private Map<String, Map<String, Object>> definedTags = new LinkedHashMap<>();
    private Map<String, Object> attributes = new LinkedHashMap<>();

    public StoredInstance() {
    }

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

    public String getAvailabilityDomain() {
        return availabilityDomain;
    }

    public void setAvailabilityDomain(String availabilityDomain) {
        this.availabilityDomain = availabilityDomain;
    }

    public String getFaultDomain() {
        return faultDomain;
    }

    public void setFaultDomain(String faultDomain) {
        this.faultDomain = faultDomain;
    }

    public String getShape() {
        return shape;
    }

    public void setShape(String shape) {
        this.shape = shape;
    }

    public String getImageId() {
        return imageId;
    }

    public void setImageId(String imageId) {
        this.imageId = imageId;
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

    public String getTimeTerminated() {
        return timeTerminated;
    }

    public void setTimeTerminated(String timeTerminated) {
        this.timeTerminated = timeTerminated;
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

    public String getSubnetId() {
        return subnetId;
    }

    public void setSubnetId(String subnetId) {
        this.subnetId = subnetId;
    }

    public List<String> getNsgIds() {
        return nsgIds;
    }

    public void setNsgIds(List<String> nsgIds) {
        this.nsgIds = nsgIds;
    }

    public String getVnicId() {
        return vnicId;
    }

    public void setVnicId(String vnicId) {
        this.vnicId = vnicId;
    }

    public String getVnicAttachmentId() {
        return vnicAttachmentId;
    }

    public void setVnicAttachmentId(String vnicAttachmentId) {
        this.vnicAttachmentId = vnicAttachmentId;
    }

    public String getBootVolumeId() {
        return bootVolumeId;
    }

    public void setBootVolumeId(String bootVolumeId) {
        this.bootVolumeId = bootVolumeId;
    }

    public String getBootVolumeAttachmentId() {
        return bootVolumeAttachmentId;
    }

    public void setBootVolumeAttachmentId(String bootVolumeAttachmentId) {
        this.bootVolumeAttachmentId = bootVolumeAttachmentId;
    }

    public boolean isVnicAddressFromWorkload() {
        return vnicAddressFromWorkload;
    }

    public void setVnicAddressFromWorkload(boolean vnicAddressFromWorkload) {
        this.vnicAddressFromWorkload = vnicAddressFromWorkload;
    }

    public String getPrivateIp() {
        return privateIp;
    }

    public void setPrivateIp(String privateIp) {
        this.privateIp = privateIp;
    }

    public String getContainerIp() {
        return containerIp;
    }

    public void setContainerIp(String containerIp) {
        this.containerIp = containerIp;
    }

    public String getDockerName() {
        return dockerName;
    }

    public void setDockerName(String dockerName) {
        this.dockerName = dockerName;
    }

    public int getSshHostPort() {
        return sshHostPort;
    }

    public void setSshHostPort(int sshHostPort) {
        this.sshHostPort = sshHostPort;
    }

    public boolean isUserDataRan() {
        return userDataRan;
    }

    public void setUserDataRan(boolean userDataRan) {
        this.userDataRan = userDataRan;
    }

    public Map<String, String> getMetadata() {
        return metadata;
    }

    public void setMetadata(Map<String, String> metadata) {
        this.metadata = metadata;
    }

    public Map<String, Object> getExtendedMetadata() {
        return extendedMetadata;
    }

    public void setExtendedMetadata(Map<String, Object> extendedMetadata) {
        this.extendedMetadata = extendedMetadata;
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

    public Map<String, Object> getAttributes() {
        return attributes;
    }

    public void setAttributes(Map<String, Object> attributes) {
        this.attributes = attributes;
    }

    /** The volume attachments whose volumes the current container has mounted. */
    public List<String> getMountedAttachmentIds() {
        return mountedAttachmentIds;
    }

    public void setMountedAttachmentIds(List<String> mountedAttachmentIds) {
        this.mountedAttachmentIds = mountedAttachmentIds;
    }
}
