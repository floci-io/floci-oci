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

    @Test
    void round_truncatesWhatWouldPassTheLatestTimestamp() {
        Instant latest = Instant.parse("9999-12-31T23:59:59.999999999Z");

        assertEquals(Instant.parse("9999-12-31T23:59:59Z"), NosqlTimestamps.round(latest, 0));
        assertEquals(Instant.parse("9999-12-31T23:59:59.999Z"), NosqlTimestamps.round(latest, 3));
        assertEquals(latest, NosqlTimestamps.round(latest, 9));
    }

    @Test
    void toPrecision_rewritesOnlyAValueTheColumnCannotHold() {
        assertEquals("2026-01-01T00:00:01Z", NosqlTimestamps.toPrecision("2026-01-01T00:00:00.5", 0));
        assertEquals("2026-01-01T00:00:00.120Z", NosqlTimestamps.toPrecision("2026-01-01T02:00:00.1196+02:00", 3));
        assertEquals("2026-01-01", NosqlTimestamps.toPrecision("2026-01-01", 0));
        assertEquals("2026-01-01T02:00:00.123+02:00", NosqlTimestamps.toPrecision("2026-01-01T02:00:00.123+02:00", 3));
        assertEquals("yesterday", NosqlTimestamps.toPrecision("yesterday", 0));
    }
}
