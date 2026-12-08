package io.floci.oci.services.identity.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * A Customer Secret Key: the access key / secret pair the Amazon S3 Compatibility API signs with.
 * The secret is returned once, by the create call, and stored in plaintext so SigV4 signatures can be
 * verified with it (HMAC key derivation needs the raw secret, so a hash cannot serve). List, get and
 * update never return it. A key stored before this field existed has no secret.
 */
@RegisterForReflection
public class StoredCustomerSecretKey {

    private String id;
    private String userId;
    private String displayName;
    private String timeCreated;
    private String lifecycleState;
    private String etag;
    private String secret;

    public StoredCustomerSecretKey() {
    }

    /** The access key portion of the pair (identity/customer_secret_key.go). */
    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getUserId() {
        return userId;
    }

    public void setUserId(String userId) {
        this.userId = userId;
    }

    public String getDisplayName() {
        return displayName;
    }

    public void setDisplayName(String displayName) {
        this.displayName = displayName;
    }

    public String getTimeCreated() {
        return timeCreated;
    }

    public void setTimeCreated(String timeCreated) {
        this.timeCreated = timeCreated;
    }

    public String getLifecycleState() {
        return lifecycleState;
    }

    public void setLifecycleState(String lifecycleState) {
        this.lifecycleState = lifecycleState;
    }

    public String getEtag() {
        return etag;
    }

    public void setEtag(String etag) {
        this.etag = etag;
    }

    /** The secret half of the pair, never part of any response after create; null for a legacy key. */
    public String getSecret() {
        return secret;
    }

    public void setSecret(String secret) {
        this.secret = secret;
    }
}
