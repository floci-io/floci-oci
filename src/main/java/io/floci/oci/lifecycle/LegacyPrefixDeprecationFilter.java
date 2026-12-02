package io.floci.oci.lifecycle;

import jakarta.ws.rs.Path;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.ext.Provider;
import org.jboss.logging.Logger;

import java.lang.reflect.Method;
import java.util.Optional;
import java.util.Set;
import java.util.StringJoiner;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Logs one deprecation warning per {@code /_floci-oci/*} route per process, naming its {@code /_floci}
 * replacement. The request is served unchanged.
 *
 * <p>Warnings are keyed by the matched route template (resource class and method {@code @Path}), not by the raw
 * request path, so path parameters and matrix parameters ({@code /_floci-oci/health;x=1}) cannot grow the set of
 * warned keys: it stays bounded by the number of routes. When no route information is available the key falls
 * back to the request path with matrix parameters and empty segments removed.
 *
 * <p>The OKE token webhook is the exception: k3s calls it on every request and the path is fixed in clusters
 * users already created, so it stays silent until it is removed in an emulator major release.
 */
@Provider
public class LegacyPrefixDeprecationFilter implements ContainerRequestFilter {

    private static final Logger LOG = Logger.getLogger(LegacyPrefixDeprecationFilter.class);
    static final String LEGACY_PREFIX = "_floci-oci";
    private static final String OKE_TOKEN_WEBHOOK = LEGACY_PREFIX + "/oke/token-webhook/";

    @Context
    ResourceInfo resourceInfo;

    private final Set<String> warned = ConcurrentHashMap.newKeySet();

    @Override
    public void filter(ContainerRequestContext requestContext) {
        String path = normalize(requestContext.getUriInfo().getPath());
        Optional<String> replacement = replacement(path);
        if (replacement.isPresent() && warned.add(routeKey().orElse(path))) {
            LOG.warnv("{0} is deprecated and will be removed in a future floci-oci release; use {1}",
                    path, replacement.get());
        }
    }

    /** The matched route's path template, or empty when route information is unavailable. */
    private Optional<String> routeKey() {
        if (resourceInfo == null) {
            return Optional.empty();
        }
        Class<?> resourceClass = resourceInfo.getResourceClass();
        Method method = resourceInfo.getResourceMethod();
        if (resourceClass == null || method == null) {
            return Optional.empty();
        }
        Path classPath = resourceClass.getAnnotation(Path.class);
        Path methodPath = method.getAnnotation(Path.class);
        return Optional.of((classPath == null ? "" : classPath.value()) + "|"
                + (methodPath == null ? "" : methodPath.value()));
    }

    /** The path with matrix parameters and empty segments removed, always starting with {@code /}. */
    static String normalize(String path) {
        StringJoiner normalized = new StringJoiner("/", "/", "");
        for (String segment : path.split("/")) {
            int matrix = segment.indexOf(';');
            String bare = matrix >= 0 ? segment.substring(0, matrix) : segment;
            if (!bare.isEmpty()) {
                normalized.add(bare);
            }
        }
        return normalized.toString();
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
