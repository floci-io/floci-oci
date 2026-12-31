package io.floci.oci.core.common;

import io.floci.oci.core.auth.AuthContext;
import io.floci.oci.core.auth.ChunkSigning;
import jakarta.enterprise.context.ContextNotActiveException;
import jakarta.enterprise.context.RequestScoped;
import jakarta.enterprise.inject.Instance;

import java.util.Optional;

/**
 * Holds per-request derived values — tenancy OCID, user OCID and region — extracted
 * from the incoming OCI Signature {@code Authorization} header. Populated by the
 * signature auth filter before any handler runs.
 */
@RequestScoped
public class RequestContext {

    private String tenancyId;
    private String userId;
    private String region;
    private String baseUrl;
    private AuthContext caller;
    private ChunkSigning chunkSigning;
    private String requestId;

    public String getTenancyId() {
        return tenancyId;
    }

    public void setTenancyId(String tenancyId) {
        this.tenancyId = tenancyId;
    }

    public String getUserId() {
        return userId;
    }

    public void setUserId(String userId) {
        this.userId = userId;
    }

    public String getRegion() {
        return region;
    }

    public void setRegion(String region) {
        this.region = region;
    }

    /** The scheme and regional host the client addressed, or null when the Host names no region. */
    public String getBaseUrl() {
        return baseUrl;
    }

    public void setBaseUrl(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    /**
     * The caller the request named, with whether its signature was verified; empty for a request that
     * names none (unsigned, or reaching the default tenancy).
     */
    public Optional<AuthContext> getCaller() {
        return Optional.ofNullable(caller);
    }

    public void setCaller(AuthContext caller) {
        this.caller = caller;
    }

    /** What the chunk signatures of a verified signed streaming S3 upload are checked with; empty otherwise. */
    public Optional<ChunkSigning> getChunkSigning() {
        return Optional.ofNullable(chunkSigning);
    }

    public void setChunkSigning(ChunkSigning chunkSigning) {
        this.chunkSigning = chunkSigning;
    }

    /** The {@code opc-request-id} this request is answered with, or null outside a request. */
    public String getRequestId() {
        return requestId;
    }

    public void setRequestId(String requestId) {
        this.requestId = requestId;
    }

    /**
     * The tenancy of the current request, or {@code defaultTenancyId} outside a request
     * scope (async workers, startup) or when no tenancy was resolved.
     */
    public static String currentTenancyId(Instance<RequestContext> requestContext,
                                          String defaultTenancyId) {
        if (requestContext != null) {
            try {
                String tenancyId = requestContext.get().getTenancyId();
                if (tenancyId != null) {
                    return tenancyId;
                }
            } catch (ContextNotActiveException ignored) {
                // Outside request scope: fall through to the default.
            }
        }
        return defaultTenancyId;
    }
}
