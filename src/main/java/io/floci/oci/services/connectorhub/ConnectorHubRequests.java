package io.floci.oci.services.connectorhub;

import io.floci.oci.core.common.OciException;
import io.floci.oci.core.common.OciPage;
import io.floci.oci.services.logging.LoggingService;
import jakarta.ws.rs.core.Response;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Request-body parsing and list responses for Connector Hub. Each {@code source}, {@code tasks} and {@code target}
 * is reduced to the fields of its kind, so what is stored and returned is what floci-oci acts on.
 */
final class ConnectorHubRequests {

    static final Set<String> SORT_ORDERS = Set.of("ASC", "DESC");
    private static final Set<String> SOURCES = Set.of("logging", "monitoring", "streaming", "plugin");
    private static final Set<String> TASKS = Set.of("function", "logRule");
    private static final Set<String> TARGETS = Set.of("functions", "loggingAnalytics", "monitoring", "notifications",
            "objectStorage", "streaming");

    private ConnectorHubRequests() {
    }

    static Map<String, Object> source(Map<String, Object> body) {
        Map<String, Object> given = requireMap(body, "source");
        String kind = kind(given, "source", SOURCES);
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("kind", kind);
        switch (kind) {
            case "streaming" -> {
                source.put("streamId", requireString(given, "streamId", "source.streamId"));
                Map<String, Object> cursor = map(given, "cursor");
                if (cursor != null) {
                    source.put("cursor", Map.of("kind",
                            kind(cursor, "source.cursor", Set.of("LATEST", "TRIM_HORIZON"))));
                }
            }
            case "logging" -> source.put("logSources", logSources(given));
            default -> throw OciException.notImplemented("Connector source " + kind + " is not emulated by floci-oci");
        }
        return source;
    }

    private static List<Map<String, Object>> logSources(Map<String, Object> source) {
        List<Map<String, Object>> logSources = new ArrayList<>();
        for (Map<String, Object> given : list(source, "logSources")) {
            Map<String, Object> logSource = new LinkedHashMap<>();
            logSource.put("compartmentId", requireString(given, "compartmentId", "source.logSources[].compartmentId"));
            String logGroupId = string(given, "logGroupId");
            if (logGroupId != null && logGroupId.startsWith("_Audit")) {
                throw OciException.notImplemented("floci-oci has no audit log: log group " + logGroupId
                        + " cannot be the source of a connector");
            }
            putIfPresent(logSource, "logGroupId", logGroupId);
            putIfPresent(logSource, "logId", string(given, "logId"));
            logSources.add(logSource);
        }
        if (logSources.isEmpty()) {
            throw OciException.missingParameter("Missing required parameter: source.logSources");
        }
        return logSources;
    }

    static List<Map<String, Object>> tasks(Map<String, Object> body, Map<String, Object> source) {
        List<Map<String, Object>> tasks = new ArrayList<>();
        for (Map<String, Object> given : list(body, "tasks")) {
            String kind = kind(given, "tasks[]", TASKS);
            if (!"logRule".equals(kind)) {
                throw OciException.notImplemented("Connector task " + kind + " is not emulated by floci-oci");
            }
            if (!"logging".equals(source.get("kind"))) {
                throw OciException.invalidParameter("A logRule task needs a logging source");
            }
            String condition = requireString(given, "condition", "tasks[].condition");
            LoggingService.condition(condition);
            Map<String, Object> task = new LinkedHashMap<>();
            task.put("kind", kind);
            task.put("condition", condition);
            tasks.add(task);
        }
        return tasks;
    }

    static Map<String, Object> target(Map<String, Object> body, String defaultNamespace) {
        Map<String, Object> given = requireMap(body, "target");
        String kind = kind(given, "target", TARGETS);
        Map<String, Object> target = new LinkedHashMap<>();
        target.put("kind", kind);
        switch (kind) {
            case "objectStorage" -> {
                String namespace = string(given, "namespace");
                target.put("namespace", namespace != null ? namespace : defaultNamespace);
                target.put("bucketName", requireString(given, "bucketName", "target.bucketName"));
                putIfPresent(target, "objectNamePrefix", string(given, "objectNamePrefix"));
                putIfPresent(target, "batchRolloverSizeInMBs", limit(given, "batchRolloverSizeInMBs"));
                putIfPresent(target, "batchRolloverTimeInMs", limit(given, "batchRolloverTimeInMs"));
            }
            case "functions" -> {
                target.put("functionId", requireString(given, "functionId", "target.functionId"));
                Integer sizeInKbs = limit(given, "batchSizeInKbs");
                Integer sizeInNum = limit(given, "batchSizeInNum");
                if (sizeInKbs != null && sizeInNum != null) {
                    throw OciException.invalidParameter(
                            "Only one size option can be specified: batchSizeInKbs or batchSizeInNum");
                }
                putIfPresent(target, "batchSizeInKbs", sizeInKbs);
                putIfPresent(target, "batchSizeInNum", sizeInNum);
                putIfPresent(target, "batchTimeInSec", limit(given, "batchTimeInSec"));
            }
            case "streaming" -> target.put("streamId", requireString(given, "streamId", "target.streamId"));
            default -> throw OciException.notImplemented("Connector target " + kind + " is not emulated by floci-oci");
        }
        return target;
    }

    static Map<String, Object> body(Map<String, Object> body) {
        return body != null ? body : Map.of();
    }

    static String string(Map<String, Object> body, String key) {
        Object value = body.get(key);
        return value == null || value.toString().isBlank() ? null : value.toString();
    }

    static String requireString(Map<String, Object> body, String key, String name) {
        String value = string(body, key);
        if (value == null) {
            throw OciException.missingParameter("Missing required parameter: " + name);
        }
        return value;
    }

    static Map<String, Object> tags(Map<String, Object> body, String key) {
        Map<String, Object> tags = map(body, key);
        return tags != null ? new LinkedHashMap<>(tags) : new LinkedHashMap<>();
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

    private static String kind(Map<String, Object> given, String name, Set<String> allowed) {
        String kind = requireString(given, "kind", name + ".kind");
        requireEnum(kind, allowed, name + ".kind");
        return kind;
    }

    /** A batch limit, or null without one. Terraform sends {@code 0} for a limit its configuration leaves out. */
    private static Integer limit(Map<String, Object> given, String key) {
        Object value = given.get(key);
        if (value == null || Integer.valueOf(0).equals(value)) {
            return null;
        }
        if (!(value instanceof Integer number) || number < 1) {
            throw OciException.invalidParameter("target." + key + " must be a positive integer, got " + value);
        }
        return number;
    }

    private static Map<String, Object> requireMap(Map<String, Object> body, String key) {
        Map<String, Object> value = map(body, key);
        if (value == null) {
            throw OciException.missingParameter("Missing required parameter: " + key);
        }
        return value;
    }

    private static Map<String, Object> map(Map<String, Object> body, String key) {
        Object value = body.get(key);
        return value == null ? null : asMap(value, key);
    }

    private static List<Map<String, Object>> list(Map<String, Object> body, String key) {
        Object value = body.get(key);
        if (value == null) {
            return List.of();
        }
        if (!(value instanceof List<?> items)) {
            throw OciException.invalidParameter("Invalid " + key + ": expected an array");
        }
        List<Map<String, Object>> maps = new ArrayList<>();
        for (Object item : items) {
            maps.add(asMap(item, key));
        }
        return maps;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value, String key) {
        if (value instanceof Map<?, ?> map) {
            return (Map<String, Object>) map;
        }
        throw OciException.invalidParameter("Invalid " + key + ": expected an object");
    }

    private static void putIfPresent(Map<String, Object> map, String key, Object value) {
        if (value != null) {
            map.put(key, value);
        }
    }
}
