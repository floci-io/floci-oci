package io.floci.oci.services.connectorhub;

import io.floci.oci.core.common.OciException;
import io.floci.oci.services.connectorhub.ConnectorSource.Item;
import io.floci.oci.services.connectorhub.model.StoredServiceConnector;
import io.floci.oci.services.functions.FunctionsService;
import io.floci.oci.services.objectstorage.ObjectStorageService;
import io.floci.oci.services.streaming.StreamingService;
import org.jboss.logging.Logger;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPOutputStream;

/** Writes a batch to a connector's bucket, function or stream. A failure is thrown, and the batch is sent again. */
final class ConnectorTarget {

    private static final Logger LOG = Logger.getLogger(ConnectorTarget.class);
    private static final DateTimeFormatter OBJECT_TIME =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
    /** "Batch rollover size: 100 MB". */
    private static final int OBJECT_MEGABYTES = 100;
    /** "Functions are invoked synchronously with 6 MB of data per invocation". */
    private static final long FUNCTION_PAYLOAD_BYTES = 6L * 1024 * 1024;
    /** A list has one bracket more than the comma or bracket counted with each of its items. */
    private static final int LIST_BRACKET = 1;
    /** PutMessages takes up to 1 MiB in one request. */
    private static final long STREAM_REQUEST_BYTES = 1024L * 1024;

    /** When a batch is sent: at {@code bytes} or {@code items}, or once {@code time} has passed since its first item. */
    record Limits(long bytes, int items, Duration time) {
    }

    private final ObjectStorageService objectStorage;
    private final FunctionsService functions;
    private final StreamingService streaming;
    private final Duration defaultBatchTime;

    ConnectorTarget(ObjectStorageService objectStorage, FunctionsService functions, StreamingService streaming,
                    Duration defaultBatchTime) {
        this.objectStorage = objectStorage;
        this.functions = functions;
        this.streaming = streaming;
        this.defaultBatchTime = defaultBatchTime;
    }

    /** The batch limits of a target; only Object Storage and Functions have settings for them. */
    Limits limits(StoredServiceConnector connector) {
        Map<String, Object> target = connector.getTarget();
        return switch ((String) target.get("kind")) {
            case "objectStorage" -> new Limits(
                    number(target, "batchRolloverSizeInMBs", OBJECT_MEGABYTES) * 1024L * 1024L, Integer.MAX_VALUE,
                    target.get("batchRolloverTimeInMs") instanceof Number millis
                            ? Duration.ofMillis(millis.longValue()) : defaultBatchTime);
            case "functions" -> new Limits(
                    Math.min(FUNCTION_PAYLOAD_BYTES, number(target, "batchSizeInKbs", Integer.MAX_VALUE) * 1024L)
                            - LIST_BRACKET,
                    number(target, "batchSizeInNum", Integer.MAX_VALUE),
                    target.get("batchTimeInSec") instanceof Number seconds
                            ? Duration.ofSeconds(seconds.longValue()) : defaultBatchTime);
            default -> new Limits(STREAM_REQUEST_BYTES, Integer.MAX_VALUE, Duration.ZERO);
        };
    }

    void deliver(StoredServiceConnector connector, List<Item> batch) {
        Map<String, Object> target = connector.getTarget();
        switch ((String) target.get("kind")) {
            case "objectStorage" -> writeObject(connector, batch);
            case "functions" -> functions.invoke((String) target.get("functionId"), jsonArray(batch),
                    "application/json");
            default -> putMessages(connector, (String) target.get("streamId"), batch);
        }
    }

    /**
     * A gzip object with one item per line. The name is the one Oracle documents for a Monitoring source without the
     * parts only metrics have: {@code <prefix>/<connector>/<first time>_<last time>.<sequence>.<type>.gz}.
     */
    private void writeObject(StoredServiceConnector connector, List<Item> batch) {
        Map<String, Object> target = connector.getTarget();
        String namespace = (String) target.get("namespace");
        String bucket = (String) target.get("bucketName");
        if (!objectStorage.namespace().equals(namespace)) {
            throw OciException.namespaceNotFound("The namespace '" + namespace + "' does not exist");
        }
        objectStorage.getBucket(namespace, bucket);
        Instant first = batch.stream().map(Item::time).min(Comparator.naturalOrder()).orElseThrow();
        Instant last = batch.stream().map(Item::time).max(Comparator.naturalOrder()).orElseThrow();
        String prefix = target.get("objectNamePrefix") instanceof String given ? given + "/" : "";
        String name = prefix + connector.getId() + "/" + OBJECT_TIME.format(first) + "_" + OBJECT_TIME.format(last);
        String type = "logging".equals(connector.getSource().get("kind")) ? "log" : "data";
        byte[] content = gzip(batch);
        for (int sequence = 0; ; sequence++) {
            try {
                objectStorage.putObject(namespace, bucket, name + "." + sequence + "." + type + ".gz", content,
                        "application/gzip", null, Map.of(), null, "*");
                return;
            } catch (OciException e) {
                if (e.getHttpStatus() != 412) {
                    throw e;
                }
                LOG.debugv("Object {0}.{1} exists, taking the next sequence number", name, sequence);
            }
        }
    }

    /** One message per item. A message of a stream keeps its key and value; a log entry is the value of its message. */
    private void putMessages(StoredServiceConnector connector, String streamId, List<Item> batch) {
        List<Map<String, Object>> messages = new ArrayList<>();
        for (Item item : batch) {
            Map<String, Object> message = new LinkedHashMap<>();
            message.put("key", item.key());
            message.put("value", item.value());
            messages.add(message);
        }
        for (StreamingService.PutEntryResult result : streaming.putMessages(streamId, messages)) {
            if ("InvalidParameter".equals(result.error())) {
                LOG.warnv("Connector {0}: stream {1} does not take a message, which is dropped: {2}",
                        connector.getId(), streamId, result.errorMessage());
            } else if (result.error() != null) {
                throw OciException.internalServerError("Stream " + streamId + ": " + result.errorMessage());
            }
        }
    }

    private static byte[] jsonArray(List<Item> batch) {
        ByteArrayOutputStream array = new ByteArrayOutputStream();
        for (Item item : batch) {
            array.write(array.size() == 0 ? '[' : ',');
            array.writeBytes(item.json());
        }
        array.write(']');
        return array.toByteArray();
    }

    private static byte[] gzip(List<Item> batch) {
        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(compressed)) {
            for (Item item : batch) {
                gzip.write(item.json());
                gzip.write('\n');
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return compressed.toByteArray();
    }

    private static int number(Map<String, Object> target, String key, int fallback) {
        return target.get(key) instanceof Number number ? number.intValue() : fallback;
    }
}
