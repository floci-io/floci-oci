package io.floci.oci.services.loadbalancer;

import io.floci.oci.core.common.OciException;
import io.floci.oci.services.loadbalancer.LoadBalancerRoutingCondition.Request;
import io.vertx.core.MultiMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class LoadBalancerRoutingConditionTest {

    private static Request request(String path, String rawQuery, MultiMap headers) {
        return Request.of(path, rawQuery, headers, null);
    }

    private static MultiMap headers(String... pairs) {
        MultiMap map = MultiMap.caseInsensitiveMultiMap();
        for (int i = 0; i < pairs.length; i += 2) {
            map.add(pairs[i], pairs[i + 1]);
        }
        return map;
    }

    /** The valid condition examples of routing_policy_conditions.htm. */
    @ParameterizedTest
    @MethodSource("documentedExamples")
    void everyDocumentedExampleMatchesAsSpecified(String condition, String path, String query, String headerSpec,
                                                  boolean expected) {
        MultiMap map = MultiMap.caseInsensitiveMultiMap();
        if (headerSpec != null && !headerSpec.isBlank()) {
            int colon = headerSpec.indexOf(':');
            map.add(headerSpec.substring(0, colon).trim(), headerSpec.substring(colon + 1).trim());
        }
        Request req = request(path, query, map);

        assertEquals(expected, LoadBalancerRoutingCondition.parse(condition).matches(req));
    }

    private static Stream<Arguments> documentedExamples() {
        return Stream.of(
                Arguments.of("any(http.request.url.path eq (i '/documents'))", "/Documents", "", "", true),
                Arguments.of("any(http.request.url.path eq (i '/videos'))", "/VIDEOS", "", "", true),
                Arguments.of("all(http.request.headers[(i 'user-agent')] eq (i 'mobile'), "
                        + "http.request.url.query['department'] eq 'HR')", "/", "department=HR",
                        "User-Agent: Mobile", true),
                Arguments.of("any(http.request.url.path eq (i '/documents'), "
                        + "http.request.headers[(i 'host')] eq 'doc.myapp.com')", "/other", "",
                        "Host: doc.myapp.com", true),
                Arguments.of("http.request.url.path sw '/foo/bar'", "/foo/bar/baz", "", "", true),
                Arguments.of("all(http.request.url.path sw '/foo', 'bar' in (http.request.url.query))",
                        "/foo/1", "bar=1", "", true),
                Arguments.of("http.request.url.path sw '/category/element'", "/category/element/id", "", "", true),
                Arguments.of("any(http.request.url.path sw '/category', http.request.url.path ew '/id')",
                        "/other/id", "", "", true),
                Arguments.of("(i 'User-Agent') in (http.request.headers)", "/", "", "user-agent: curl", true),
                Arguments.of("http.request.headers[(i 'User-Agent')] eq 'Some User Agent'", "/", "",
                        "User-Agent: Some User Agent", true),
                Arguments.of("'search' in (http.request.url.query)", "/category/",
                        "search=item+foo%20bar&page=1", "", true),
                Arguments.of("http.request.url.query['search'] = (i 'item foo bar')", "/category/",
                        "search=item+foo%20bar&page=1", "", true),
                Arguments.of("(i 'tastycookie') in (http.request.cookies)", "/", "",
                        "Cookie: TastyCookie=strawberry", true),
                Arguments.of("http.request.cookies[(i 'tastycookie')] = 'strawberry'", "/", "",
                        "Cookie: TastyCookie=strawberry", true),
                Arguments.of("http.request.url.path eq \"/category/element/id\"", "/category/element/id",
                        "", "", true),
                Arguments.of("http.request.url.path ew '/id'", "/category/element/id", "", "", true),
                Arguments.of("http.request.url.path sw '/category'", "/category/element/id", "", "", true),
                Arguments.of("http.request.url.path neq '/some/other/path'", "/category/element/id", "", "", true),
                Arguments.of("http.request.url.path not ew '/not_id'", "/category/element/id", "", "", true),
                Arguments.of("http.request.url.path not sw '/not_category'", "/category/element/id", "", "", true),
                Arguments.of("'Foo' in (http.request.cookies)", "/", "", "Cookie: Foo=1", true),
                Arguments.of("http.request.url.path sw '/foo'", "/foo/1", "", "", true),
                Arguments.of("http.request.url.path eq '/FOO'", "/foo", "", "", false),
                Arguments.of("http.request.url.path eq (i '/FOO')", "/foo", "", "", true),
                Arguments.of("http.request.headers[(i 'header-name')] eq 'header-value'", "/", "",
                        "Header-Name: header-value", true),
                Arguments.of("http.request.cookies['cookie-name'] eq 'cookie-value'", "/", "",
                        "Cookie: cookie-name=cookie-value", true),
                Arguments.of("http.request.headers[(i 'header-name')] not eq 'header-value'", "/", "",
                        "Header-Name: other", true),
                Arguments.of("http.request.cookies['cookie-name'] not eq 'cookie-value'", "/", "",
                        "Cookie: cookie-name=other", true),
                Arguments.of("(i 'User-Agent') in http.request.headers", "/", "", "user-agent: Mobile", true),
                Arguments.of("http.request.headers[(i 'User-Agent')] = 'Mobile'", "/", "",
                        "user-agent: Mobile", true),
                Arguments.of("all(http.request.headers[(i 'Host')] eq 'www.domain.com', "
                        + "http.request.url.path sw '/category')", "/category/some_category", "",
                        "Host: www.domain.com", true),
                Arguments.of("any(http.request.url.path eq '/category/some_category', "
                        + "http.request.url.query['action'] eq 'search')", "/other", "action=search", "", true),
                Arguments.of("http.request.url.query['query'] eq 'search terms'", "/",
                        "query=search+terms", "", true),
                Arguments.of("all('cookie_a' in (http.request.cookies), 'cookie_c' not in (http.request.cookies))",
                        "/", "", "Cookie: cookie_a=1; cookie_b=foo", true));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "http.request.url.path eq '/a/b'",
            "http.request.url.path = '/a/b'",
            "http.request.url.path == '/a/b'",
            "http.request.url.path equal '/a/b'",
            "http.request.url.path equals '/a/b'",
            "http.request.url.path not eq '/other'",
            "http.request.url.path != '/other'",
            "http.request.url.path neq '/other'",
            "http.request.url.path not equal '/other'",
            "http.request.url.path not equals '/other'",
            "http.request.url.path sw '/a'",
            "http.request.url.path not sw '/z'",
            "http.request.url.path ew '/b'",
            "http.request.url.path not ew '/z'"
    })
    void everyMatcherAndAlternativeSpellingWorks(String condition) {
        Request req = request("/a/b", null, MultiMap.caseInsensitiveMultiMap());

        assertTrue(LoadBalancerRoutingCondition.parse(condition).matches(req));
    }

    @Test
    void caseSensitivityFollowsEitherSideBeingCaseInsensitive() {
        Request req = request("/AbC/XyZ", "Key=Val", headers("X-Mode", "Fast"));

        assertFalse(LoadBalancerRoutingCondition.parse("http.request.url.path eq '/abc/xyz'").matches(req));
        assertTrue(LoadBalancerRoutingCondition.parse("http.request.url.path eq (i '/abc/xyz')").matches(req));
        assertTrue(LoadBalancerRoutingCondition.parse("(i '/abc/xyz') eq http.request.url.path").matches(req));
        assertTrue(LoadBalancerRoutingCondition.parse("(i '/abc/xyz') sw (i '/ABC')").matches(req));
        assertTrue(LoadBalancerRoutingCondition.parse("'/abc/xyz' ew (i 'XYZ')").matches(req));
        assertFalse(LoadBalancerRoutingCondition.parse("'/abc/xyz' eq http.request.url.path").matches(req));
        assertTrue(LoadBalancerRoutingCondition.parse("http.request.headers[(i 'x-mode')] eq (i 'fast')").matches(req));
        assertFalse(LoadBalancerRoutingCondition.parse("http.request.headers[(i 'x-mode')] eq 'fast'").matches(req));
    }

    @Test
    void combinatorsNegationAndNestingWork() {
        Request req = request("/api/v1", "env=prod", headers("Host", "app.example"));

        assertTrue(LoadBalancerRoutingCondition.parse(
                "all(http.request.url.path sw '/api', not any(http.request.url.path ew '/admin', "
                        + "http.request.url.query['env'] eq 'dev'))").matches(req));
        assertFalse(LoadBalancerRoutingCondition.parse(
                "not all(http.request.url.path sw '/api', http.request.url.query['env'] eq 'prod')").matches(req));
        assertTrue(LoadBalancerRoutingCondition.parse(
                "not all(http.request.url.path sw '/api', http.request.url.query['env'] eq 'dev')").matches(req));
        assertTrue(LoadBalancerRoutingCondition.parse(
                "not any(http.request.url.path eq '/a', http.request.url.path eq '/b')").matches(req));
        assertFalse(LoadBalancerRoutingCondition.parse(
                "not any(http.request.url.path eq '/api/v1', http.request.url.path eq '/b')").matches(req));
    }

    @Test
    void missingKeysAndMultipleValuesFollowDocumentedRules() {
        Request req = request("/items", "tag=blue&tag=green&Tag=RED",
                headers("X-Forwarded-For", "1.2.3.4, 5.6.7.8", "X-Forwarded-For", "9.10.11.12",
                        "Cookie", "c=one; c=two"));

        assertFalse(LoadBalancerRoutingCondition.parse("http.request.headers[(i 'X-Missing')] eq 'x'").matches(req));
        assertTrue(LoadBalancerRoutingCondition.parse("http.request.headers[(i 'X-Missing')] not eq 'x'").matches(req));
        assertFalse(LoadBalancerRoutingCondition.parse("(i 'X-Missing') in (http.request.headers)").matches(req));
        assertTrue(LoadBalancerRoutingCondition.parse("(i 'X-Missing') not in (http.request.headers)").matches(req));

        assertTrue(LoadBalancerRoutingCondition.parse(
                "http.request.headers[(i 'X-Forwarded-For')] eq '9.10.11.12'").matches(req));
        assertFalse(LoadBalancerRoutingCondition.parse(
                "http.request.headers[(i 'X-Forwarded-For')] not eq '9.10.11.12'").matches(req));
        assertTrue(LoadBalancerRoutingCondition.parse(
                "http.request.headers[(i 'X-Forwarded-For')] not eq '0.0.0.0'").matches(req));

        assertTrue(LoadBalancerRoutingCondition.parse("http.request.url.query['tag'] eq 'green'").matches(req));
        assertFalse(LoadBalancerRoutingCondition.parse("http.request.url.query['tag'] eq 'RED'").matches(req));
        assertTrue(LoadBalancerRoutingCondition.parse("http.request.url.query[(i 'tag')] eq 'RED'").matches(req));
        assertFalse(LoadBalancerRoutingCondition.parse("http.request.url.query['tag'] not eq 'blue'").matches(req));
        assertTrue(LoadBalancerRoutingCondition.parse("http.request.url.query['tag'] not eq 'yellow'").matches(req));

        assertTrue(LoadBalancerRoutingCondition.parse("http.request.cookies['c'] eq 'two'").matches(req));
        assertFalse(LoadBalancerRoutingCondition.parse("http.request.cookies['c'] not eq 'one'").matches(req));
        assertTrue(LoadBalancerRoutingCondition.parse("http.request.cookies['c'] not eq 'three'").matches(req));
    }

    @Test
    void queryParsingUnescapesAndAppliesEdgeCases() {
        Map<String, List<String>> parsed = Request.parseQuery(
                "key=value&key=%61&another%20key=another+value&no_key&=no_value&empty=&eq=a=b&q=x?y");

        assertEquals(List.of("value", "a"), parsed.get("key"));
        assertEquals(List.of("another value"), parsed.get("another key"));
        assertFalse(parsed.containsKey("no_key"));
        assertFalse(parsed.containsKey(""));
        assertEquals(List.of(""), parsed.get("empty"));
        assertEquals(List.of("a=b"), parsed.get("eq"));
        assertEquals(List.of("x?y"), parsed.get("q"));
        assertEquals(Map.of(), Request.parseQuery(""));
        assertEquals(Map.of(), Request.parseQuery(null));
    }

    @ParameterizedTest
    @MethodSource("badConditions")
    void badConditionsAreRejectedWithTheirPosition(String condition, int expectedPosition) {
        OciException error = assertThrows(OciException.class, () -> LoadBalancerRoutingCondition.parse(condition));
        assertEquals(400, error.getHttpStatus());
        assertEquals("InvalidParameter", error.getCode());
        assertTrue(error.getMessage().contains("at position " + expectedPosition), error.getMessage());
    }

    private static Stream<Arguments> badConditions() {
        return Stream.of(
                Arguments.of("'User-Agent' in http.request.headers", 0),
                Arguments.of("http.request.headers['User-Agent'] = 'Foo'", 21),
                Arguments.of("http.request.url.path eq '/unterminated", 25),
                Arguments.of("http.request.url.path contains '/a'", 22),
                Arguments.of("http.request.url.path not contains '/a'", 26),
                Arguments.of("any()", 4),
                Arguments.of("not http.request.url.path eq '/a'", 4),
                Arguments.of("http.request.url.path eq '/a' extra", 30),
                Arguments.of("http.request.headers eq 'x'", 21),
                Arguments.of("http.request.unknown eq 'x'", 0),
                Arguments.of("http.request.url.path in (http.request.cookies)", 0),
                Arguments.of("'a' in (http.request.url.path)", 8),
                Arguments.of("http.request.url.path eq (x 'a')", 26),
                Arguments.of("http.request.url.path ! '/a'", 22));
    }

    @Test
    void emptyAndDeeplyNestedConditionsAreRejected() {
        OciException empty = assertThrows(OciException.class, () -> LoadBalancerRoutingCondition.parse("   "));
        assertEquals(400, empty.getHttpStatus());
        assertEquals("InvalidParameter", empty.getCode());
        assertTrue(empty.getMessage().contains("at position 0"), empty.getMessage());

        int tooDeep = LoadBalancerRoutingCondition.MAX_DEPTH + 2;
        String hostile = "all(".repeat(tooDeep) + "http.request.url.path eq '/'" + ")".repeat(tooDeep);
        OciException deep = assertThrows(OciException.class, () -> LoadBalancerRoutingCondition.parse(hostile));
        assertEquals(400, deep.getHttpStatus());
        assertEquals("InvalidParameter", deep.getCode());
        assertTrue(deep.getMessage().contains("at position "), deep.getMessage());
    }
}
