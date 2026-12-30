package io.floci.oci.services.integration;

import io.floci.oci.core.common.OciException;
import io.floci.oci.core.common.net.Cidr4;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Reads and checks the request bodies of the Integration service. */
final class IntegrationRequests {

    private static final String PUBLIC = "PUBLIC";

    private IntegrationRequests() {
    }

    static Map<String, Object> body(Map<String, Object> body) {
        return body != null ? body : Map.of();
    }

    /** The text of {@code key}, or null when it is absent. */
    static String string(Map<String, Object> body, String key) {
        Object value = body.get(key);
        if (value == null || value instanceof String) {
            return (String) value;
        }
        throw OciException.invalidParameter("Invalid " + key + ": expected a string");
    }

    static String requireString(Map<String, Object> body, String key) {
        String value = string(body, key);
        if (value == null || value.isBlank()) {
            throw missing(key);
        }
        return value;
    }

    /** A name to change to: absent keeps the old one, but it cannot be blank. */
    static String name(Map<String, Object> body, String key) {
        String value = string(body, key);
        if (value != null && value.isBlank()) {
            throw OciException.invalidParameter("Invalid " + key + ": it cannot be blank");
        }
        return value;
    }

    static String choice(Map<String, Object> body, String key, Set<String> allowed) {
        String value = string(body, key);
        requireEnum(value, allowed, key);
        return value;
    }

    static void requireEnum(String value, Set<String> allowed, String name) {
        if (value != null && !allowed.contains(value)) {
            throw OciException.invalidParameter("Invalid " + name + ": " + value);
        }
    }

    static Boolean bool(Map<String, Object> body, String key) {
        Object value = body.get(key);
        if (value == null || value instanceof Boolean) {
            return (Boolean) value;
        }
        throw OciException.invalidParameter("Invalid " + key + ": expected true or false");
    }

    /** The number of message packs, at least one. Oracle's upper limits depend on the license and are not checked. */
    static Integer messagePacks(Map<String, Object> body) {
        Object value = body.get("messagePacks");
        if (value == null || value instanceof Integer packs && packs >= 1) {
            return (Integer) value;
        }
        throw OciException.invalidParameter("Invalid messagePacks: " + value);
    }

    static <T> T require(T value, String key) {
        if (value == null) {
            throw missing(key);
        }
        return value;
    }

    static Map<String, String> freeformTags(Map<String, Object> body) {
        Map<String, String> tags = new LinkedHashMap<>();
        object(body, "freeformTags").forEach((key, value) -> tags.put(key, value == null ? null : value.toString()));
        return tags;
    }

    /** A {@code definedTags} or {@code securityAttributes} map: namespace to key to value. */
    static Map<String, Map<String, Object>> nestedTags(Map<String, Object> body, String key) {
        Map<String, Map<String, Object>> tags = new LinkedHashMap<>();
        object(body, key).forEach((namespace, values) ->
                tags.put(namespace, new LinkedHashMap<>(asObject(values, key + "." + namespace))));
        return tags;
    }

    /** The hostname and certificate of a custom endpoint, or null when {@code key} is absent. */
    static Map<String, Object> customEndpoint(Map<String, Object> body, String key, String alias) {
        return body.get(key) == null ? null : customEndpoint(asObject(body.get(key), key), alias);
    }

    static List<Map<String, Object>> alternateCustomEndpoints(Map<String, Object> body, String alias) {
        List<Map<String, Object>> endpoints = new ArrayList<>();
        for (Object endpoint : list(body, "alternateCustomEndpoints")) {
            endpoints.add(customEndpoint(asObject(endpoint, "alternateCustomEndpoints"), alias));
        }
        return endpoints;
    }

    private static Map<String, Object> customEndpoint(Map<String, Object> sent, String alias) {
        Map<String, Object> endpoint = new LinkedHashMap<>();
        endpoint.put("hostname", requireString(sent, "hostname"));
        endpoint.put("managedType", "CUSTOMER_MANAGED");
        String secretId = string(sent, "certificateSecretId");
        if (secretId != null) {
            endpoint.put("certificateSecretId", secretId);
        }
        endpoint.put("alias", alias);
        return endpoint;
    }

    /** The PublicEndpointDetails the request names, or null when it names none, which clears the configuration. */
    static Map<String, Object> networkEndpoint(Map<String, Object> body) {
        if (body.get("networkEndpointDetails") == null) {
            return null;
        }
        Map<String, Object> sent = asObject(body.get("networkEndpointDetails"), "networkEndpointDetails");
        String type = requireString(sent, "networkEndpointType");
        requireEnum(type, Set.of(PUBLIC), "networkEndpointType");
        Map<String, Object> endpoint = new LinkedHashMap<>();
        endpoint.put("networkEndpointType", type);
        endpoint.putAll(allowList(sent));
        for (String component : List.of("runtime", "designTime")) {
            if (sent.get(component) != null) {
                endpoint.put(component, allowList(asObject(sent.get(component), component)));
            }
        }
        Boolean integrationVcn = bool(sent, "isIntegrationVcnAllowlisted");
        endpoint.put("isIntegrationVcnAllowlisted", Boolean.TRUE.equals(integrationVcn));
        return endpoint;
    }

    private static Map<String, Object> allowList(Map<String, Object> sent) {
        Map<String, Object> allowed = new LinkedHashMap<>();
        allowed.put("allowlistedHttpIps", addresses(sent, "allowlistedHttpIps"));
        List<Map<String, Object>> vcns = new ArrayList<>();
        for (Object item : list(sent, "allowlistedHttpVcns")) {
            Map<String, Object> vcn = asObject(item, "allowlistedHttpVcns");
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("id", requireString(vcn, "id"));
            entry.put("allowlistedIps", addresses(vcn, "allowlistedIps"));
            vcns.add(entry);
        }
        allowed.put("allowlistedHttpVcns", vcns);
        return allowed;
    }

    /** "An invalid IP or CIDR block will result in a 400 response." (oci-go-sdk, PublicEndpointDetails) */
    private static List<String> addresses(Map<String, Object> sent, String key) {
        List<String> addresses = new ArrayList<>();
        for (Object item : list(sent, key)) {
            if (!(item instanceof String text)
                    || Cidr4.parse(text.contains("/") ? text : text + "/32").isEmpty()) {
                throw OciException.invalidParameter("Invalid " + key + ": " + item);
            }
            addresses.add(text);
        }
        return addresses;
    }

    private static List<?> list(Map<String, Object> body, String key) {
        Object value = body.get(key);
        if (value == null) {
            return List.of();
        }
        if (value instanceof List<?> list) {
            return list;
        }
        throw OciException.invalidParameter("Invalid " + key + ": expected an array");
    }

    private static Map<String, Object> object(Map<String, Object> body, String key) {
        return body.get(key) == null ? Map.of() : asObject(body.get(key), key);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asObject(Object value, String key) {
        if (value instanceof Map<?, ?> map) {
            return (Map<String, Object>) map;
        }
        throw OciException.invalidParameter("Invalid " + key + ": expected an object");
    }

    private static OciException missing(String key) {
        return OciException.missingParameter("Missing required parameter: " + key);
    }
}
