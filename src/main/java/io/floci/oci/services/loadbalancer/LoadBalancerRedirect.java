package io.floci.oci.services.loadbalancer;

import java.util.Locale;
import java.util.Map;
import java.util.function.UnaryOperator;

/** Builds the location of a REDIRECT rule from its RedirectUri and the request (oci-go-sdk redirect_uri.go). */
final class LoadBalancerRedirect {

    private LoadBalancerRedirect() {
    }

    /**
     * The URI a client asked for.
     *
     * @param port  the port of the URI, or the listener's when the URI names none
     * @param query without its question mark, empty when there is none
     */
    record Incoming(String protocol, String host, int port, String path, String query) {

        private String token(String name) {
            return switch (name) {
                case "protocol" -> protocol;
                case "host" -> host;
                case "port" -> String.valueOf(port);
                case "path" -> path;
                case "query" -> query;
                default -> null;
            };
        }
    }

    private static final Incoming SAMPLE = new Incoming("", "", 0, "", "");

    /** Whether every brace belongs to a token or, with {@code escapes}, follows a backslash. */
    static boolean isTemplate(String text, boolean escapes) {
        return expand(text, escapes, SAMPLE::token) != null;
    }

    /** The port is left out when it is the default of the protocol. */
    static String location(Map<String, Object> uri, Incoming incoming) {
        String protocol = part(uri, "protocol", false, incoming).toLowerCase(Locale.ROOT);
        String host = part(uri, "host", false, incoming);
        int port = uri.get("port") instanceof Number number ? number.intValue() : incoming.port();
        String path = part(uri, "path", true, incoming);
        String query = part(uri, "query", true, incoming);
        if (query.startsWith("?")) {
            query = query.substring(1);
        }
        while (query.endsWith("?") || query.endsWith("&")) {
            query = query.substring(0, query.length() - 1);
        }
        boolean defaultPort = port == ("https".equals(protocol) ? 443 : 80);
        return protocol + "://" + host + (defaultPort ? "" : ":" + port) + path + (query.isEmpty() ? "" : "?" + query);
    }

    /** "If any component field of this object has no value, the system retains the value from the incoming" URI. */
    private static String part(Map<String, Object> uri, String field, boolean escapes, Incoming incoming) {
        String template = (String) uri.get(field);
        return template == null ? incoming.token(field) : expand(template, escapes, incoming::token);
    }

    /** Null when the text is not a valid template. */
    private static String expand(String text, boolean escapes, UnaryOperator<String> token) {
        StringBuilder expanded = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (escapes && c == '\\') {
                if (i + 1 == text.length() || "\\{}".indexOf(text.charAt(i + 1)) < 0) {
                    return null;
                }
                expanded.append(text.charAt(++i));
            } else if (c == '{') {
                int end = text.indexOf('}', i);
                String value = end < 0 ? null : token.apply(text.substring(i + 1, end));
                if (value == null) {
                    return null;
                }
                expanded.append(value);
                i = end;
            } else if (c == '}') {
                return null;
            } else {
                expanded.append(c);
            }
        }
        return expanded.toString();
    }
}
