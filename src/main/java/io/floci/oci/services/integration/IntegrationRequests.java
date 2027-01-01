package io.floci.oci.services.integration;

import io.floci.oci.core.common.OciException;
import io.floci.oci.core.common.net.Cidr4;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Reads and checks the request bodies of the Integration service. */
final class IntegrationRequests {

    private static final String PUBLIC = "PUBLIC";
    /** OCI refused 300 characters. Its exact limit is not recorded. */
    private static final int MAX_NAME_LENGTH = 255;

    private IntegrationRequests() {
    }

    static Map<String, Object> body(Map<String, Object> body) {
        return body != null ? body : Map.of();
    }

    /** What OCI answers, as an InvalidParameter, when a create or a move names no compartment. */
    static String requireCompartmentId(Map<String, Object> body) {
        String compartmentId = string(body, "compartmentId");
        if (compartmentId == null || compartmentId.isBlank()) {
            throw OciException.invalidParameter("compartmentId is not available");
        }
        return compartmentId;
    }

    /** The name of a new instance. */
    static String newName(Map<String, Object> body, String key) {
        String value = requireString(body, key);
        checkLength(value, key);
        return value;
    }

    private static void checkLength(String value, String key) {
        if (value.length() > MAX_NAME_LENGTH) {
            throw OciException.invalidParameter("Length of payload property value incorrect: " + key);
        }
    }

    /** The text of {@code key}, or null when it is absent. */
    static String string(Map<String, Object> body, String key) {
        Object value = body.get(key);
        if (value == null || value instanceof String) {
            return (String) value;
        }
        throw OciException.invalidParameter("Invalid " + key + ": expected a string");
    }

    /** A string that OCI takes as not sent when it is blank. */
    static String textOrNull(Map<String, Object> body, String key) {
        String value = string(body, key);
        return value == null || value.isBlank() ? null : value;
    }

    static String requireString(Map<String, Object> body, String key) {
        String value = textOrNull(body, key);
        if (value == null) {
            throw missing(key);
        }
        return value;
    }

    /** A name to change to: absent keeps the old one, but it cannot be blank. */
    static String name(Map<String, Object> body, String key) {
        String value = string(body, key);
        if (value != null) {
            if (value.isBlank()) {
                throw OciException.invalidParameter("The parameter [" + key + "] contains invalid value.");
            }
            checkLength(value, key);
        }
        return value;
    }

    static String choice(Map<String, Object> body, String key, Set<String> allowed) {
        String value = string(body, key);
        if (value != null && !allowed.contains(value)) {
            throw OciException.invalidParameter(
                    "Invalid " + Character.toUpperCase(key.charAt(0)) + key.substring(1) + ": " + value);
        }
        return value;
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
        if (value != null && !(value instanceof Integer)) {
            throw OciException.invalidParameter("Unable to process JSON input");
        }
        Integer packs = (Integer) value;
        if (packs != null && packs < 1) {
            throw OciException.invalidParameter("Expected positive integer value, received: " + packs
                    + ". The parameter [messagePacks] contains invalid value.");
        }
        return packs;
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

    /** The configuration a change of network endpoint sends, which it cannot leave out. */
    static Map<String, Object> requireNetworkEndpoint(Map<String, Object> body) {
        if (body.get("networkEndpointDetails") == null) {
            throw OciException.invalidParameter(
                    "Parameter [networkEndpointDetails] is required and it contains an invalid value");
        }
        return networkEndpoint(body);
    }

    /**
     * The PublicEndpointDetails the request names, as OCI returns them: what was not sent is null. The result is
     * null when nothing restricts the access, which is also how a configuration is cleared.
     */
    static Map<String, Object> networkEndpoint(Map<String, Object> body) {
        if (body.get("networkEndpointDetails") == null) {
            return null;
        }
        Map<String, Object> sent = asObject(body.get("networkEndpointDetails"), "networkEndpointDetails");
        String type = requireString(sent, "networkEndpointType");
        if (!PUBLIC.equals(type)) {
            throw OciException.invalidParameter("Invalid typeId provided " + type);
        }
        Map<String, Object> endpoint = new LinkedHashMap<>(allowList(sent));
        for (String component : List.of("runtime", "designTime")) {
            endpoint.put(component, sent.get(component) == null
                    ? null : allowList(asObject(sent.get(component), component)));
        }
        boolean integrationVcn = Boolean.TRUE.equals(bool(sent, "isIntegrationVcnAllowlisted"));
        if (!integrationVcn && endpoint.values().stream().allMatch(Objects::isNull)) {
            return null;
        }
        endpoint.put("networkEndpointType", type);
        endpoint.put("isIntegrationVcnAllowlisted", integrationVcn);
        // OCI also returns these two, which neither the SDK nor the Terraform provider has.
        endpoint.put("allowlistedFileServerIps", null);
        endpoint.put("allowListedFileServerVcns", null);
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
        allowed.put("allowlistedHttpVcns", vcns.isEmpty() ? null : vcns);
        return allowed;
    }

    /** The addresses, each as a CIDR block: OCI returns a plain address as a /32. Null when there are none. */
    private static List<String> addresses(Map<String, Object> sent, String key) {
        List<String> addresses = new ArrayList<>();
        for (Object item : list(sent, key)) {
            String block = item instanceof String text && !text.contains("/") ? text + "/32" : String.valueOf(item);
            if (!(item instanceof String) || Cidr4.parse(block).isEmpty()) {
                throw OciException.invalidParameter("One of the values [" + item + "] specified for the parameter ["
                        + key + "] is not valid.");
            }
            addresses.add(block);
        }
        return addresses.isEmpty() ? null : addresses;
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
        return OciException.missingParameter("Missing parameter [" + key + "].");
    }
}
