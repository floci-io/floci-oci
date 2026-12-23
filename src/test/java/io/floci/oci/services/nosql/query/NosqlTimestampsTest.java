package io.floci.oci.services.nosql.query;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

class NosqlTimestampsTest {

    @Test
    void parse_readsEverySpellingAsUtcUnlessItHasAnOffset() {
        Optional<Instant> midnight = Optional.of(Instant.parse("2026-01-01T00:00:00Z"));

        assertEquals(midnight, NosqlTimestamps.parse("2026-01-01"));
        assertEquals(midnight, NosqlTimestamps.parse("2026-01-01T00:00:00"));
        assertEquals(midnight, NosqlTimestamps.parse("2026-01-01T00:00:00.000000000Z"));
        assertEquals(midnight, NosqlTimestamps.parse("2026-01-01T02:00:00+02:00"));
        assertEquals(Optional.empty(), NosqlTimestamps.parse("2026-01-01T00:00:00[Europe/Paris]"));
        assertEquals(Optional.empty(), NosqlTimestamps.parse("2026-01-01T00:00:00+01:00[Europe/Paris]"));
        assertEquals(Optional.empty(), NosqlTimestamps.parse("yesterday"));
        assertEquals(Optional.empty(), NosqlTimestamps.parse("2026-01-01T25:00:00Z"));
    }

    @Test
    void round_keepsThePrecisionHalfUp() {
        Instant instant = Instant.parse("2026-01-01T00:00:59.123456789Z");

        assertEquals(Instant.parse("2026-01-01T00:00:59Z"), NosqlTimestamps.round(instant, 0));
        assertEquals(Instant.parse("2026-01-01T00:00:59.123Z"), NosqlTimestamps.round(instant, 3));
        assertEquals(Instant.parse("2026-01-01T00:00:59.123457Z"), NosqlTimestamps.round(instant, 6));
        assertEquals(instant, NosqlTimestamps.round(instant, 9));
        assertEquals(instant, NosqlTimestamps.round(instant, Integer.MAX_VALUE));
        assertEquals(Instant.parse("2026-01-01T00:01:00Z"),
                NosqlTimestamps.round(Instant.parse("2026-01-01T00:00:59.5Z"), 0));
    }
}
