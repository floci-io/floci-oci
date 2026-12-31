package io.floci.oci.services.apigateway;

import jakarta.ws.rs.core.HttpHeaders;

import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;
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
        return substitute(template, UnaryOperator.identity(), UnaryOperator.identity());
    }

    /**
     * Like {@link #substitute(String)}, as one value of a query string: path and query values are already encoded as
     * they arrived, but a path may hold the {@code &} and {@code +} that mean something else in a query. The text
     * around them and every other value are not encoded.
     */
    String substituteEncoded(String template) {
        return substitute(template, ContextTables::encode, path -> path.replace("&", "%26").replace("+", "%2B"));
    }

    private String substitute(String template, UnaryOperator<String> plainText, UnaryOperator<String> pathText) {
        Matcher m = VARIABLE.matcher(template);
        StringBuilder result = new StringBuilder();
        int end = 0;
        while (m.find()) {
            result.append(plainText.apply(template.substring(end, m.start())));
            List<String> found = values(m.group(1), m.group(2));
            String value = found.isEmpty() ? "" : found.getFirst();
            result.append(switch (m.group(1)) {
                case "request.query" -> value;
                case "request.path" -> pathText.apply(value);
                default -> plainText.apply(value);
            });
            end = m.end();
        }
        return result.append(plainText.apply(template.substring(end))).toString();
    }

    /** The query string by decoded parameter name, with the values as they arrived; null for one without {@code =}. */
    Map<String, List<String>> queryParameters() {
        Map<String, List<String>> parameters = new LinkedHashMap<>();
        if (rawQuery != null && !rawQuery.isEmpty()) {
            for (String pair : rawQuery.split("&")) {
                int equals = pair.indexOf('=');
                parameters.computeIfAbsent(decode(equals < 0 ? pair : pair.substring(0, equals)),
                        name -> new ArrayList<>()).add(equals < 0 ? null : pair.substring(equals + 1));
            }
        }
        return parameters;
    }

    /** The query string with {@code transformation} applied, or null when nothing is left of it. */
    String transformedQuery(Transformation transformation) {
        if (transformation.isEmpty()) {
            return rawQuery;
        }
        List<String> pairs = new ArrayList<>();
        transformation.apply(queryParameters(), this::substituteEncoded).forEach((name, values) -> values.forEach(
                value -> pairs.add(value == null ? encode(name) : encode(name) + "=" + value)));
        return pairs.isEmpty() ? null : String.join("&", pairs);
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

    private static String encode(String text) {
        return URLEncoder.encode(text, StandardCharsets.UTF_8).replace("+", "%20");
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
