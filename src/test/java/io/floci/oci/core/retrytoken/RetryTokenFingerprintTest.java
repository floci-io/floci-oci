package io.floci.oci.core.retrytoken;

import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

class RetryTokenFingerprintTest {

    private static final MultivaluedMap<String, String> NO_QUERY = new MultivaluedHashMap<>();

    @Test
    void fieldOrderDoesNotChangeTheFingerprintAtAnyDepth() {
        String first = "{\"name\":\"a\",\"tags\":{\"x\":\"1\",\"y\":\"2\"},\"compartmentId\":\"c\"}";
        String reordered = "{\"compartmentId\":\"c\",\"tags\":{\"y\":\"2\",\"x\":\"1\"},\"name\":\"a\"}";

        assertEquals(fingerprint(first, NO_QUERY), fingerprint(reordered, NO_QUERY));
    }

    @Test
    void aChangedValueChangesTheFingerprint() {
        assertNotEquals(fingerprint("{\"name\":\"a\"}", NO_QUERY), fingerprint("{\"name\":\"b\"}", NO_QUERY));
    }

    @Test
    void arrayOrderStillMatters() {
        assertNotEquals(fingerprint("{\"ids\":[\"a\",\"b\"]}", NO_QUERY),
                fingerprint("{\"ids\":[\"b\",\"a\"]}", NO_QUERY));
    }

    @Test
    void theQueryStringIsPartOfTheRequestInAnyOrder() {
        MultivaluedMap<String, String> one = new MultivaluedHashMap<>();
        one.add("a", "1");
        one.add("b", "2");
        MultivaluedMap<String, String> sameReordered = new MultivaluedHashMap<>();
        sameReordered.add("b", "2");
        sameReordered.add("a", "1");
        MultivaluedMap<String, String> other = new MultivaluedHashMap<>();
        other.add("a", "9");

        assertEquals(fingerprint("{}", one), fingerprint("{}", sameReordered));
        assertNotEquals(fingerprint("{}", one), fingerprint("{}", other));
    }

    @Test
    void aBodyThatIsNotJsonIsComparedByteForByte() {
        assertEquals(fingerprint("not json", NO_QUERY), fingerprint("not json", NO_QUERY));
        assertNotEquals(fingerprint("not json", NO_QUERY), fingerprint("not  json", NO_QUERY));
        assertEquals("", RetryTokenFilter.canonicalBody(new byte[0]));
    }

    /**
     * Receipts keep the fingerprint for 24 hours, so the canonical form must not change between releases: a retry
     * after an upgrade would otherwise be refused as a different request. These are the forms Jackson 2 produced.
     */
    @Test
    void theCanonicalFormKeptInReceiptsIsStable() {
        assertCanonical("{\"a\":{\"c\":\"xé\\n\",\"d\":[3,1.5,true,null,-0.0,1000.0,12345678901234567890,0.1]},\"b\":1}",
                "{\"b\":1,\"a\":{\"d\":[3,1.50,true,null,-0.0,1e3,12345678901234567890,0.1],\"c\":\"x\\u00e9\\n\"}}");
        assertCanonical("[1,2,{\"y\":[],\"z\":{}}]", "[1,2,{\"z\":{},\"y\":[]}]");
        assertCanonical("\"str\"", "\"str\"");
        assertCanonical("{\"a\":1}", "{\"a\":1} trailing");
        assertCanonical("{\"a\":1}", "{\"a\":1}{\"b\":2}");
        assertCanonical("{\"big\":1.0,\"exp\":2.5E-7,\"neg\":-12}",
                "  {\"big\":1.0000000000000000000001, \"neg\":-12, \"exp\":2.5E-7} ");
        assertCanonical("null", "null");
        assertCanonical("123", "123");
        assertCanonical("{\"definedTags\":{\"ns\":{\"k\":true}},\"freeformTags\":{\"Z\":\"1\",\"a\":\"2\"}}",
                "{\"freeformTags\":{\"Z\":\"1\",\"a\":\"2\"},\"definedTags\":{\"ns\":{\"k\":true}}}");
    }

    private static void assertCanonical(String expected, String body) {
        assertEquals(expected, RetryTokenFilter.canonicalBody(body.getBytes(StandardCharsets.UTF_8)), body);
    }

    private static String fingerprint(String body, MultivaluedMap<String, String> query) {
        return RetryTokenFilter.fingerprint(body.getBytes(StandardCharsets.UTF_8), query);
    }
}
