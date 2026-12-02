package io.floci.oci.services.apigateway;

import jakarta.ws.rs.core.HttpHeaders;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The context tables of one data-plane request (local/oracle/oci-docs/apigw-context-variables.md):
 * {@code request.path}, {@code request.query}, {@code request.headers}, {@code request.auth},
 * {@code request.host} and {@code request.body}. {@code request.cert}, {@code request.subdomain} and
 * {@code request.usage_plan} hold nothing.
 *
 * @param rawQuery the query string as it arrived, or null
 * @param auth     what the authentication policy saved: JWT claims or an authorizer's context
 */
record ContextTables(Map<String, String> path, String rawQuery, HttpHeaders headers, String host, byte[] body,
                     Map<String, String> auth) {

    private static final Pattern VARIABLE = Pattern.compile("\\$\\{(request\\.[a-z_]+)\\[([^\\]]*)\\]\\}");
    private static final Pattern EXPRESSION = Pattern.compile("(request\\.[a-z_]+)(?:\\[([^\\]]*)\\])?");

    ContextTables withAuth(Map<String, String> table) {
        return new ContextTables(path, rawQuery, headers, host, body, Map.copyOf(table));
    }

    /**
     * The values of {@code key} in {@code table}, empty when the table does not hold it. Query
     * values stay encoded as they arrived, as an HTTP backend URL needs them.
     */
    List<String> values(String table, String key) {
        return switch (table) {
            case "request.path" -> single(key == null ? null : path.get(key));
            case "request.query" -> queryValues(key, false);
            case "request.headers" -> key == null || headers.getRequestHeader(key) == null ? List.of()
                    : headers.getRequestHeader(key);
            case "request.auth" -> single(key == null ? null : auth.get(key));
            case "request.host" -> single(host);
            case "request.body" -> body.length == 0 ? List.of() : List.of(new String(body, StandardCharsets.UTF_8));
            default -> List.of();
        };
    }

    /** The decoded values of query parameter {@code key}, the form a token or an authorizer argument takes. */
    List<String> decodedQuery(String key) {
        return queryValues(key, true);
    }

    /**
     * Replaces each {@code ${<table>[<key>]}} in {@code template} with the first value of the key, or
     * the empty string when the table does not hold it, as the docs say.
     */
    String substitute(String template) {
        Matcher m = VARIABLE.matcher(template);
        StringBuilder result = new StringBuilder();
        while (m.find()) {
            List<String> found = values(m.group(1), m.group(2));
            m.appendReplacement(result, Matcher.quoteReplacement(found.isEmpty() ? "" : found.getFirst()));
        }
        m.appendTail(result);
        return result.toString();
    }

    /**
     * The values a bare expression such as {@code request.headers[X-Api-Key]} or {@code request.body}
     * names, the form an authorizer function's {@code parameters} use; null when {@code expression}
     * is not one.
     */
    List<String> evaluate(String expression) {
        Matcher m = EXPRESSION.matcher(expression.trim());
        if (!m.matches()) {
            return null;
        }
        return "request.query".equals(m.group(1)) ? decodedQuery(m.group(2)) : values(m.group(1), m.group(2));
    }

    static boolean isBodyExpression(String expression) {
        Matcher m = EXPRESSION.matcher(expression.trim());
        return m.matches() && "request.body".equals(m.group(1));
    }

    private List<String> queryValues(String key, boolean decode) {
        if (rawQuery == null || key == null) {
            return List.of();
        }
        List<String> found = new ArrayList<>();
        for (String pair : rawQuery.split("&")) {
            int equals = pair.indexOf('=');
            String name = equals < 0 ? pair : pair.substring(0, equals);
            if (decode ? decode(name).equals(key) : name.equals(key)) {
                String value = equals < 0 ? "" : pair.substring(equals + 1);
                found.add(decode ? decode(value) : value);
            }
        }
        return found;
    }

    private static String decode(String text) {
        try {
            return URLDecoder.decode(text, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return text;
        }
    }

    private static List<String> single(String value) {
        return value == null ? List.of() : List.of(value);
    }
}
