package io.floci.oci.core.common;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class TimestampsTest {

    private static final String WHOLE_SECOND = "2026-01-01T00:00:00Z";
    private static final String ONE_MILLI_LATER = "2026-01-01T00:00:00.001Z";
    private static final String MILLIS = "2026-01-01T00:00:00.123Z";
    private static final String MICROS = "2026-01-01T00:00:00.123456Z";

    @Test
    void textOrderDisagreesWithTimeOrder() {
        assertTrue(WHOLE_SECOND.compareTo(ONE_MILLI_LATER) > 0);
        assertTrue(MILLIS.compareTo(MICROS) > 0);
    }

    @Test
    void byTime_mixedFractionWidths_ordersOldestFirst() {
        List<String> times = new ArrayList<>(List.of(MICROS, ONE_MILLI_LATER, MILLIS, WHOLE_SECOND));
        times.sort(Timestamps.byTime(time -> time));
        assertEquals(List.of(WHOLE_SECOND, ONE_MILLI_LATER, MILLIS, MICROS), times);
    }

    @Test
    void byTime_reversed_ordersNewestFirstWithNullsLast() {
        List<String> times = new ArrayList<>(Arrays.asList(WHOLE_SECOND, null, ONE_MILLI_LATER));
        times.sort(Timestamps.<String>byTime(time -> time).reversed());
        assertEquals(Arrays.asList(ONE_MILLI_LATER, WHOLE_SECOND, null), times);
    }

    @Test
    void byTime_nullTime_sortsFirst() {
        List<String> times = new ArrayList<>(Arrays.asList(ONE_MILLI_LATER, null, WHOLE_SECOND));
        times.sort(Timestamps.byTime(time -> time));
        assertEquals(Arrays.asList(null, WHOLE_SECOND, ONE_MILLI_LATER), times);
    }

    @Test
    void compare_sameInstantInDifferentText_isEqual() {
        assertEquals(0, Timestamps.compare("2026-01-01T00:00:00.100Z", "2026-01-01T00:00:00.1Z"));
        assertTrue(Timestamps.compare(WHOLE_SECOND, ONE_MILLI_LATER) < 0);
        assertTrue(Timestamps.compare(MICROS, MILLIS) > 0);
        assertTrue(Timestamps.compare(null, WHOLE_SECOND) < 0);
    }

    @Test
    void latest_returnsTheLaterTextUnchanged() {
        assertEquals(ONE_MILLI_LATER, Timestamps.latest(WHOLE_SECOND, ONE_MILLI_LATER));
        assertEquals(ONE_MILLI_LATER, Timestamps.latest(ONE_MILLI_LATER, WHOLE_SECOND));
        assertEquals(MICROS, Timestamps.latest(MICROS, MILLIS));
        assertEquals("2026-01-01T00:00:00.100Z", Timestamps.latest("2026-01-01T00:00:00.100Z", "2026-01-01T00:00:00.1Z"));
        assertEquals(WHOLE_SECOND, Timestamps.latest(null, WHOLE_SECOND));
    }

    @Test
    void parse_nullIsNullAndTextIsTheInstant() {
        assertNull(Timestamps.parse(null));
        assertEquals(Instant.parse(MICROS), Timestamps.parse(MICROS));
    }
}
