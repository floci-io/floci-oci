package io.floci.oci.core.common;

import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** The Quarkus-managed mapper (REST bodies, injected mappers) keeps the Jackson 2 behaviour it had on Quarkus 3. */
@QuarkusTest
class QuarkusMapperJackson2DefaultsTest {

    @Inject
    ObjectMapper mapper;

    enum Shape {
        ROUND;

        @Override
        public String toString() {
            return "round";
        }
    }

    public static class Bean {
        public String zeta = "z";
        public String alpha = "a";
        public Shape shape = Shape.ROUND;
        public Instant time = Instant.parse("2026-11-30T10:15:30.123456789Z");
        public int count;
    }

    @Test
    void writesPropertiesInDeclarationOrderEnumsByNameAndIsoInstants() {
        assertEquals("{\"zeta\":\"z\",\"alpha\":\"a\",\"shape\":\"ROUND\",\"time\":\"2026-11-30T10:15:30.123456789Z\","
                + "\"count\":0}", mapper.writeValueAsString(new Bean()));
    }

    @Test
    void readsUnknownPropertiesNullPrimitivesAndTrailingTokens() {
        Bean bean = mapper.readValue("{\"alpha\":\"b\",\"unknown\":1,\"count\":null} trailing", Bean.class);
        assertEquals("b", bean.alpha);
        assertEquals(0, bean.count);
    }

    @Test
    void readsAndWritesJackson2NestingDepth() {
        ArrayNode root = JsonNodeFactory.instance.arrayNode();
        ArrayNode current = root;
        for (int i = 1; i < 900; i++) {
            current = current.addArray();
        }
        current.add("leaf");
        String written = assertDoesNotThrow(() -> mapper.writeValueAsString(root));
        JsonNode read = assertDoesNotThrow(() -> mapper.readTree(written));
        assertEquals(root, read);
    }
}
