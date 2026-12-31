package io.floci.oci.services.apigateway;

import io.floci.oci.core.common.OciException;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

/**
 * A HeaderTransformationPolicy or QueryParameterTransformationPolicy of oci-go-sdk/apigateway: renames, then sets,
 * then the filter, since "the gateway applies filters after other transformations, so any headers set or renamed must
 * also be listed here when using an ALLOW type policy". Header names match without regard to case, query parameter
 * names with it.
 *
 * @see <a href="https://docs.oracle.com/en-us/iaas/Content/APIGateway/Tasks/apigatewaymodifyingresponsesrequests.htm">
 *      Transforming Incoming Requests and Outgoing Responses</a>
 */
final class Transformation {

    /** Changes nothing. */
    static final Transformation NONE = new Transformation(Map.of(), List.of(), null, Set.of(), Set.of(), true);

    /** The request column of Oracle's Protected Request Headers and Response Headers. */
    static final Set<String> PROTECTED_REQUEST_HEADERS = Set.of("cdn-loop", "connection", "content-length", "cookie",
            "except", "keep-alive", "opc-request-id", "origin", "proxy-authorization", "te", "transfer-encoding",
            "upgrade", "x-forwarded-for", "x-real-ip");
    /** The response column of the same table. */
    static final Set<String> PROTECTED_RESPONSE_HEADERS = Set.of("access-control-allow-credentials",
            "access-control-allow-headers", "access-control-allow-methods", "access-control-allow-origin",
            "access-control-expose-headers", "access-control-max-age", "connection", "content-length", "except",
            "keep-alive", "opc-request-id", "proxy-authenticate", "public-key-pins", "retry-after",
            "strict-transport-security", "te", "trailers", "transfer-encoding", "upgrade", "x-content-type-options",
            "x-frame-options", "x-xss-protection");

    private static final String OVERWRITE = "OVERWRITE";
    private static final String APPEND = "APPEND";
    private static final String SKIP = "SKIP";
    private static final String ALLOW = "ALLOW";
    private static final String BLOCK = "BLOCK";
    private static final int MAX_CHANGED = 20;
    private static final int MAX_VALUES = 10;

    private static final Pattern HEADER_NAME = Pattern.compile("[!#$%&'*+.^_`|~0-9A-Za-z-]+");
    private static final Pattern INVALID_HEADER_VALUE = Pattern.compile("[\\x00-\\x08\\x0A-\\x1F\\x7F]");

    private record SetItem(String name, List<String> values, String ifExists) {
    }

    private final Map<String, String> renames;
    private final List<SetItem> sets;
    private final String filterType;
    private final Set<String> filtered;
    private final Set<String> protectedNames;
    private final boolean caseSensitive;

    private Transformation(Map<String, String> renames, List<SetItem> sets, String filterType, Set<String> filtered,
                           Set<String> protectedNames, boolean caseSensitive) {
        this.renames = renames;
        this.sets = sets;
        this.filterType = filterType;
        this.filtered = filtered;
        this.protectedNames = protectedNames;
        this.caseSensitive = caseSensitive;
    }

    static Transformation requestHeaders(Object policy, String name) {
        return parse(policy, name, "Headers", 50, PROTECTED_REQUEST_HEADERS, false);
    }

    static Transformation responseHeaders(Object policy, String name) {
        return parse(policy, name, "Headers", 20, PROTECTED_RESPONSE_HEADERS, false);
    }

    static Transformation queryParameters(Object policy, String name) {
        return parse(policy, name, "QueryParameters", 50, Set.of(), true);
    }

    /** Checks the mandatory fields, the enums and the documented limits: a 400 for a policy that breaks one. */
    private static Transformation parse(Object value, String name, String kind, int maxFiltered,
                                        Set<String> protectedNames, boolean caseSensitive) {
        Map<String, Object> policy = ApiGatewayRequests.object(value, name);
        if (policy == null) {
            return NONE;
        }
        Names used = new Names(protectedNames, caseSensitive);
        Map<String, String> renames = new LinkedHashMap<>();
        String renameName = name + ".rename" + kind;
        for (Map<String, Object> item : items(policy.get("rename" + kind), renameName, MAX_CHANGED)) {
            renames.put(used.add(item, "from", renameName), used.add(item, "to", renameName));
        }
        List<SetItem> sets = new ArrayList<>();
        String setName = name + ".set" + kind;
        for (Map<String, Object> item : items(policy.get("set" + kind), setName, MAX_CHANGED)) {
            sets.add(setItem(item, used.add(item, "name", setName), setName));
        }
        String filterName = name + ".filter" + kind;
        Map<String, Object> filter = ApiGatewayRequests.object(policy.get("filter" + kind), filterName);
        String filterType = null;
        Set<String> filtered = new HashSet<>();
        if (filter != null) {
            filterType = text(filter, "type", filterName);
            ApiGatewayRequests.requireEnum(filterType, Set.of(ALLOW, BLOCK), filterName + ".type");
            for (Map<String, Object> item : items(filter, filterName, maxFiltered)) {
                String filteredName = BLOCK.equals(filterType) ? used.add(item, "name", filterName)
                        : text(item, "name", filterName + ".items");
                filtered.add(caseSensitive ? filteredName : filteredName.toLowerCase(Locale.ROOT));
            }
        }
        return new Transformation(renames, sets, filterType, filtered, protectedNames, caseSensitive);
    }

    private static SetItem setItem(Map<String, Object> item, String name, String policy) {
        List<?> raw = ApiGatewayRequests.list(item.get("values"), policy + ".items.values");
        if (raw == null || raw.isEmpty()) {
            throw OciException.missingParameter("Missing required parameter: " + policy + ".items.values");
        }
        if (raw.size() > MAX_VALUES || !raw.stream().allMatch(String.class::isInstance)) {
            throw OciException.invalidParameter(policy + ".items.values must hold up to " + MAX_VALUES + " strings");
        }
        String ifExists = item.get("ifExists") == null ? OVERWRITE : String.valueOf(item.get("ifExists"));
        ApiGatewayRequests.requireEnum(ifExists, Set.of(OVERWRITE, APPEND, SKIP), policy + ".items.ifExists");
        return new SetItem(name, raw.stream().map(String.class::cast).toList(), ifExists);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> items(Object value, String name, int max) {
        Map<String, Object> policy = ApiGatewayRequests.object(value, name);
        if (policy == null) {
            return List.of();
        }
        List<?> items = ApiGatewayRequests.list(policy.get("items"), name + ".items");
        if (items == null) {
            throw OciException.missingParameter("Missing required parameter: " + name + ".items");
        }
        if (items.size() > max) {
            throw OciException.invalidParameter(name + ".items must hold at most " + max + " items");
        }
        return items.stream().map(item -> ApiGatewayRequests.object(item == null ? "" : item, name + ".items"))
                .toList();
    }

    private static String text(Map<String, Object> item, String field, String name) {
        if (!(item.get(field) instanceof String text) || text.isBlank()) {
            throw OciException.missingParameter("Missing required parameter: " + name + "." + field);
        }
        return text;
    }

    /** The names a policy changes: each may appear once, ALLOW lists aside, and none may be protected. */
    private record Names(Set<String> protectedNames, boolean caseSensitive, Set<String> used) {

        Names(Set<String> protectedNames, boolean caseSensitive) {
            this(protectedNames, caseSensitive, new HashSet<>());
        }

        String add(Map<String, Object> item, String field, String policy) {
            String name = text(item, field, policy + ".items");
            String key = caseSensitive ? name : name.toLowerCase(Locale.ROOT);
            if (protectedNames.contains(key)) {
                throw OciException.invalidParameter(policy + " cannot change the protected header " + name);
            }
            if (!used.add(key)) {
                throw OciException.invalidParameter(name + " is in more than one transformation: " + policy);
            }
            return name;
        }
    }

    boolean isEmpty() {
        return renames.isEmpty() && sets.isEmpty() && filterType == null;
    }

    /**
     * The transformed copy of {@code original}.
     *
     * @param resolve puts the values of the context variables into a value of {@code set}
     */
    Map<String, List<String>> apply(Map<String, List<String>> original, UnaryOperator<String> resolve) {
        if (isEmpty()) {
            return original;
        }
        Map<String, List<String>> result = caseSensitive ? new LinkedHashMap<>()
                : new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        result.putAll(original);
        renames.forEach((from, to) -> {
            if (valid(to, "")) {
                List<String> values = result.remove(from);
                if (values != null) {
                    result.put(to, values);
                }
            }
        });
        for (SetItem item : sets) {
            set(result, item, item.values().stream().map(resolve).toList());
        }
        if (filterType != null) {
            result.keySet().removeIf(name -> {
                String key = caseSensitive ? name : name.toLowerCase(Locale.ROOT);
                return !protectedNames.contains(key) && filtered.contains(key) == BLOCK.equals(filterType);
            });
        }
        return result;
    }

    private void set(Map<String, List<String>> result, SetItem item, List<String> values) {
        List<String> present = result.get(item.name());
        if (!values.stream().allMatch(value -> valid(item.name(), value))
                || present != null && SKIP.equals(item.ifExists())) {
            return;
        }
        List<String> all = new ArrayList<>();
        if (present != null && APPEND.equals(item.ifExists())) {
            all.addAll(present);
        }
        all.addAll(values);
        result.put(item.name(), all);
    }

    /** "If a transformation will result in an invalid header or query parameter, the policy is ignored." */
    private boolean valid(String name, String value) {
        return caseSensitive || HEADER_NAME.matcher(name).matches() && !INVALID_HEADER_VALUE.matcher(value).find();
    }

    /** {@code response} with its headers transformed. */
    Response.ResponseBuilder apply(Response.ResponseBuilder response, ContextTables tables) {
        if (isEmpty()) {
            return response;
        }
        Response built = response.build();
        MultivaluedMap<String, String> headers = built.getStringHeaders();
        Response.ResponseBuilder transformed = Response.fromResponse(built).replaceAll(null);
        apply(headers, tables::substitute)
                .forEach((name, values) -> values.forEach(value -> transformed.header(name, value)));
        return transformed;
    }
}
