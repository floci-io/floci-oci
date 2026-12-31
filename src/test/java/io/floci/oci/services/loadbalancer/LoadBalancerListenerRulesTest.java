package io.floci.oci.services.loadbalancer;

import io.floci.oci.services.loadbalancer.LoadBalancerListenerRules.Answer;
import io.floci.oci.services.loadbalancer.LoadBalancerRedirect.Incoming;
import io.vertx.core.MultiMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class LoadBalancerListenerRulesTest {

    private static final Incoming VIDEO =
            new Incoming("http", "example.com", 8080, "/example/video", "lang=en");

    @SafeVarargs
    private static LoadBalancerListenerRules rules(Map<String, Object>... items) {
        return new LoadBalancerListenerRules(LoadBalancerRuleSets.items(Map.of("items", List.of(items)), ""));
    }

    private static Map<String, Object> redirect(String path, String operator, Map<String, Object> uri) {
        return Map.of("action", "REDIRECT", "redirectUri", uri, "conditions",
                List.of(Map.of("attributeName", "PATH", "attributeValue", path, "operator", operator)));
    }

    private static Map<String, Object> allow(String cidr) {
        return Map.of("action", "ALLOW", "conditions",
                List.of(Map.of("attributeName", "SOURCE_IP_ADDRESS", "attributeValue", cidr)));
    }

    private static Map<String, Object> header(String action, String... fields) {
        Map<String, Object> rule = new HashMap<>(Map.of("action", action, "header", fields[0]));
        for (int i = 1; i < fields.length; i += 2) {
            rule.put(fields[i], fields[i + 1]);
        }
        return rule;
    }

    /** The examples of redirect_uri.go and managingrulesets.htm. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', emptyValue = "", nullValues = "-", value = {
            "-              | -          | -                             | http://example.com:8080/example/video?lang=en",
            "in{host}       | -          | -                             | http://inexample.com:8080/example/video?lang=en",
            "{port}{host}   | -          | -                             | http://8080example.com:8080/example/video?lang=en",
            "-              | /new{path} | {query}                       | http://example.com:8080/new/example/video?lang=en",
            "-              | {path}/123 | ''                            | http://example.com:8080/example/video/123",
            "-              | {path}123  | -                             | http://example.com:8080/example/video123?lang=en",
            "-              | /{host}/{port} | ''                        | http://example.com:8080/example.com/8080",
            "-              | /{query}   | ''                            | http://example.com:8080/lang=en",
            "-              | ''         | ''                            | http://example.com:8080",
            "-              | /a{path}123\\{path\\} | ''                 | http://example.com:8080/a/example/video123{path}",
            "-              | /          | lang=en&{query}&time_zone=PST | http://example.com:8080/?lang=en&lang=en&time_zone=PST",
            "-              | /          | ?p={protocol}&h={host}        | http://example.com:8080/?p=http&h=example.com",
    })
    void aRedirectFollowsTheDocumentedTemplates(String host, String path, String query, String location) {
        Map<String, Object> uri = new HashMap<>();
        uri.put("host", host);
        uri.put("path", path);
        uri.put("query", query);

        assertEquals(Optional.of(new Answer(302, "Location", location)),
                rules(redirect("/", "PREFIX_MATCH", uri)).answer("10.0.0.1", "GET", VIDEO));
    }

    @Test
    void aRedirectLeavesOutTheDefaultPortAndAnEmptyQuery() {
        LoadBalancerListenerRules rules = rules(redirect("/", "PREFIX_MATCH",
                Map.of("protocol", "HTTPS", "port", 443, "query", "?lang=en&{query}")));

        assertEquals("https://example.com/a?lang=en", rules.answer("10.0.0.1", "GET",
                new Incoming("http", "example.com", 80, "/a", "")).orElseThrow().value());
        assertEquals("https://example.com:80/a", rules(redirect("/", "PREFIX_MATCH", Map.of("protocol", "HTTPS")))
                .answer("10.0.0.1", "GET", new Incoming("http", "example.com", 80, "/a", "")).orElseThrow().value());
    }

    @ParameterizedTest
    @CsvSource({"/a/b/c.png, exact", "/a/b/c, longest", "/a/x, shorter", "/z/x.png, prefix", "/y.png, suffix"})
    void theBestPathMatchRedirects(String path, String expected) {
        LoadBalancerListenerRules rules = rules(
                redirect("/z", "PREFIX_MATCH", Map.of("path", "/prefix")),
                redirect(".png", "SUFFIX_MATCH", Map.of("path", "/suffix")),
                redirect("/a", "FORCE_LONGEST_PREFIX_MATCH", Map.of("path", "/shorter")),
                redirect("/a/b", "FORCE_LONGEST_PREFIX_MATCH", Map.of("path", "/longest")),
                redirect("/a/b/c.png", "EXACT_MATCH", Map.of("path", "/exact")));

        assertEquals("http://h/" + expected, rules.answer("10.0.0.1", "GET", new Incoming("http", "h", 80, path, ""))
                .orElseThrow().value());
        assertEquals(Optional.empty(), rules.answer("10.0.0.1", "GET", new Incoming("http", "h", 80, "/other", "")));
    }

    @ParameterizedTest
    @CsvSource({"10.1.2.3, true", "10.2.0.1, false", "192.168.0.7, true", "192.168.0.8, false", "2001:db8::5, true",
            "2001:db9::5, false", "a, false"})
    void onlyClientsAnAccessControlRuleMatchesGetThrough(String client, boolean allowed) {
        LoadBalancerListenerRules rules =
                rules(allow("10.1.0.0/16"), allow("192.168.0.7/32"), allow("2001:db8::/32"));

        assertEquals(allowed ? Optional.empty() : Optional.of(new Answer(403, null, null)),
                rules.answer(client, "GET", VIDEO));
    }

    @ParameterizedTest
    @CsvSource({"0.0.0.0/0, true", "127.0.0.0/8, true", "::1/128, true", "10.0.0.0/8, false"})
    void aClientOnTheIpv6LoopbackIsAlsoOnTheIpv4One(String cidr, boolean allowed) {
        assertEquals(allowed, rules(allow(cidr)).answer("::1", "GET", VIDEO).isEmpty());
    }

    @Test
    void onlyA405ListsTheAllowedMethods() {
        Map<String, Object> methods = new HashMap<>(Map.of("action", "CONTROL_ACCESS_USING_HTTP_METHODS",
                "allowedMethods", List.of("GET", "PROPFIND")));

        assertEquals(Optional.empty(), rules(methods).answer("10.0.0.1", "PROPFIND", VIDEO));
        assertEquals(Optional.of(new Answer(405, "Allow", "GET, PROPFIND")),
                rules(methods).answer("10.0.0.1", "POST", VIDEO));
        methods.put("statusCode", 403);
        assertEquals(Optional.of(new Answer(403, null, null)), rules(methods).answer("10.0.0.1", "POST", VIDEO));
    }

    @Test
    void headerRulesTreatUnderscoresAsDashesAndLeaveTheFramingAlone() {
        MultiMap headers = MultiMap.caseInsensitiveMultiMap()
                .add("x_team", "a").add("X-Team", "b").add("X-Debug", "1").add("X-Debug", "2")
                .add("X-Path", "mid").add("X-Many", "1").add("X-Many", "2").add("Content-Length", "3");

        rules(header("ADD_HTTP_REQUEST_HEADER", "X-Team", "value", "core"),
                header("REMOVE_HTTP_REQUEST_HEADER", "x_debug"),
                header("EXTEND_HTTP_REQUEST_HEADER_VALUE", "x-path", "prefix", "pre-", "suffix", "-post"),
                header("EXTEND_HTTP_REQUEST_HEADER_VALUE", "X-Many", "suffix", "!"),
                header("EXTEND_HTTP_REQUEST_HEADER_VALUE", "X-Absent", "suffix", "!"),
                header("REMOVE_HTTP_REQUEST_HEADER", "Content-Length"),
                header("REMOVE_HTTP_RESPONSE_HEADER", "X-Path")).applyToRequest(headers);

        assertEquals(List.of("core"), headers.getAll("X-Team"));
        assertFalse(headers.contains("x_team"));
        assertFalse(headers.contains("X-Debug"));
        assertEquals("pre-mid-post", headers.get("X-Path"));
        assertEquals(List.of("1", "2"), headers.getAll("X-Many"));
        assertFalse(headers.contains("X-Absent"));
        assertEquals("3", headers.get("Content-Length"));
    }

    @Test
    void headersWithInvalidCharactersAreDroppedOnlyWhenARuleSaysSo() {
        MultiMap headers = MultiMap.caseInsensitiveMultiMap().add("x.dot", "1").add("x_under", "2");

        rules(Map.of("action", "HTTP_HEADER", "areInvalidCharactersAllowed", true)).applyToRequest(headers);
        assertEquals(2, headers.size());

        rules(Map.of("action", "HTTP_HEADER", "areInvalidCharactersAllowed", false)).applyToRequest(headers);
        assertFalse(headers.contains("x.dot"));
        assertEquals("2", headers.get("x_under"));
    }

    @Test
    void theFirstMatchingBlockLimitsTheConnections() {
        Map<String, Object> rule = new HashMap<>(Map.of("action", "IP_BASED_MAX_CONNECTIONS", "ipMaxConnections",
                List.of(Map.of("ipAddresses", List.of("10.0.0.0/24", "10.0.1.0/24"), "maxConnections", 7))));

        assertEquals(Optional.of(7), rules(rule).maxConnections("10.0.1.9"));
        assertEquals(Optional.empty(), rules(rule).maxConnections("10.0.2.9"));
        rule.put("defaultMaxConnections", 3);
        assertEquals(Optional.of(3), rules(rule).maxConnections("10.0.2.9"));
    }
}
