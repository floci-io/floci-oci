package io.floci.oci.services.apigateway;

import io.floci.oci.core.common.OciException;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/**
 * A typed view of a deployment's ApiSpecification (oci-go-sdk/apigateway ApiSpecification): the
 * routes the data plane matches and the policies it enforces. The specification itself is
 * stored and returned as sent; this view only checks what the data plane needs (see
 * {@link AuthPolicyChecks} and {@link RoutePolicies}) and lists the policies floci-oci keeps without enforcing.
 *
 * <p>Route paths follow the RFC 6570 subset the API Gateway docs describe: literal segments,
 * {@code {name}} for one segment and {@code {name*}} as the last segment for the rest of the path.
 * A request goes to the most specific route: segment by segment, a literal beats a parameter and a
 * parameter beats a wildcard (inferred).
 */
final class DeploymentSpec {

    private static final Logger LOG = Logger.getLogger(DeploymentSpec.class);

    static final String HTTP_BACKEND = "HTTP_BACKEND";
    static final String ORACLE_FUNCTIONS_BACKEND = "ORACLE_FUNCTIONS_BACKEND";
    static final String STOCK_RESPONSE_BACKEND = "STOCK_RESPONSE_BACKEND";

    /** The ApiSpecificationRouteBackend discriminators of oci-go-sdk's UnmarshalPolymorphicJSON. */
    static final Set<String> BACKEND_TYPES = Set.of(HTTP_BACKEND, ORACLE_FUNCTIONS_BACKEND, STOCK_RESPONSE_BACKEND,
            "DYNAMIC_ROUTING_BACKEND", "OAUTH2_LOGIN_BACKEND", "OAUTH2_LOGOUT_BACKEND");
    /** ApiSpecificationRouteMethodsEnum. */
    static final Set<String> METHODS = Set.of("ANY", "HEAD", "GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS");

    /** One segment of a route path: a literal, a {@code {param}} or a trailing {@code {param*}}. */
    record Segment(String literal, String param, boolean wildcard) {

        int rank() {
            return literal != null ? 0 : wildcard ? 2 : 1;
        }
    }

    /**
     * @param authorization the route's {@code requestPolicies.authorization}, or null
     */
    record Route(int index, String path, List<Segment> segments, Set<String> methods, Map<String, Object> backend,
                 Map<String, Object> cors, Map<String, Object> authorization, RoutePolicies policies) {

        boolean allows(String method) {
            return methods.contains("ANY") || methods.contains(method.toUpperCase(Locale.ROOT));
        }

        String backendType() {
            return (String) backend.get("type");
        }
    }

    /** The deployment's {@code rateLimiting}: for each client address, or for all of them together. */
    record RateLimit(boolean perClient, int perSecond) {
    }

    /** The route a request matched and the path parameters it captured. */
    record Match(Route route, Map<String, String> pathParams) {
    }

    private static final Comparator<Route> SPECIFICITY = (a, b) -> {
        int shared = Math.min(a.segments().size(), b.segments().size());
        for (int i = 0; i < shared; i++) {
            int byRank = Integer.compare(a.segments().get(i).rank(), b.segments().get(i).rank());
            if (byRank != 0) {
                return byRank;
            }
        }
        // Two routes that both match and differ in length differ by a trailing wildcard that matched
        // nothing, so the shorter, exact one wins.
        int byLength = Integer.compare(a.segments().size(), b.segments().size());
        return byLength != 0 ? byLength : Integer.compare(a.index(), b.index());
    };

    /** The deployment-wide request policies floci-oci enforces. */
    private static final Set<String> ENFORCED_REQUEST_POLICIES = Set.of("cors", "authentication", "rateLimiting");
    /** The route request policies floci-oci enforces. */
    private static final Set<String> ENFORCED_ROUTE_POLICIES = Set.of("cors", "authorization",
            "headerValidations", "queryParameterValidations", "bodyValidation", "headerTransformations",
            "queryParameterTransformations");

    private final List<Route> routes;
    private final Map<String, Object> cors;
    private final Map<String, Object> authentication;
    private final RateLimit rateLimit;
    private final List<String> unenforcedPolicies;

    private DeploymentSpec(List<Route> routes, Map<String, Object> cors, Map<String, Object> authentication,
                           RateLimit rateLimit, List<String> unenforcedPolicies) {
        this.routes = routes;
        this.cors = cors;
        this.authentication = authentication;
        this.rateLimit = rateLimit;
        this.unenforcedPolicies = unenforcedPolicies;
    }

    /**
     * Checks {@code specification} and builds its view. A route without a path or a backend, a
     * backend type outside {@link #BACKEND_TYPES}, an unknown method, or a backend without the field
     * oci-go-sdk marks mandatory is a 400.
     */
    static DeploymentSpec parse(Map<String, Object> specification) {
        return parse(specification, false);
    }

    /**
     * The view of a specification that is already stored. An earlier release kept rate limits, validations and
     * transformations without checking them, so an invalid one is not enforced instead of failing every request.
     */
    static DeploymentSpec stored(Map<String, Object> specification) {
        return parse(specification, true);
    }

    private static DeploymentSpec parse(Map<String, Object> specification, boolean stored) {
        if (specification == null) {
            throw OciException.missingParameter("Missing required parameter: specification");
        }
        Set<String> unenforced = new LinkedHashSet<>();
        Map<String, Object> requestPolicies = ApiGatewayRequests.object(specification.get("requestPolicies"),
                "specification.requestPolicies");
        Map<String, Object> cors = null;
        Map<String, Object> authentication = null;
        RateLimit rateLimit = null;
        if (requestPolicies != null) {
            cors = cors(requestPolicies.get("cors"), "specification.requestPolicies.cors");
            authentication = AuthPolicyChecks.authentication(requestPolicies.get("authentication"),
                    "specification.requestPolicies.authentication", unenforced);
            rateLimit = enforceable(() -> rateLimit(requestPolicies.get("rateLimiting"),
                    "specification.requestPolicies.rateLimiting"), null, stored);
            requestPolicies.forEach((name, value) -> {
                if (!ENFORCED_REQUEST_POLICIES.contains(name) && value != null) {
                    unenforced.add("requestPolicies." + name);
                }
            });
        }
        if (hasEntries(specification.get("loggingPolicies"))) {
            unenforced.add("loggingPolicies");
        }
        List<Route> routes = new ArrayList<>();
        List<?> raw = ApiGatewayRequests.list(specification.get("routes"), "specification.routes");
        if (raw != null) {
            for (int i = 0; i < raw.size(); i++) {
                routes.add(route(i, ApiGatewayRequests.object(raw.get(i), "specification.routes[" + i + "]"),
                        unenforced, stored));
            }
        }
        return new DeploymentSpec(List.copyOf(routes), cors, authentication, rateLimit, List.copyOf(unenforced));
    }

    List<Route> routes() {
        return routes;
    }

    /** The deployment-wide CORS policy, or null. */
    Map<String, Object> cors() {
        return cors;
    }

    /** The deployment's {@code requestPolicies.authentication}, or null. */
    Map<String, Object> authentication() {
        return authentication;
    }

    /** The deployment's {@code requestPolicies.rateLimiting}, or null. */
    RateLimit rateLimit() {
        return rateLimit;
    }

    /** The policies the specification sets that floci-oci stores without enforcing, by their path. */
    List<String> unenforcedPolicies() {
        return unenforcedPolicies;
    }

    /** The most specific route whose path matches {@code path}, whatever its methods. */
    Optional<Match> matchPath(String path) {
        return best(path, routes);
    }

    /** The most specific route whose path matches {@code path} and that allows {@code method}. */
    Optional<Match> match(String path, String method) {
        return best(path, routes.stream().filter(route -> route.allows(method)).toList());
    }

    /** The route's CORS policy, or the deployment's when the route sets none. */
    Map<String, Object> corsFor(Route route) {
        return route != null && route.cors() != null ? route.cors() : cors;
    }

    private static Optional<Match> best(String path, List<Route> candidates) {
        List<String> segments = segments(path);
        return candidates.stream()
                .filter(route -> capture(route, segments) != null)
                .min(SPECIFICITY)
                .map(route -> new Match(route, capture(route, segments)));
    }

    /** The path parameters {@code route} captures from {@code segments}, or null when it does not match. */
    private static Map<String, String> capture(Route route, List<String> segments) {
        Map<String, String> params = new LinkedHashMap<>();
        List<Segment> pattern = route.segments();
        for (int i = 0; i < pattern.size(); i++) {
            Segment segment = pattern.get(i);
            if (segment.wildcard()) {
                params.put(segment.param(), String.join("/", segments.subList(Math.min(i, segments.size()),
                        segments.size())));
                return params;
            }
            if (i >= segments.size()) {
                return null;
            }
            if (segment.literal() != null) {
                if (!segment.literal().equals(segments.get(i))) {
                    return null;
                }
            } else {
                params.put(segment.param(), segments.get(i));
            }
        }
        return segments.size() == pattern.size() ? params : null;
    }

    static List<String> segments(String path) {
        List<String> segments = new ArrayList<>();
        for (String segment : path.split("/")) {
            if (!segment.isEmpty()) {
                segments.add(segment);
            }
        }
        return segments;
    }

    private static Route route(int index, Map<String, Object> route, Set<String> unenforced, boolean stored) {
        String name = "specification.routes[" + index + "]";
        Object path = route.get("path");
        if (!(path instanceof String routePath) || routePath.isBlank()) {
            throw OciException.missingParameter("Missing required parameter: " + name + ".path");
        }
        if (!routePath.startsWith("/")) {
            throw OciException.invalidParameter(name + ".path must start with /: " + routePath);
        }
        List<Segment> segments = pattern(routePath, name);
        Map<String, Object> backend = ApiGatewayRequests.object(route.get("backend"), name + ".backend");
        if (backend == null) {
            throw OciException.missingParameter("Missing required parameter: " + name + ".backend");
        }
        requireBackend(backend, name + ".backend");
        Set<String> methods = new LinkedHashSet<>();
        List<?> rawMethods = ApiGatewayRequests.list(route.get("methods"), name + ".methods");
        if (rawMethods != null) {
            for (Object method : rawMethods) {
                if (!(method instanceof String verb) || !METHODS.contains(verb)) {
                    throw OciException.invalidParameter("Invalid " + name + ".methods: " + method);
                }
                methods.add(verb);
            }
        }
        if (methods.isEmpty()) {
            // A route that lists no methods accepts every method (inferred).
            methods.add("ANY");
        }
        Map<String, Object> cors = null;
        Map<String, Object> authorization = null;
        Map<String, Object> requestPolicies = ApiGatewayRequests.object(route.get("requestPolicies"),
                name + ".requestPolicies");
        if (requestPolicies != null) {
            cors = cors(requestPolicies.get("cors"), name + ".requestPolicies.cors");
            authorization = AuthPolicyChecks.authorization(requestPolicies.get("authorization"),
                    name + ".requestPolicies.authorization");
            requestPolicies.forEach((policy, value) -> {
                if (!ENFORCED_ROUTE_POLICIES.contains(policy) && value != null) {
                    unenforced.add("routes[" + index + "].requestPolicies." + policy);
                }
            });
        }
        Map<String, Object> responsePolicies = ApiGatewayRequests.object(route.get("responsePolicies"),
                name + ".responsePolicies");
        if (responsePolicies != null && responsePolicies.get("responseCacheStore") != null) {
            unenforced.add("routes[" + index + "].responsePolicies.responseCacheStore");
        }
        if (hasEntries(route.get("loggingPolicies"))) {
            unenforced.add("routes[" + index + "].loggingPolicies");
        }
        return new Route(index, routePath, segments, Set.copyOf(methods), backend, cors, authorization,
                enforceable(() -> RoutePolicies.parse(requestPolicies, responsePolicies, name), RoutePolicies.NONE,
                        stored));
    }

    private static <T> T enforceable(Supplier<T> policy, T none, boolean stored) {
        try {
            return policy.get();
        } catch (OciException e) {
            if (!stored) {
                throw e;
            }
            LOG.warnv("API Gateway does not enforce an invalid stored policy: {0}", e.getMessage());
            return none;
        }
    }

    private static List<Segment> pattern(String path, String name) {
        List<String> parts = segments(path);
        List<Segment> segments = new ArrayList<>();
        for (int i = 0; i < parts.size(); i++) {
            String part = parts.get(i);
            if (part.startsWith("{") && part.endsWith("}") && part.length() > 2) {
                String param = part.substring(1, part.length() - 1);
                boolean wildcard = param.endsWith("*");
                if (wildcard) {
                    param = param.substring(0, param.length() - 1);
                    if (i != parts.size() - 1) {
                        throw OciException.invalidParameter(name + ".path may only end with a wildcard: " + path);
                    }
                }
                if (param.isEmpty() || param.contains("{") || param.contains("}")) {
                    throw OciException.invalidParameter("Invalid " + name + ".path: " + path);
                }
                segments.add(new Segment(null, param, wildcard));
            } else if (part.contains("{") || part.contains("}")) {
                throw OciException.invalidParameter(name + ".path parameters must be whole segments: " + path);
            } else {
                segments.add(new Segment(part, null, false));
            }
        }
        return List.copyOf(segments);
    }

    private static void requireBackend(Map<String, Object> backend, String name) {
        Object type = backend.get("type");
        if (!(type instanceof String backendType)) {
            throw OciException.missingParameter("Missing required parameter: " + name + ".type");
        }
        if (!BACKEND_TYPES.contains(backendType)) {
            throw OciException.invalidParameter("Invalid " + name + ".type: " + backendType);
        }
        switch (backendType) {
            case HTTP_BACKEND -> requireText(backend, "url", name);
            case ORACLE_FUNCTIONS_BACKEND -> requireText(backend, "functionId", name);
            case STOCK_RESPONSE_BACKEND -> {
                if (!(backend.get("status") instanceof Integer status) || status < 100 || status > 599) {
                    throw OciException.invalidParameter(name + ".status must be an HTTP status code");
                }
                if (backend.get("body") != null && !(backend.get("body") instanceof String)) {
                    throw OciException.invalidParameter(name + ".body must be a string");
                }
                ApiGatewayRequests.list(backend.get("headers"), name + ".headers");
            }
            default -> {
                // DYNAMIC_ROUTING and OAUTH2 backends are stored as sent; the data plane answers 501.
            }
        }
    }

    private static void requireText(Map<String, Object> backend, String field, String name) {
        if (!(backend.get(field) instanceof String value) || value.isBlank()) {
            throw OciException.missingParameter("Missing required parameter: " + name + "." + field);
        }
    }

    private static Map<String, Object> cors(Object value, String name) {
        Map<String, Object> cors = ApiGatewayRequests.object(value, name);
        if (cors != null && !(cors.get("allowedOrigins") instanceof List<?>)) {
            throw OciException.missingParameter("Missing required parameter: " + name + ".allowedOrigins");
        }
        return cors;
    }

    private static RateLimit rateLimit(Object value, String name) {
        Map<String, Object> policy = ApiGatewayRequests.object(value, name);
        if (policy == null) {
            return null;
        }
        String key = ApiGatewayRequests.string(policy, "rateKey");
        if (key == null || policy.get("rateInRequestsPerSecond") == null) {
            throw OciException.missingParameter("Missing required parameter: " + name
                    + (key == null ? ".rateKey" : ".rateInRequestsPerSecond"));
        }
        ApiGatewayRequests.requireEnum(key, Set.of("CLIENT_IP", "TOTAL"), name + ".rateKey");
        if (!(policy.get("rateInRequestsPerSecond") instanceof Integer perSecond) || perSecond < 1) {
            throw OciException.invalidParameter(name + ".rateInRequestsPerSecond must be a positive integer");
        }
        return new RateLimit("CLIENT_IP".equals(key), perSecond);
    }

    private static boolean hasEntries(Object value) {
        return value instanceof Map<?, ?> map && map.values().stream().anyMatch(entry -> entry != null);
    }
}
