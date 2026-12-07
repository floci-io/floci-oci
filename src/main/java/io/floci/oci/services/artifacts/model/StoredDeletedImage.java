package io.floci.oci.services.artifacts.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.List;

/**
 * The tombstone of a deleted container image. Its manifest stays in the registry, so
 * RestoreContainerImage can bring it back; {@code versions} are the tags the delete hid.
 */
@RegisterForReflection
public class StoredDeletedImage {

    private String timeDeleted;
    private List<String> versions = new ArrayList<>();
    private String lastVersion;
    private List<String> childDigests = new ArrayList<>();

    public StoredDeletedImage() {
    }

    public StoredDeletedImage(String timeDeleted, List<String> versions, String lastVersion,
                              List<String> childDigests) {
        this.timeDeleted = timeDeleted;
        setVersions(versions);
        this.lastVersion = lastVersion;
        setChildDigests(childDigests);
    }

    public String getTimeDeleted() {
        return timeDeleted;
    }

    public void setTimeDeleted(String timeDeleted) {
        this.timeDeleted = timeDeleted;
    }

    public List<String> getVersions() {
        return versions;
    }

    public void setVersions(List<String> versions) {
        this.versions = versions == null ? new ArrayList<>() : new ArrayList<>(versions);
    }

    /** The image's version when it was deleted, or null when it had none left. */
    public String getLastVersion() {
        return lastVersion;
    }

    public void setLastVersion(String lastVersion) {
        this.lastVersion = lastVersion;
    }

    /**
     * The platform manifests of a deleted image index, so listings that leave DELETED images out need
     * not read the index to know which manifests belong to it.
     */
    public List<String> getChildDigests() {
        return childDigests;
    }

    public void setChildDigests(List<String> childDigests) {
        this.childDigests = childDigests == null ? new ArrayList<>() : new ArrayList<>(childDigests);
    }
}
