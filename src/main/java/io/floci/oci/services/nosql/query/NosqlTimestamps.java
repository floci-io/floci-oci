package io.floci.oci.services.nosql.query;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoField;
import java.time.temporal.TemporalAccessor;
import java.util.Optional;

/**
 * TIMESTAMP values. A row keeps the ISO 8601 text it was written with, and one instant has many
 * spellings ({@code 2026-01-01}, {@code 2026-01-01T00:00:00Z}, {@code 2026-01-01T02:00:00.000+02:00}),
 * so keys and comparisons go by the instant a text names.
 */
public final class NosqlTimestamps {

    private static final int MAX_PRECISION = 9;

    private NosqlTimestamps() {
    }

    /** The instant {@code text} names, in UTC when it gives no offset; empty when it is not a timestamp. */
    public static Optional<Instant> parse(String text) {
        try {
            if (text.indexOf('T') < 0 && text.indexOf('t') < 0) {
                return Optional.of(LocalDate.parse(text).atStartOfDay(ZoneOffset.UTC).toInstant());
            }
            TemporalAccessor parsed = DateTimeFormatter.ISO_DATE_TIME.parseBest(text, OffsetDateTime::from,
                    LocalDateTime::from);
            return Optional.of(parsed instanceof OffsetDateTime offset ? offset.toInstant()
                    : ((LocalDateTime) parsed).toInstant(ZoneOffset.UTC));
        } catch (DateTimeException notATimestamp) {
            return Optional.empty();
        }
    }

    /** {@code instant} with {@code precision} fractional digits, rounded half up. */
    public static Instant round(Instant instant, int precision) {
        long unit = 1;
        for (int digits = Math.clamp(precision, 0, MAX_PRECISION); digits < MAX_PRECISION; digits++) {
            unit *= 10;
        }
        long excess = instant.getLong(ChronoField.NANO_OF_SECOND) % unit;
        return instant.plusNanos(excess * 2 >= unit && excess > 0 ? unit - excess : -excess);
    }
}
