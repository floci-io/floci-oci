package io.floci.oci.services.database;

import io.floci.oci.core.common.OciException;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** Reads the DB system request bodies, refusing what OCI refuses in its own words. */
final class DbSystemRequests {

    private static final Pattern HOSTNAME = Pattern.compile("[A-Za-z0-9-]+");
    private static final Pattern DB_NAME = Pattern.compile("[A-Za-z0-9]+");
    private static final Pattern SSH_KEY = Pattern.compile("\\S+ [A-Za-z0-9+/]+=*(?: .*)?");
    private static final int MAX_HOSTNAME = 30;
    private static final int MAX_DB_NAME = 8;
    private static final int MIN_PASSWORD = 9;
    private static final int MAX_PASSWORD = 30;

    private DbSystemRequests() {
    }

    /** What OCI answers when a body lacks the fields its gateway needs, without naming them. */
    static OciException cannotParse() {
        return new OciException("CannotParseRequest",
                "Incorrectly formatted request. Please refer to our documentation for help.", 400);
    }

    /** What OCI answers for a value of the wrong type or outside an enum. */
    static OciException badJson() {
        return OciException.invalidParameter("Unable to process JSON input");
    }

    static String text(Map<String, Object> body, String key) {
        Object value = body.get(key);
        if (value != null && !(value instanceof String)) {
            throw badJson();
        }
        return value == null || ((String) value).isBlank() ? null : (String) value;
    }

    /** {@code subject} is how OCI names the field: "shape", "The database name". */
    static String require(Map<String, Object> body, String key, String subject) {
        String value = text(body, key);
        if (value == null) {
            throw OciException.invalidParameter(subject + " cannot be null.");
        }
        return value;
    }

    static String choice(Map<String, Object> body, String key, List<String> allowed) {
        String value = text(body, key);
        if (value != null && !allowed.contains(value)) {
            throw badJson();
        }
        return value;
    }

    static Integer count(Map<String, Object> body, String key) {
        Object value = body.get(key);
        if (value == null) {
            return null;
        }
        if (!(value instanceof Number number) || number.doubleValue() != number.intValue()) {
            throw badJson();
        }
        if (number.intValue() < 1) {
            throw OciException.invalidParameter(key + " must be greater than or equal to 1");
        }
        return number.intValue();
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> object(Map<String, Object> body, String key) {
        Object value = body.get(key);
        if (value != null && !(value instanceof Map<?, ?>)) {
            throw badJson();
        }
        return (Map<String, Object>) value;
    }

    static List<String> texts(Map<String, Object> body, String key) {
        Object value = body.get(key);
        if (value == null) {
            return null;
        }
        if (!(value instanceof List<?> list) || !list.stream().allMatch(String.class::isInstance)) {
            throw badJson();
        }
        return list.stream().map(String.class::cast).toList();
    }

    static Map<String, Object> freeformTags(Map<String, Object> body) {
        Map<String, Object> tags = object(body, "freeformTags");
        if (tags != null && !tags.values().stream().allMatch(String.class::isInstance)) {
            throw badJson();
        }
        return tags == null ? null : new LinkedHashMap<>(tags);
    }

    /** {@code definedTags} and {@code securityAttributes}: a namespace, then keys and values. */
    static Map<String, Object> namespaced(Map<String, Object> body, String key) {
        Map<String, Object> namespaces = object(body, key);
        if (namespaces != null && !namespaces.values().stream().allMatch(Map.class::isInstance)) {
            throw badJson();
        }
        return namespaces == null ? null : new LinkedHashMap<>(namespaces);
    }

    static String hostname(Map<String, Object> body) {
        String hostname = require(body, "hostname", "hostname");
        if (!HOSTNAME.matcher(hostname).matches()) {
            throw OciException.invalidParameter(
                    "hostname can contain only letters, numbers and hyphen (-) characters.");
        }
        if (hostname.length() > MAX_HOSTNAME) {
            throw OciException.invalidParameter(
                    "hostname must be between 1 and " + MAX_HOSTNAME + " characters in length.");
        }
        return hostname;
    }

    static String dbName(Map<String, Object> body) {
        String name = require(body, "dbName", "The database name");
        if (!Character.isLetter(name.charAt(0))) {
            throw OciException.invalidParameter("The database name must start with a letter.");
        }
        if (name.length() > MAX_DB_NAME) {
            throw OciException.invalidParameter(
                    "The database name cannot be longer than " + MAX_DB_NAME + " characters.");
        }
        if (!DB_NAME.matcher(name).matches()) {
            throw OciException.invalidParameter("The database name can contain only letters and numbers.");
        }
        return name;
    }

    static void requirePassword(String password) {
        if (password.length() < MIN_PASSWORD || password.length() > MAX_PASSWORD) {
            throw OciException.invalidParameter("The database admin password should contain no fewer than "
                    + MIN_PASSWORD + " characters and does not exceed " + MAX_PASSWORD + " characters.");
        }
    }

    static List<String> sshPublicKeys(Map<String, Object> body) {
        List<String> keys = texts(body, "sshPublicKeys");
        for (int i = 0; keys != null && i < keys.size(); i++) {
            if (!SSH_KEY.matcher(keys.get(i).strip()).matches()) {
                throw OciException.invalidParameter("sshPublicKeys[" + i
                        + "] should be in format \"<type> <base64> [<entity name>]\".");
            }
        }
        return keys;
    }
}
