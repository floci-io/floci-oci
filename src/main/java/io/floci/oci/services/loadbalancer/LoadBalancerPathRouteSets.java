package io.floci.oci.services.loadbalancer;

import io.floci.oci.core.common.OciException;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * Path route sets, checked and normalized into their wire shape (oci-go-sdk/loadbalancer
 * {@code PathRouteSet}, {@code PathRoute}, {@code PathMatchType}), together with the priority
 * path matcher shared with redirect rules.
 */
final class LoadBalancerPathRouteSets {

    static final String EXACT_MATCH = "EXACT_MATCH";
    static final String FORCE_LONGEST_PREFIX_MATCH = "FORCE_LONGEST_PREFIX_MATCH";
    static final String PREFIX_MATCH = "PREFIX_MATCH";
    static final String SUFFIX_MATCH = "SUFFIX_MATCH";
    static final List<String> MATCH_TYPES = List.of(EXACT_MATCH, FORCE_LONGEST_PREFIX_MATCH, PREFIX_MATCH,
            SUFFIX_MATCH);
    static final int MAX_ROUTES_PER_SET = 20;

    private LoadBalancerPathRouteSets() {
    }

    /** A path route in its immutable data-plane form. */
    record CompiledRoute(String path, String matchType, String backendSetName) {
    }

    /** Parses and validates CreatePathRouteSetDetails, UpdatePathRouteSetDetails or PathRouteSetDetails. */
    static List<Map<String, Object>> pathRoutes(Map<String, Object> details, Set<String> backendSets, String prefix) {
        Object rawRoutes = details.get("pathRoutes");
        if (rawRoutes == null) {
            throw OciException.missingParameter("Missing required parameter: " + prefix + "pathRoutes");
        }
        if (!(rawRoutes instanceof Collection<?> items)) {
            throw OciException.invalidParameter("Invalid " + prefix + "pathRoutes: expected a list");
        }
        List<Map<String, Object>> routes = new ArrayList<>();
        for (Object item : items) {
            routes.add(pathRoute(LoadBalancerService.asMap(item, prefix + "pathRoutes"), backendSets,
                    prefix + "pathRoutes."));
        }
        if (routes.size() > MAX_ROUTES_PER_SET) {
            throw OciException.limitExceeded("A path route set can have up to " + MAX_ROUTES_PER_SET + " path routes");
        }
        return routes;
    }

    private static Map<String, Object> pathRoute(Map<String, Object> details, Set<String> backendSets, String prefix) {
        String path = LoadBalancerService.string(details, "path");
        if (path == null) {
            throw OciException.missingParameter("Missing required parameter: " + prefix + "path");
        }
        if (path.contains("*")) {
            throw OciException.invalidParameter("Invalid " + prefix + "path: asterisks are not allowed in path routes");
        }
        Map<String, Object> matchTypeObject = LoadBalancerService.map(details, "pathMatchType");
        if (matchTypeObject == null) {
            throw OciException.missingParameter("Missing required parameter: " + prefix + "pathMatchType");
        }
        String matchType = LoadBalancerService.string(matchTypeObject, "matchType");
        if (matchType == null) {
            throw OciException.missingParameter("Missing required parameter: " + prefix + "pathMatchType.matchType");
        }
        if (!MATCH_TYPES.contains(matchType)) {
            throw OciException.invalidParameter("Invalid " + prefix + "pathMatchType.matchType: " + matchType
                    + "; expected one of " + MATCH_TYPES);
        }
        String backendSetName = LoadBalancerService.string(details, "backendSetName");
        if (backendSetName == null) {
            throw OciException.missingParameter("Missing required parameter: " + prefix + "backendSetName");
        }
        if (!backendSets.contains(backendSetName)) {
            throw OciException.invalidParameter("Path route: backend set " + backendSetName
                    + " does not exist in this load balancer");
        }
        Map<String, Object> pathMatchType = new LinkedHashMap<>();
        pathMatchType.put("matchType", matchType);
        Map<String, Object> wire = new LinkedHashMap<>();
        wire.put("path", path);
        wire.put("pathMatchType", pathMatchType);
        wire.put("backendSetName", backendSetName);
        return wire;
    }

    @SuppressWarnings("unchecked")
    static List<CompiledRoute> compile(List<Map<String, Object>> pathRoutes) {
        if (pathRoutes == null || pathRoutes.isEmpty()) {
            return List.of();
        }
        List<CompiledRoute> compiled = new ArrayList<>(pathRoutes.size());
        for (Map<String, Object> route : pathRoutes) {
            String path = (String) route.get("path");
            String matchType = (String) ((Map<String, Object>) route.get("pathMatchType")).get("matchType");
            String backendSetName = (String) route.get("backendSetName");
            compiled.add(new CompiledRoute(path, matchType, backendSetName));
        }
        return List.copyOf(compiled);
    }

    static Optional<CompiledRoute> match(List<CompiledRoute> routes, String path) {
        if (routes.isEmpty()) {
            return Optional.empty();
        }
        return matchPath(routes, CompiledRoute::path, CompiledRoute::matchType, path, true);
    }

    /**
     * Picks the winning path rule by OCI priority: EXACT_MATCH, then longest FORCE_LONGEST_PREFIX_MATCH,
     * then first PREFIX_MATCH or SUFFIX_MATCH in rule order.
     */
    static <T> Optional<T> matchPath(List<T> rules, Function<T, String> patternOf, Function<T, String> matchTypeOf,
                                     String path, boolean caseInsensitive) {
        String target = caseInsensitive ? path.toLowerCase(Locale.ROOT) : path;
        T longest = null;
        int longestLength = -1;
        T first = null;
        for (T rule : rules) {
            String rawPattern = patternOf.apply(rule);
            String expected = caseInsensitive ? rawPattern.toLowerCase(Locale.ROOT) : rawPattern;
            switch (matchTypeOf.apply(rule)) {
                case EXACT_MATCH -> {
                    if (target.equals(expected)) {
                        return Optional.of(rule);
                    }
                }
                case FORCE_LONGEST_PREFIX_MATCH -> {
                    if (target.startsWith(expected) && expected.length() > longestLength) {
                        longest = rule;
                        longestLength = expected.length();
                    }
                }
                case PREFIX_MATCH -> first = first == null && target.startsWith(expected) ? rule : first;
                default -> first = first == null && target.endsWith(expected) ? rule : first;
            }
        }
        return Optional.ofNullable(longest != null ? longest : first);
    }

    /** Every backend set referenced by the routes of a path route set. */
    static Set<String> backendSetNames(List<Map<String, Object>> pathRoutes) {
        if (pathRoutes == null || pathRoutes.isEmpty()) {
            return Set.of();
        }
        Set<String> names = new LinkedHashSet<>();
        for (Map<String, Object> route : pathRoutes) {
            Object backendSetName = route.get("backendSetName");
            if (backendSetName instanceof String name) {
                names.add(name);
            }
        }
        return names;
    }
}
