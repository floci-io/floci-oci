package io.floci.oci.core.common;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Jackson 3 lowered the nesting limit to 500; every floci-oci mapper keeps Jackson 2's 1000. */
class JacksonConfigTest {

    // Past Jackson 3's default of 500, within Jackson 2's 1000.
    private static final int DEPTH = 900;

    @Test
    void everyMapperReadsAndWritesJackson2NestingDepth() {
        assertRoundTrips(JacksonConfig.jsonMapper());
        assertRoundTrips(JacksonConfig.isoDateMapper());
        assertRoundTrips(JacksonConfig.largePayloadMapperBuilder().build());
        assertRoundTrips(JacksonConfig.cborMapperBuilder().build());
    }

    private static void assertRoundTrips(ObjectMapper mapper) {
        JsonNode nested = nested();
        byte[] written = assertDoesNotThrow(() -> mapper.writeValueAsBytes(nested));
        JsonNode read = assertDoesNotThrow(() -> mapper.readTree(written));
        assertEquals(nested, read);
    }

    private static JsonNode nested() {
        ArrayNode root = JsonNodeFactory.instance.arrayNode();
        ArrayNode current = root;
        for (int i = 1; i < DEPTH; i++) {
            current = current.addArray();
        }
        current.add("leaf");
        return root;
    }
}
