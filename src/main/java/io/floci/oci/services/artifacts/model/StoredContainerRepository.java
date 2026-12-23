package io.floci.oci.services.artifacts.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A container repository. Image counts and sizes are not stored: they are read from the
 * registry each time, so they can never disagree with what was actually pushed. The digests of
 * pushed manifests are stored, because the registry can only enumerate manifests through tags and
 * an image whose tag moved to a newer push must stay visible.
 */
@RegisterForReflection
public class StoredContainerRepository {

    private String id;
    private String compartmentId;
    private String displayName;
    private String namespace;
    private String createdBy;
    private boolean immutable;
    private boolean publicRepository;
    private String lifecycleState;
    private String timeCreated;
    private String timeLastPushed;
    private String etag;
    private Map<String, Object> readme;
    private Map<String, String> freeformTags = new LinkedHashMap<>();
    private Map<String, Map<String, Object>> definedTags = new LinkedHashMap<>();
    private List<String> pushedDigests = new ArrayList<>();
    private Map<String, String> hiddenTags = new LinkedHashMap<>();
    private Map<String, List<String>> restoringTags = new LinkedHashMap<>();
    private Map<String, StoredDeletedImage> deletedImages = new LinkedHashMap<>();
    private Map<String, String> lastVersions = new LinkedHashMap<>();

    public StoredContainerRepository() {
    }

    /** A copy, so a change is built aside and the stored repository only replaced once it is saved. */
    public StoredContainerRepository(StoredContainerRepository other) {
        this.id = other.id;
        this.compartmentId = other.compartmentId;
        this.displayName = other.displayName;
        this.namespace = other.namespace;
        this.createdBy = other.createdBy;
        this.immutable = other.immutable;
        this.publicRepository = other.publicRepository;
        this.lifecycleState = other.lifecycleState;
        this.timeCreated = other.timeCreated;
        this.timeLastPushed = other.timeLastPushed;
        this.etag = other.etag;
        this.readme = other.readme == null ? null : new LinkedHashMap<>(other.readme);
        this.freeformTags = other.freeformTags == null ? null : new LinkedHashMap<>(other.freeformTags);
        this.definedTags = other.definedTags == null ? null : new LinkedHashMap<>(other.definedTags);
        this.pushedDigests = new ArrayList<>(other.pushedDigests);
        this.hiddenTags = new LinkedHashMap<>(other.hiddenTags);
        this.restoringTags = new LinkedHashMap<>(other.restoringTags);
        this.deletedImages = new LinkedHashMap<>(other.deletedImages);
        this.lastVersions = new LinkedHashMap<>(other.lastVersions);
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

    public String getNamespace() {
        return namespace;
    }

    public void setNamespace(String namespace) {
        this.namespace = namespace;
    }

    public String getCreatedBy() {
        return createdBy;
    }

    public void setCreatedBy(String createdBy) {
        this.createdBy = createdBy;
    }

    public boolean isImmutable() {
        return immutable;
    }

    public void setImmutable(boolean immutable) {
        this.immutable = immutable;
    }

    public boolean isPublicRepository() {
        return publicRepository;
    }

    public void setPublicRepository(boolean publicRepository) {
        this.publicRepository = publicRepository;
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

    public String getTimeLastPushed() {
        return timeLastPushed;
    }

    public void setTimeLastPushed(String timeLastPushed) {
        this.timeLastPushed = timeLastPushed;
    }

    public String getEtag() {
        return etag;
    }

    public void setEtag(String etag) {
        this.etag = etag;
    }

    /** {@code {content, format}}; null when the client never set one, because Terraform reads absence as "no readme". */
    public Map<String, Object> getReadme() {
        return readme;
    }

    public void setReadme(Map<String, Object> readme) {
        this.readme = readme;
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

    /** Digests of the manifests pushed into this repository, oldest first. */
    public List<String> getPushedDigests() {
        return pushedDigests;
    }

    public void setPushedDigests(List<String> pushedDigests) {
        this.pushedDigests = pushedDigests == null ? new ArrayList<>() : pushedDigests;
    }

    /**
     * Tags removed from an image (RemoveContainerVersion or a delete), to the digest they pointed at,
     * oldest first. They stay in the registry, which cannot delete a tag, and are hidden from both
     * planes until a push or a restore brings them back. Replaced, never changed in place.
     */
    public Map<String, String> getHiddenTags() {
        return hiddenTags;
    }

    public void setHiddenTags(Map<String, String> hiddenTags) {
        this.hiddenTags = hiddenTags == null ? new LinkedHashMap<>() : hiddenTags;
    }

    /**
     * Tags a RestoreContainerImage set out to put on an image, to the digests of every image one was tried
     * for, until a restore or push of the tag is saved. Such a tag is hidden only while the registry has it on
     * one of those digests, so a restore that failed
     * neither shows the deleted image nor hides the tag's own image. Replaced, never changed in place.
     */
    public Map<String, List<String>> getRestoringTags() {
        return restoringTags;
    }

    public void setRestoringTags(Map<String, List<String>> restoringTags) {
        this.restoringTags = restoringTags == null ? new LinkedHashMap<>() : restoringTags;
    }

    /** Deleted images by manifest digest, kept until the repository is deleted. Replaced, never changed in place. */
    public Map<String, StoredDeletedImage> getDeletedImages() {
        return deletedImages;
    }

    public void setDeletedImages(Map<String, StoredDeletedImage> deletedImages) {
        this.deletedImages = deletedImages == null ? new LinkedHashMap<>() : deletedImages;
    }

    /**
     * The version last removed from each image, by manifest digest: the last known version an untagged
     * image's displayName carries. Replaced, never changed in place.
     */
    public Map<String, String> getLastVersions() {
        return lastVersions;
    }

    public void setLastVersions(Map<String, String> lastVersions) {
        this.lastVersions = lastVersions == null ? new LinkedHashMap<>() : lastVersions;
    }
}
