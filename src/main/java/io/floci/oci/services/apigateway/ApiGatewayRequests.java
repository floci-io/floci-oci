package io.floci.oci.services.apigateway;

import io.floci.oci.core.common.OciException;
import io.floci.oci.core.common.OciPage;
import jakarta.ws.rs.core.Response;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Request-body readers and list responses shared by the API Gateway controllers. */
final class ApiGatewayRequests {

    static final String WORK_REQUEST_ID = "opc-work-request-id";
    static final Set<String> SORT_ORDERS = Set.of("ASC", "DESC");
    static final Set<String> SORT_FIELDS = Set.of("timeCreated", "displayName");

    private ApiGatewayRequests() {
    }

    static Map<String, Object> body(Map<String, Object> body) {
        return body != null ? body : Map.of();
    }

    static String string(Map<String, Object> body, String key) {
        Object value = body.get(key);
        if (value == null) {
            return null;
        }
        if (!(value instanceof String text)) {
            throw OciException.invalidParameter(key + " must be a string");
        }
        return text.isBlank() ? null : text;
    }

    /** The boolean {@code key} of {@code body}, false when it is not set. */
    static boolean flag(Map<String, Object> body, String key, String name) {
        Object value = body.get(key);
        if (value != null && !(value instanceof Boolean)) {
            throw OciException.invalidParameter(name + "." + key + " must be a boolean");
        }
        return Boolean.TRUE.equals(value);
    }

    static String requireString(Map<String, Object> body, String key) {
        String value = string(body, key);
        if (value == null) {
            throw OciException.missingParameter("Missing required parameter: " + key);
        }
        return value;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> object(Object value, String name) {
        if (value == null) {
            return null;
        }
        if (!(value instanceof Map<?, ?> map)) {
            throw OciException.invalidParameter(name + " must be an object");
        }
        return (Map<String, Object>) map;
    }

    static List<?> list(Object value, String name) {
        if (value == null) {
            return null;
        }
        if (!(value instanceof List<?> items)) {
            throw OciException.invalidParameter(name + " must be a list");
        }
        return items;
    }

    @SuppressWarnings("unchecked")
    static Map<String, String> freeformTags(Map<String, Object> body) {
        Map<String, Object> tags = object(body.get("freeformTags"), "freeformTags");
        if (tags == null) {
            return null;
        }
        for (Object value : tags.values()) {
            if (!(value instanceof String)) {
                throw OciException.invalidParameter("freeformTags values must be strings");
            }
        }
        return new LinkedHashMap<>((Map<String, String>) (Map<?, ?>) tags);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Map<String, Object>> definedTags(Map<String, Object> body) {
        Map<String, Object> tags = object(body.get("definedTags"), "definedTags");
        if (tags == null) {
            return null;
        }
        Map<String, Map<String, Object>> copy = new LinkedHashMap<>();
        tags.forEach((namespace, values) -> copy.put(namespace,
                new LinkedHashMap<>(object(values, "definedTags." + namespace))));
        return copy;
    }

    static void requireEnum(String value, Set<String> allowed, String name) {
        if (value != null && !allowed.contains(value)) {
            throw OciException.invalidParameter("Invalid " + name + ": " + value);
        }
    }

    /** A {@code {"items": [...]}} collection, paged with {@code limit} and {@code page}. */
    static Response collection(List<Map<String, Object>> items, Integer limit, String page) {
        OciPage.Page<Map<String, Object>> result = OciPage.paginate(items, limit, page);
        Response.ResponseBuilder builder = Response.ok(Map.of("items", result.items()));
        if (result.hasNextPage()) {
            builder.header(OciPage.OPC_NEXT_PAGE, result.nextPage());
        }
        return builder.build();
    }
}
