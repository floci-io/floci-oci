package io.floci.oci.lifecycle;

import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.ext.Provider;
import org.jboss.logging.Logger;

import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Logs one deprecation warning per {@code /_floci-oci/*} path per process, naming its {@code /_floci}
 * replacement. The request is served unchanged. It runs after matching, so only paths that answer warn, which
 * keeps the set of warned paths as small as the set of routes.
 *
 * <p>The OKE token webhook is the exception: k3s calls it on every request and the path is fixed in clusters
 * users already created, so it stays silent until it is removed in an emulator major release.
 */
@Provider
public class LegacyPrefixDeprecationFilter implements ContainerRequestFilter {

    private static final Logger LOG = Logger.getLogger(LegacyPrefixDeprecationFilter.class);
    static final String LEGACY_PREFIX = "_floci-oci";
    private static final String OKE_TOKEN_WEBHOOK = LEGACY_PREFIX + "/oke/token-webhook/";

    private final Set<String> warned = ConcurrentHashMap.newKeySet();

    @Override
    public void filter(ContainerRequestContext requestContext) {
        String path = requestContext.getUriInfo().getPath();
        Optional<String> replacement = replacement(path);
        if (replacement.isPresent() && warned.add(path)) {
            LOG.warnv("{0} is deprecated and will be removed in a future floci-oci release; use {1}",
                    path, replacement.get());
        }
    }

    /** The {@code /_floci} path that replaces a deprecated {@code /_floci-oci} one, or empty when it is not deprecated. */
    static Optional<String> replacement(String path) {
        String relative = path.startsWith("/") ? path.substring(1) : path;
        if (relative.startsWith(OKE_TOKEN_WEBHOOK)) {
            return Optional.empty();
        }
        if (relative.equals(LEGACY_PREFIX) || relative.startsWith(LEGACY_PREFIX + "/")) {
            return Optional.of("/_floci" + relative.substring(LEGACY_PREFIX.length()));
        }
        return Optional.empty();
    }
}
