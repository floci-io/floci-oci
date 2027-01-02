package io.floci.oci.services.connectorhub;

import io.floci.oci.services.connectorhub.model.StoredServiceConnector;
import io.floci.oci.services.logging.LoggingService;
import io.floci.oci.services.streaming.StreamingService;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/** Reads what a connector has not delivered yet from its stream or its logs. */
final class ConnectorSource {

    /**
     * "The retention period for the Logging source in Connector Hub is 24 hours" (overview.htm), which is also the
     * shortest one a stream can have.
     */
    private static final int LOG_RETENTION_HOURS = 24;
    /** How many items one read takes of each partition or log. */
    static final int READ = 1000;

    /**
     * One item of a source.
     *
     * @param position which of a connector's positions it moves: a stream partition or a log
     * @param next     that position once the item is delivered
     * @param stored   when the source stored it, which its retention period counts from
     * @param json     the item as a target gets it, or null when a log filter leaves it out
     * @param key      its message key in base64, or null
     * @param value    its message value in base64
     */
    record Item(String position, long next, Instant time, Instant stored, byte[] json, String key, String value) {
    }

    private final StreamingService streaming;
    private final LoggingService logging;
    private final ObjectMapper mapper;
    private final Clock clock;

    ConnectorSource(StreamingService streaming, LoggingService logging, ObjectMapper mapper, Clock clock) {
        this.streaming = streaming;
        this.logging = logging;
        this.mapper = mapper;
        this.clock = clock;
    }

    /** The next items after {@code positions}, which it moves past them; empty when there is nothing new. */
    List<Item> read(StoredServiceConnector connector, Map<String, Long> positions) {
        return "streaming".equals(connector.getSource().get("kind"))
                ? readStream(connector, positions)
                : readLogs(connector, positions);
    }

    /** The start of the retention period of the source: 24 hours for logs, what the stream sets for a stream. */
    Instant retainedAfter(StoredServiceConnector connector) {
        int hours = "streaming".equals(connector.getSource().get("kind"))
                ? Math.max(LOG_RETENTION_HOURS, streaming.getStream(
                        (String) connector.getSource().get("streamId")).getRetentionInHours())
                : LOG_RETENTION_HOURS;
        return clock.instant().minus(Duration.ofHours(hours));
    }

    private List<Item> readStream(StoredServiceConnector connector, Map<String, Long> positions) {
        String streamId = (String) connector.getSource().get("streamId");
        int partitions = streaming.getStream(streamId).getPartitions();
        List<Item> items = new ArrayList<>();
        for (int partition = 0; partition < partitions; partition++) {
            String position = String.valueOf(partition);
            Long from = positions.get(position);
            if (from == null) {
                from = firstOffset(connector, streamId, partition);
                positions.put(position, from);
            }
            for (Map<String, Object> message : streaming.readPartition(streamId, partition, from, READ)) {
                Instant time = Instant.parse((String) message.get("timestamp"));
                items.add(new Item(position, ((Number) message.get("offset")).longValue() + 1,
                        time, time, mapper.writeValueAsBytes(message),
                        (String) message.get("key"), (String) message.get("value")));
                positions.put(position, items.getLast().next());
            }
        }
        return items;
    }

    /**
     * {@code LATEST} is what was published after the connector was created, whenever its first run succeeds. A Kafka
     * broker keeps milliseconds, so a finer start would leave out a message published right after it.
     */
    private long firstOffset(StoredServiceConnector connector, String streamId, int partition) {
        if (connector.getSource().get("cursor") instanceof Map<?, ?> cursor
                && "TRIM_HORIZON".equals(cursor.get("kind"))) {
            return 0;
        }
        Instant start = Instant.ofEpochMilli(Instant.parse(connector.getReadFrom()).toEpochMilli());
        return streaming.offsetAtTime(streamId, partition, start);
    }

    /**
     * Entries of one PutLogs call share their time. Until the last of them is delivered the position stays before
     * that time, so a restart reads them all again instead of losing the rest.
     */
    private List<Item> readLogs(StoredServiceConnector connector, Map<String, Long> positions) {
        List<Predicate<Map<String, Object>>> filters = connector.getTasks().stream()
                .map(task -> LoggingService.condition((String) task.get("condition"))).toList();
        Instant retained = retainedAfter(connector);
        Instant created = Instant.parse(connector.getReadFrom());
        long start = nanos(created.isAfter(retained) ? created : retained);
        List<Item> items = new ArrayList<>();
        for (Object source : (List<?>) connector.getSource().get("logSources")) {
            Map<?, ?> logSource = (Map<?, ?>) source;
            List<LoggingService.Ingested> entries = logging.ingestedAfter((String) logSource.get("compartmentId"),
                    (String) logSource.get("logGroupId"), (String) logSource.get("logId"),
                    logId -> Math.max(start, positions.getOrDefault(logId, start)), READ);
            for (int i = 0; i < entries.size(); i++) {
                LoggingService.Ingested entry = entries.get(i);
                boolean more = i + 1 < entries.size() && entries.get(i + 1).logId().equals(entry.logId())
                        && entries.get(i + 1).at() == entry.at();
                long next = more ? entry.at() - 1 : entry.at();
                items.add(item(entry, next, filters));
                positions.put(entry.logId(), entry.at());
            }
        }
        return items;
    }

    private Item item(LoggingService.Ingested entry, long next, List<Predicate<Map<String, Object>>> filters) {
        Instant time = Instant.ofEpochMilli(((Number) entry.row().get("datetime")).longValue());
        Instant stored = Instant.ofEpochSecond(0, entry.at());
        if (!filters.stream().allMatch(filter -> filter.test(entry.row()))) {
            return new Item(entry.logId(), next, time, stored, null, null, null);
        }
        byte[] json = mapper.writeValueAsBytes(entry.row().get("logContent"));
        return new Item(entry.logId(), next, time, stored, json, null, Base64.getEncoder().encodeToString(json));
    }

    private static long nanos(Instant instant) {
        return Math.addExact(Math.multiplyExact(instant.getEpochSecond(), 1_000_000_000L), instant.getNano());
    }
}
