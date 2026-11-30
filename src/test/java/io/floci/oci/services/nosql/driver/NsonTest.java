package io.floci.oci.services.nosql.driver;

import oracle.nosql.driver.util.NettyByteInputStream;
import oracle.nosql.driver.util.NettyByteOutputStream;
import oracle.nosql.driver.util.SerializationUtil;
import oracle.nosql.driver.values.FieldValue;
import oracle.nosql.driver.values.MapValue;
import oracle.nosql.driver.values.TimestampValue;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Cross-checks the NSON codec against the Oracle NoSQL Java driver's own {@code Nson} implementation.
 * The driver's class is written {@code oracle.nosql.driver.Nson} because it shares its simple name
 * with the codec under test.
 */
class NsonTest {

    private static final long[] EDGE_VALUES = {0, 1, -1, 119, 120, 121, -119, -120, -121, 255, 256, 376, 377,
            -375, -376, 65_536, -65_536, Integer.MAX_VALUE, Integer.MIN_VALUE, 1L << 40, -(1L << 40),
            Long.MAX_VALUE, Long.MIN_VALUE};

    @Test
    void packedIntegersMatchTheDriver() throws IOException {
        for (long value : EDGE_VALUES) {
            ByteArrayOutputStream ours = new ByteArrayOutputStream();
            Nson.writePackedLong(ours, value);
            try (NettyByteOutputStream theirs = NettyByteOutputStream.createNettyByteOutputStream()) {
                SerializationUtil.writePackedLong(theirs, value);
                assertArrayEquals(written(theirs), ours.toByteArray(), "packed long " + value);
            }
            if (value >= Integer.MIN_VALUE && value <= Integer.MAX_VALUE) {
                try (NettyByteOutputStream theirs = NettyByteOutputStream.createNettyByteOutputStream()) {
                    SerializationUtil.writePackedInt(theirs, (int) value);
                    assertArrayEquals(written(theirs), ours.toByteArray(), "packed int " + value);
                }
            }
        }
    }

    @Test
    void driverEncodedMapDecodes() throws IOException {
        MapValue value = new MapValue()
                .put("i", 7).put("neg", -500).put("l", 1L << 50).put("d", 2.5).put("s", "héllo")
                .put("b", true).put("bin", new byte[] {9, 8}).put("n", new BigDecimal("12.345"))
                .put("ts", new TimestampValue("2026-03-04T05:06:07Z"))
                .putFromJson("j", "{\"a\":[1,null,\"x\"]}", null);
        byte[] bytes = driverEncode(value);

        Object decoded = new Nson.Reader(bytes, 0).readValue();
        Map<?, ?> map = assertInstanceOf(Map.class, decoded);
        assertEquals(7, map.get("i"));
        assertEquals(-500, map.get("neg"));
        assertEquals(1L << 50, map.get("l"));
        assertEquals(2.5, map.get("d"));
        assertEquals("héllo", map.get("s"));
        assertEquals(true, map.get("b"));
        assertArrayEquals(new byte[] {9, 8}, (byte[]) map.get("bin"));
        assertEquals(new BigDecimal("12.345"), map.get("n"));
        assertEquals(new Nson.Timestamp("2026-03-04T05:06:07Z"), map.get("ts"));
        List<Object> array = new ArrayList<>();
        array.add(1);
        array.add(null);
        array.add("x");
        assertEquals(Map.of("a", array), map.get("j"));
    }

    @Test
    void ourEncodingReadsInTheDriver() throws IOException {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("i", 42);
        value.put("l", -(1L << 33));
        value.put("d", -0.5);
        value.put("s", "text");
        value.put("bin", new byte[] {1});
        value.put("n", new BigDecimal("1E+3"));
        value.put("ts", new Nson.Timestamp("2026-01-01T00:00:00Z"));
        value.put("jn", Nson.JSON_NULL);
        value.put("nul", null);
        value.put("list", List.of(1, "two", Map.of("k", false)));

        FieldValue read = driverDecode(Nson.encode(value));
        MapValue map = read.asMap();
        assertEquals(42, map.getInt("i"));
        assertEquals(-(1L << 33), map.getLong("l"));
        assertEquals(-0.5, map.getDouble("d"));
        assertEquals("text", map.getString("s"));
        assertArrayEquals(new byte[] {1}, map.getBinary("bin"));
        assertEquals(0, new BigDecimal("1000").compareTo(map.getNumber("n")));
        assertTrue(map.get("ts").isTimestamp());
        assertTrue(map.get("jn").isJsonNull());
        assertTrue(map.get("nul").isNull());
        assertEquals("two", map.get("list").asArray().get(1).getString());
        assertFalse(map.get("list").asArray().get(2).asMap().getBoolean("k"));
    }

    @Test
    void malformedInputIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> new Nson.Reader(new byte[] {6, 0, 0}, 0).readValue());
        assertThrows(IllegalArgumentException.class, () -> new Nson.Reader(new byte[] {42}, 0).readValue());
        assertThrows(IllegalArgumentException.class,
                () -> new Nson.Reader(new byte[] {6, 0, 0, 0, 100, 0, 0, 0, 1}, 0).readValue());
    }

    @Test
    void nestingIsBoundedForMapsAndArraysAlike() {
        assertDoesNotThrow(() -> new Nson.Reader(NosqlDriverHandlerTest.nestedArrays(Nson.MAX_DEPTH), 0).readValue());
        IllegalArgumentException tooDeep = assertThrows(IllegalArgumentException.class,
                () -> new Nson.Reader(NosqlDriverHandlerTest.nestedArrays(Nson.MAX_DEPTH + 1), 0).readValue());
        assertTrue(tooDeep.getMessage().contains("nest deeper than " + Nson.MAX_DEPTH));

        Object value = null;
        for (int i = 0; i < Nson.MAX_DEPTH; i++) {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("k", i % 2 == 0 ? value : List.of(value == null ? "leaf" : value));
            value = map;
        }
        byte[] mixed = Nson.encode(value);
        assertThrows(IllegalArgumentException.class, () -> new Nson.Reader(mixed, 0).readValue());
        assertThrows(IllegalArgumentException.class,
                () -> new Nson.Reader(NosqlDriverHandlerTest.nestedArrays(100_000), 0).readValue());
    }

    @Test
    void ttlStringsFromTheDriver() {
        assertEquals(Duration.ofDays(5), NosqlDriverHandler.ttl("5 DAYS"));
        assertEquals(Duration.ofHours(3), NosqlDriverHandler.ttl("3 HOURS"));
        assertEquals(Duration.ZERO, NosqlDriverHandler.ttl("0 DAYS"));
        assertNull(NosqlDriverHandler.ttl(null));
        assertThrows(DriverException.class, () -> NosqlDriverHandler.ttl("5 WEEKS"));
        assertThrows(DriverException.class, () -> NosqlDriverHandler.ttl("-1 DAYS"));
    }

    private static byte[] driverEncode(FieldValue value) throws IOException {
        try (NettyByteOutputStream out = NettyByteOutputStream.createNettyByteOutputStream()) {
            oracle.nosql.driver.Nson.writeFieldValue(out, value);
            return written(out);
        }
    }

    private static FieldValue driverDecode(byte[] bytes) throws IOException {
        try (NettyByteInputStream in = NettyByteInputStream.createFromBytes(bytes)) {
            return oracle.nosql.driver.Nson.readFieldValue(in);
        }
    }

    private static byte[] written(NettyByteOutputStream out) {
        return Arrays.copyOf(out.array(), out.getOffset());
    }
}
