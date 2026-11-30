package io.floci.oci.services.compute;

import io.floci.oci.core.common.OciException;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Reads the JSON bodies of Compute requests, refusing a field of the wrong type with a 400. */
final class ComputeRequests {

    private ComputeRequests() {
    }

    static String string(Map<String, Object> body, String key) {
        if (body == null) {
            return null;
        }
        Object value = body.get(key);
        if (value == null) {
            return null;
        }
        if (!(value instanceof String text)) {
            throw OciException.invalidParameter(key + " must be a string");
        }
        return text;
    }

    static String requireString(Map<String, Object> body, String key) {
        return requireString(body, key, key);
    }

    static String requireString(Map<String, Object> body, String key, String path) {
        String value = string(body, key);
        if (value == null || value.isBlank()) {
            throw OciException.missingParameter("Missing required parameter: " + path);
        }
        return value;
    }

    static Long longValue(Map<String, Object> body, String key) {
        Object value = body.get(key);
        if (value == null) {
            return null;
        }
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value instanceof String text) {
            try {
                return Long.parseLong(text);
            } catch (NumberFormatException e) {
                throw OciException.invalidParameter(key + " must be a number: " + text);
            }
        }
        throw OciException.invalidParameter(key + " must be a number: " + value);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> map(Map<String, Object> body, String key) {
        if (body == null) {
            return null;
        }
        Object value = body.get(key);
        if (value == null) {
            return null;
        }
        if (!(value instanceof Map<?, ?>)) {
            throw OciException.invalidParameter(key + " must be an object");
        }
        return (Map<String, Object>) value;
    }

    static Map<String, String> stringMap(Map<String, Object> body, String key) {
        Map<String, Object> value = map(body, key);
        if (value == null) {
            return null;
        }
        Map<String, String> strings = new LinkedHashMap<>();
        value.forEach((k, v) -> {
            if (!(v instanceof String text)) {
                throw OciException.invalidParameter(key + "." + k + " must be a string");
            }
            strings.put(k, text);
        });
        return strings;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Map<String, Object>> definedTags(Map<String, Object> body, String key) {
        Map<String, Object> value = map(body, key);
        if (value == null) {
            return null;
        }
        Map<String, Map<String, Object>> tags = new LinkedHashMap<>();
        value.forEach((namespace, keys) -> {
            if (!(keys instanceof Map<?, ?>)) {
                throw OciException.invalidParameter(key + "." + namespace + " must be an object");
            }
            tags.put(namespace, new LinkedHashMap<>((Map<String, Object>) keys));
        });
        return tags;
    }

    static void requireEnum(String value, Set<String> allowed, String field) {
        if (value != null && !allowed.contains(value)) {
            throw OciException.invalidParameter("Invalid " + field + ": " + value);
        }
    }
}
