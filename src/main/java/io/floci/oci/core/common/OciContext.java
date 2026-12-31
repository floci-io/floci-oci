package io.floci.oci.core.common;

import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.auth.AuthContext;
import io.floci.oci.core.auth.ChunkSigning;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.ContextNotActiveException;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;

import java.util.Optional;

/**
 * The tenancy, region and realm a request runs in, falling back to the configured defaults
 * outside a request scope (startup, unit tests).
 *
 * <p>The realm follows the region: a region in the SDK table carries its own realm, so
 * {@code uk-gov-london-1} mints {@code oc4} OCIDs whatever {@code default-realm} says.
 * {@code default-realm} only applies to regions the table does not know.
 */
@ApplicationScoped
public class OciContext {

    private final EmulatorConfig config;
    private final Instance<RequestContext> requestContext;

    @Inject
    public OciContext(EmulatorConfig config, Instance<RequestContext> requestContext) {
        this.config = config;
        this.requestContext = requestContext;
    }

    /** A context that always answers with the configured defaults. */
    public static OciContext fromConfig(EmulatorConfig config) {
        return new OciContext(config, null);
    }

    public String tenancyId() {
        return RequestContext.currentTenancyId(requestContext, config.defaultTenancyId());
    }

    /**
     * The user OCID from the request's signing key, or the tenancy OCID for unsigned requests
     * and outside a request scope, where no user is known.
     */
    public String userIdOrTenancy() {
        if (requestContext != null) {
            try {
                String userId = requestContext.get().getUserId();
                if (userId != null) {
                    return userId;
                }
            } catch (ContextNotActiveException ignored) {
                // Outside request scope: fall through to the tenancy.
            }
        }
        return tenancyId();
    }

    /** Whether the request's signature was verified; false outside a request scope. */
    public boolean callerVerified() {
        if (requestContext == null) {
            return false;
        }
        try {
            return requestContext.get().getCaller().map(AuthContext::verified).orElse(false);
        } catch (ContextNotActiveException ignored) {
            // Outside request scope nothing was signed.
            return false;
        }
    }

    /** The chunk signing of a verified signed streaming S3 upload; empty otherwise and outside a request scope. */
    public Optional<ChunkSigning> chunkSigning() {
        if (requestContext == null) {
            return Optional.empty();
        }
        try {
            return requestContext.get().getChunkSigning();
        } catch (ContextNotActiveException ignored) {
            // Outside request scope nothing was signed.
            return Optional.empty();
        }
    }

    /** The region the request addresses, e.g. {@code us-ashburn-1}. */
    public String region() {
        if (requestContext != null) {
            try {
                String region = requestContext.get().getRegion();
                if (region != null) {
                    return region;
                }
            } catch (ContextNotActiveException ignored) {
                // Outside request scope: fall through to the default.
            }
        }
        return config.defaultRegion();
    }

    /**
     * The base of URLs handed back to the client, such as a queue's {@code messagesEndpoint}:
     * the regional host the request addressed, else the configured effective base URL.
     */
    public String baseUrl() {
        if (requestContext != null) {
            try {
                String baseUrl = requestContext.get().getBaseUrl();
                if (baseUrl != null) {
                    return baseUrl;
                }
            } catch (ContextNotActiveException ignored) {
                // Outside request scope: fall through to the configured URL.
            }
        }
        return config.effectiveBaseUrl();
    }

    /** The {@code opc-request-id} of the request, or a new one outside a request. */
    public String requestId() {
        if (requestContext != null) {
            try {
                String requestId = requestContext.get().getRequestId();
                if (requestId != null) {
                    return requestId;
                }
            } catch (ContextNotActiveException ignored) {
                // Outside request scope: background work gets an id of its own.
            }
        }
        return OpcRequestIdFilter.newRequestId();
    }

    /** The region segment of regional OCIDs, e.g. {@code iad}. */
    public String regionCode() {
        return Regions.code(region());
    }

    public String realm() {
        return realmOf(region());
    }

    public String realmOf(String region) {
        return Regions.byName(region).map(Regions.Region::realm).orElse(config.defaultRealm());
    }
}
