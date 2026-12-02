package io.floci.oci.core.common;

import java.time.Instant;
import java.util.Comparator;
import java.util.function.Function;

/**
 * Compares the ISO-8601 timestamps floci-oci stores as text by the instant they name.
 * {@link Instant#toString()} prints no fraction, or 3, 6 or 9 fraction digits, so the text of
 * {@code 2026-01-01T00:00:00Z} sorts after {@code 2026-01-01T00:00:00.001Z}: never order or
 * compare stored times as strings. A missing ({@code null}) time counts as earlier than any time.
 */
public final class Timestamps {

    private static final Comparator<Instant> NULLS_FIRST = Comparator.nullsFirst(Comparator.naturalOrder());

    private Timestamps() {
    }

    /** The instant {@code timestamp} names, or {@code null} when it is {@code null}. */
    public static Instant parse(String timestamp) {
        return timestamp != null ? Instant.parse(timestamp) : null;
    }

    /** Oldest first by the time {@code time} reads from each element. */
    public static <T> Comparator<T> byTime(Function<? super T, String> time) {
        return Comparator.comparing(element -> parse(time.apply(element)), NULLS_FIRST);
    }

    public static int compare(String a, String b) {
        return NULLS_FIRST.compare(parse(a), parse(b));
    }

    /** The later of two timestamps, as given; {@code a} when they name the same instant. */
    public static String latest(String a, String b) {
        return compare(b, a) > 0 ? b : a;
    }
}
