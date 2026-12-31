package io.floci.oci.services.apigateway;

import io.floci.oci.core.common.OciException;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TransformationTest {

    private static Map<String, Object> items(Object... items) {
        return Map.of("items", List.of(items));
    }

    private static Map<String, List<String>> headers(Map<String, Object> policy, Map<String, List<String>> original) {
        return Transformation.requestHeaders(policy, "p").apply(original, UnaryOperator.identity());
    }

    private static String refusal(Map<String, Object> policy) {
        return assertThrows(OciException.class, () -> Transformation.requestHeaders(policy, "p")).getCode();
    }

    @Test
    void anAllowFilterRunsAfterTheOtherTransformationsAndKeepsProtectedHeaders() {
        Map<String, List<String>> result = headers(Map.of(
                "renameHeaders", items(Map.of("from", "x-username", "to", "X-User-ID")),
                "setHeaders", items(Map.of("name", "X-New", "values", List.of("1"))),
                "filterHeaders", Map.of("type", "ALLOW", "items", List.of(Map.of("name", "x-user-id")))),
                Map.of("X-Username", List.of("ana"), "Accept", List.of("*/*"), "Cookie", List.of("a=b")));

        assertEquals(Map.of("Cookie", List.of("a=b"), "X-User-ID", List.of("ana")), result);
    }

    @Test
    void ifExistsDecidesWhatHappensToAPresentHeader() {
        Map<String, List<String>> original = Map.of("X-A", List.of("old"));
        assertEquals(List.of("new"), headers(Map.of("setHeaders",
                items(Map.of("name", "x-a", "values", List.of("new")))), original).get("X-A"));
        assertEquals(List.of("old", "new"), headers(Map.of("setHeaders",
                items(Map.of("name", "x-a", "values", List.of("new"), "ifExists", "APPEND"))), original).get("X-A"));
        assertEquals(List.of("old"), headers(Map.of("setHeaders",
                items(Map.of("name", "x-a", "values", List.of("new"), "ifExists", "SKIP"))), original).get("X-A"));
    }

    @Test
    void aTransformationThatWouldMakeAnInvalidHeaderIsIgnored() {
        Map<String, List<String>> result = headers(Map.of(
                "renameHeaders", items(Map.of("from", "X-A", "to", "not a name")),
                "setHeaders", items(Map.of("name", "X-B", "values", List.of("a\r\nX-Injected: 1")))),
                Map.of("X-A", List.of("1")));

        assertEquals(Map.of("X-A", List.of("1")), result);
    }

    @Test
    void queryParameterNamesAreCaseSensitive() {
        Map<String, List<String>> result = Transformation.queryParameters(Map.of("filterQueryParameters",
                        Map.of("type", "BLOCK", "items", List.of(Map.of("name", "Debug")))), "p")
                .apply(Map.of("debug", List.of("1"), "Debug", List.of("2")), UnaryOperator.identity());

        assertEquals(Map.of("debug", List.of("1")), result);
    }

    @Test
    void aPolicyIsCheckedAgainstTheSdkModelAndTheDocumentedLimits() {
        assertEquals("MissingParameter", refusal(Map.of("setHeaders", Map.of())));
        assertEquals("MissingParameter", refusal(Map.of("setHeaders", items(Map.of("name", "X-A")))));
        assertEquals("MissingParameter", refusal(Map.of("filterHeaders", Map.of("items", List.of()))));
        assertEquals("InvalidParameter", refusal(Map.of("filterHeaders",
                Map.of("type", "DROP", "items", List.of()))));
        assertEquals("InvalidParameter", refusal(Map.of("setHeaders",
                items(Map.of("name", "X-A", "values", List.of("1"), "ifExists", "MERGE")))));
        assertEquals("InvalidParameter", refusal(Map.of("setHeaders",
                items(Map.of("name", "Cookie", "values", List.of("1"))))), "Cookie is a protected request header");
        assertEquals("InvalidParameter", refusal(Map.of(
                "setHeaders", items(Map.of("name", "X-A", "values", List.of("1"))),
                "renameHeaders", items(Map.of("from", "x-a", "to", "X-B")))), "a name may be transformed once");
        assertEquals("InvalidParameter", refusal(Map.of("renameHeaders", items(IntStream.range(0, 21)
                .mapToObj(i -> Map.of("from", "X-" + i, "to", "Y-" + i)).toArray()))));
    }

    @Test
    void withoutAPolicyNothingChanges() {
        assertTrue(Transformation.requestHeaders(null, "p").isEmpty());
        assertTrue(Transformation.requestHeaders(Map.of(), "p").isEmpty());
        assertFalse(Transformation.requestHeaders(Map.of("filterHeaders",
                Map.of("type", "ALLOW", "items", List.of())), "p").isEmpty(), "an empty ALLOW list removes every header");
    }
}
