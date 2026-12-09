package io.floci.oci.services.recovery;

import io.floci.oci.core.common.OciException;
import io.floci.oci.core.common.OciPage;
import jakarta.ws.rs.core.Response;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Request-body parsing and list responses for the Recovery Service. */
final class RecoveryRequests {

    static final Set<String> SORT_ORDERS = Set.of("ASC", "DESC");

    private RecoveryRequests() {
    }

    static Map<String, Object> body(Map<String, Object> body) {
        return body != null ? body : Map.of();
    }

    static String string(Map<String, Object> body, String key) {
        Object value = body.get(key);
        return value == null || value.toString().isBlank() ? null : value.toString();
    }

    static String requireString(Map<String, Object> body, String key) {
        String value = string(body, key);
        if (value == null) {
            throw OciException.missingParameter("Missing required parameter: " + key);
        }
        return value;
    }

    static Map<String, String> freeformTags(Map<String, Object> body) {
        Map<String, Object> tags = map(body, "freeformTags");
        Map<String, String> result = new LinkedHashMap<>();
        if (tags != null) {
            tags.forEach((key, value) -> result.put(key, value == null ? null : value.toString()));
        }
        return result;
    }

    /** A {@code definedTags} or {@code securityAttributes} map: namespace to key to value. */
    static Map<String, Map<String, Object>> nestedTags(Map<String, Object> body, String field) {
        Map<String, Object> tags = map(body, field);
        Map<String, Map<String, Object>> result = new LinkedHashMap<>();
        if (tags != null) {
            tags.forEach((namespace, values) -> result.put(namespace,
                    new LinkedHashMap<>(asMap(values, field + "." + namespace))));
        }
        return result;
    }

    static void requireEnum(String value, Set<String> allowed, String name) {
        if (value != null && !allowed.contains(value)) {
            throw OciException.invalidParameter("Invalid " + name + ": " + value);
        }
    }

    /** An {@code {"items": [...]}} collection, paged with {@code limit} and {@code page}. */
    static Response collection(List<Map<String, Object>> items, Integer limit, String page) {
        OciPage.Page<Map<String, Object>> result = OciPage.paginate(items, limit, page);
        Response.ResponseBuilder builder = Response.ok(Map.of("items", result.items()));
        if (result.hasNextPage()) {
            builder.header(OciPage.OPC_NEXT_PAGE, result.nextPage());
        }
        return builder.build();
    }

    private static Map<String, Object> map(Map<String, Object> body, String key) {
        Object value = body.get(key);
        return value == null ? null : asMap(value, key);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value, String key) {
        if (value instanceof Map<?, ?> map) {
            return (Map<String, Object>) map;
        }
        throw OciException.invalidParameter("Invalid " + key + ": expected an object");
    }
}
