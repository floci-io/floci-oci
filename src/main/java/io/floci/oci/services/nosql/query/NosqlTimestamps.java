package io.floci.oci.services.nosql.query;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.chrono.IsoChronology;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.ResolverStyle;
import java.time.temporal.ChronoField;
import java.time.temporal.TemporalAccessor;
import java.util.Locale;
import java.util.Optional;

/**
 * TIMESTAMP values. A row keeps the ISO 8601 text it was written with unless its column keeps fewer
 * fractional digits ({@link #toPrecision}), and one instant has many
 * spellings ({@code 2026-01-01}, {@code 2026-01-01T00:00:00Z}, {@code 2026-01-01T02:00:00.000+02:00}),
 * so keys and comparisons go by the instant a text names.
 */
public final class NosqlTimestamps {

    /** The most fractional digits a TIMESTAMP keeps, and what one declared without a precision keeps here. */
    public static final int MAX_PRECISION = 9;

    /** ISO 8601 with an optional numeric offset; a bracketed region ID is not a TIMESTAMP. */
    private static final DateTimeFormatter DATE_TIME = new DateTimeFormatterBuilder().parseCaseInsensitive()
            .append(DateTimeFormatter.ISO_LOCAL_DATE_TIME).optionalStart().parseLenient().appendOffsetId()
            .parseStrict().optionalEnd().toFormatter(Locale.ROOT)
            .withResolverStyle(ResolverStyle.STRICT).withChronology(IsoChronology.INSTANCE);

    /** The latest TIMESTAMP, Oracle's {@code max} in nosql-java-sdk {@code TimestampTest}. */
    private static final Instant MAX = Instant.parse("9999-12-31T23:59:59.999999999Z");

    private NosqlTimestamps() {
    }

    /** The instant {@code text} names, in UTC when it gives no offset; empty when it is not a timestamp. */
    public static Optional<Instant> parse(String text) {
        try {
            if (text.indexOf('T') < 0 && text.indexOf('t') < 0) {
                return Optional.of(LocalDate.parse(text).atStartOfDay(ZoneOffset.UTC).toInstant());
            }
            TemporalAccessor parsed = DATE_TIME.parseBest(text, OffsetDateTime::from,
                    LocalDateTime::from);
            return Optional.of(parsed instanceof OffsetDateTime offset ? offset.toInstant()
                    : ((LocalDateTime) parsed).toInstant(ZoneOffset.UTC));
        } catch (DateTimeException notATimestamp) {
            return Optional.empty();
        }
    }

    /**
     * The {@code p} of a type spelled {@code TIMESTAMP(p)}, at most {@link #MAX_PRECISION}: a table saved
     * before the DDL parser checked the precision may declare more.
     */
    public static int precisionOf(String type) {
        int open = type.indexOf('(');
        return open < 0 ? MAX_PRECISION
                : Math.clamp(Long.parseLong(type.substring(open + 1, type.indexOf(')')).trim()), 0, MAX_PRECISION);
    }

    /**
     * {@code instant} with {@code precision} fractional digits, rounded half up, as Oracle's driver tests
     * expect of a TIMESTAMP(p) column (nosql-java-sdk {@code TimestampTest.roundUp}). One that would pass
     * the latest TIMESTAMP is truncated instead, as there.
     */
    public static Instant round(Instant instant, int precision) {
        long unit = 1;
        for (int digits = Math.clamp(precision, 0, MAX_PRECISION); digits < MAX_PRECISION; digits++) {
            unit *= 10;
        }
        long excess = instant.getLong(ChronoField.NANO_OF_SECOND) % unit;
        Instant truncated = instant.minusNanos(excess);
        if (excess == 0 || excess * 2 < unit) {
            return truncated;
        }
        Instant up = truncated.plusNanos(unit);
        return up.isAfter(MAX) ? truncated : up;
    }

    /**
     * {@code text} as a TIMESTAMP(precision) column stores it: unchanged when the column can hold its
     * instant or it is not a timestamp, else the rounded instant in UTC with {@code precision} digits.
     */
    public static String toPrecision(String text, int precision) {
        Optional<Instant> instant = parse(text);
        if (instant.isEmpty()) {
            return text;
        }
        Instant rounded = round(instant.get(), precision);
        return rounded.equals(instant.get()) ? text
                : new DateTimeFormatterBuilder().appendInstant(precision).toFormatter(Locale.ROOT).format(rounded);
    }
}
