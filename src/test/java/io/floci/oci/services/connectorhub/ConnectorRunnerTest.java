package io.floci.oci.services.connectorhub;

import io.floci.core.json.CoreJackson;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageFactory;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.OciContext;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.workrequest.WorkRequestService;
import io.floci.oci.services.connectorhub.model.StoredServiceConnector;
import io.floci.oci.services.functions.FunctionsService;
import io.floci.oci.services.logging.LoggingService;
import io.floci.oci.services.objectstorage.ObjectStorageService;
import io.floci.oci.services.streaming.StreamingService;
import io.floci.oci.services.streaming.model.StoredStream;
import io.floci.oci.testing.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Batching, retries and positions of {@link ConnectorRunner}, with a stream or a log as source and a function as target. */
class ConnectorRunnerTest {

    private static final String COMPARTMENT = "ocid1.compartment.oc1..schtest";
    private static final String STREAM = "ocid1.stream.oc1.iad.in";
    private static final String FUNCTION = "ocid1.fnfunc.oc1.iad.out";

    private final JsonMapper mapper = CoreJackson.jsonMapper();
    private final List<String> stream = new ArrayList<>();
    private final List<List<String>> invocations = new ArrayList<>();
    private boolean functionFails;
    private Runnable whileInvoked = () -> { };

    private EmulatorConfig config;
    private InMemoryStorage<String, StoredServiceConnector> store;
    private StreamingService streaming;
    private LoggingService logging;
    private FunctionsService functions;
    private MutableClock clock;
    private ConnectorHubService connectors;
    private ConnectorRunner runner;

    @BeforeEach
    void setUp() {
        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        lenient().when(config.defaultRealm()).thenReturn("oc1");
        lenient().when(config.defaultRegion()).thenReturn("us-ashburn-1");
        lenient().when(config.defaultTenancyId()).thenReturn("ocid1.tenancy.oc1..schtest");
        lenient().when(config.services().connectorhub().defaultBatchTimeSeconds()).thenReturn(5L);
        lenient().when(config.services().streaming().enabled()).thenReturn(true);
        lenient().when(config.services().logging().enabled()).thenReturn(true);
        lenient().when(config.services().functions().enabled()).thenReturn(true);
        store = new InMemoryStorage<>();
        clock = new MutableClock();
        StorageFactory storageFactory = mock(StorageFactory.class);
        lenient().when(storageFactory.create(any(), any(), any())).thenAnswer(call -> new InMemoryStorage<>());
        logging = new LoggingService(storageFactory, new WorkRequestService(new InMemoryStorage<>(), config), config,
                OciContext.fromConfig(config), null, mapper);
        streaming = mock(StreamingService.class);
        StoredStream one = new StoredStream();
        one.setPartitions(1);
        one.setRetentionInHours(48);
        lenient().when(streaming.getStream(STREAM)).thenReturn(one);
        lenient().when(streaming.offsetAtTime(eq(STREAM), eq(0), any())).thenAnswer(call -> (long) stream.size());
        lenient().when(streaming.readPartition(eq(STREAM), eq(0), anyLong(), anyInt())).thenAnswer(call -> {
            long from = call.getArgument(2);
            List<Map<String, Object>> messages = new ArrayList<>();
            for (long offset = from; offset < stream.size(); offset++) {
                Map<String, Object> message = new LinkedHashMap<>();
                message.put("stream", "in");
                message.put("partition", "0");
                message.put("key", null);
                message.put("value", Base64.getEncoder().encodeToString(stream.get((int) offset).getBytes()));
                message.put("offset", offset);
                message.put("timestamp", "2026-01-01T00:00:00Z");
                messages.add(message);
            }
            return messages;
        });
        functions = mock(FunctionsService.class);
        lenient().when(functions.invoke(eq(FUNCTION), any(), eq("application/json"))).thenAnswer(call -> {
            whileInvoked.run();
            if (functionFails) {
                throw OciException.internalServerError("Function invocation failed (502)");
            }
            List<String> items = new ArrayList<>();
            for (JsonNode item : mapper.readTree((byte[]) call.getArgument(1))) {
                items.add(item.has("value")
                        ? new String(Base64.getDecoder().decode(item.get("value").asString()))
                        : item.get("data").asString());
            }
            invocations.add(items);
            return null;
        });
        start(Runnable::run);
    }

    /** A service and runner on the same storage, as after a restart. */
    private void start(Executor workers) {
        connectors = new ConnectorHubService(store, config, null,
                new WorkRequestService(new InMemoryStorage<>(), config), OciContext.fromConfig(config),
                () -> "test-namespace", clock);
        runner = new ConnectorRunner(connectors, config, streaming, logging, mock(ObjectStorageService.class),
                functions, (tenancy, region, task) -> task.run(), mapper, workers, clock);
    }

    private String connect(Map<String, Object> source, Map<String, Object> limits, List<Map<String, Object>> tasks) {
        Map<String, Object> target = new HashMap<>(limits);
        target.put("kind", "functions");
        target.put("functionId", FUNCTION);
        connectors.create(Map.of("compartmentId", COMPARTMENT, "displayName", "to-function", "source", source,
                "target", target, "tasks", tasks));
        return connectors.list(COMPARTMENT, null, null, null, null).getFirst().getId();
    }

    private String connectStream(String cursor, Map<String, Object> limits) {
        return connect(Map.of("kind", "streaming", "streamId", STREAM, "cursor", Map.of("kind", cursor)), limits,
                List.of());
    }

    private void pollAfter(Duration time) {
        clock.advance(time);
        runner.poll();
    }

    @Test
    void aBatchIsSentWhenItIsDueAndNotBefore() {
        connectStream("TRIM_HORIZON", Map.of("batchTimeInSec", 60));
        stream.add("a");
        runner.poll();
        stream.add("b");
        pollAfter(Duration.ofSeconds(50));
        assertEquals(List.of(), invocations);

        pollAfter(Duration.ofSeconds(10));

        assertEquals(List.of(List.of("a", "b")), invocations);
        pollAfter(Duration.ofSeconds(60));
        assertEquals(1, invocations.size(), "nothing is sent twice");
    }

    @Test
    void fullBatchesDoNotWait() {
        connectStream("TRIM_HORIZON", Map.of("batchSizeInNum", 2, "batchTimeInSec", 60));
        stream.addAll(List.of("a", "b", "c", "d", "e"));

        runner.poll();

        assertEquals(List.of(List.of("a", "b"), List.of("c", "d")), invocations);
        pollAfter(Duration.ofSeconds(60));
        assertEquals(List.of("e"), invocations.getLast());
    }

    @Test
    void aBatchStaysUnderItsSizeAndABiggerItemGoesAlone() {
        connectStream("TRIM_HORIZON", Map.of("batchSizeInKbs", 1));
        String large = "x".repeat(2000);
        stream.addAll(List.of("a", large, "b"));

        runner.poll();
        pollAfter(Duration.ofSeconds(5));

        assertEquals(List.of(List.of("a"), List.of(large), List.of("b")), invocations);
    }

    @ParameterizedTest
    @CsvSource({"1024, 1", "1025, 2"})
    void aFunctionPayloadIsExactlyAsLargeAsItsLimitAtMost(int listBytes, int expected) {
        List<Integer> payloads = new ArrayList<>();
        lenient().when(functions.invoke(eq(FUNCTION), any(), eq("application/json"))).thenAnswer(call -> {
            payloads.add(((byte[]) call.getArgument(1)).length);
            return null;
        });
        Map<String, Object> message = new HashMap<>(Map.of("offset", 0, "timestamp", "2026-01-01T00:00:00Z",
                "value", ""));
        int empty = 2 * mapper.writeValueAsBytes(message).length + "[,]".length();
        Map<String, Object> padded = new HashMap<>(message);
        padded.put("value", "x".repeat(listBytes - empty));
        lenient().when(streaming.readPartition(eq(STREAM), eq(0), anyLong(), anyInt()))
                .thenReturn(List.of(message, padded)).thenReturn(List.of());
        connectStream("TRIM_HORIZON", Map.of("batchSizeInKbs", 1, "batchTimeInSec", 60));

        runner.poll();
        pollAfter(Duration.ofSeconds(60));

        assertEquals(expected, payloads.size());
        assertTrue(payloads.stream().allMatch(bytes -> bytes <= 1024), payloads.toString());
    }

    @Test
    @Timeout(value = 20, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aSourceThatNeverRunsDryDoesNotHoldBackADueBatch() {
        connectStream("TRIM_HORIZON", Map.of("batchTimeInSec", 3));
        lenient().when(streaming.readPartition(eq(STREAM), eq(0), anyLong(), anyInt())).thenAnswer(call -> {
            clock.advance(Duration.ofSeconds(1));
            long offset = call.getArgument(2);
            return List.of(Map.of("offset", offset, "timestamp", "2026-01-01T00:00:00Z",
                    "value", Base64.getEncoder().encodeToString("a".getBytes())));
        });

        runner.poll();

        assertEquals(List.of("a", "a", "a"), invocations.getFirst().subList(0, 3));
        assertTrue(invocations.getFirst().size() <= 4, invocations.toString());
    }

    @Test
    @Timeout(value = 20, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aConnectorFromAStreamToItselfEndsItsStep() {
        when(streaming.putMessages(eq(STREAM), any())).thenAnswer(call -> {
            List<Map<String, Object>> messages = call.getArgument(1);
            for (Map<String, Object> message : messages) {
                stream.add(new String(Base64.getDecoder().decode((String) message.get("value"))));
            }
            return List.of();
        });
        connectors.create(Map.of("compartmentId", COMPARTMENT, "displayName", "loop",
                "source", Map.of("kind", "streaming", "streamId", STREAM, "cursor", Map.of("kind", "TRIM_HORIZON")),
                "target", Map.of("kind", "streaming", "streamId", STREAM)));
        stream.add("a");

        runner.poll();

        assertEquals(Collections.nCopies(11, "a"), stream);
    }

    @Test
    void latestLeavesOutWhatWasInTheStreamBefore() {
        stream.add("old");
        connectStream("LATEST", Map.of("batchSizeInNum", 1));
        runner.poll();
        stream.add("new");

        runner.poll();

        assertEquals(List.of(List.of("new")), invocations);
    }

    @Test
    void aFailedBatchIsSentAgainBeforeTheNext() {
        String id = connectStream("TRIM_HORIZON", Map.of("batchSizeInNum", 1));
        stream.addAll(List.of("a", "b"));
        functionFails = true;
        runner.poll();
        assertEquals(Map.of(), connectors.get(id).getPositions());
        functionFails = false;
        runner.poll();
        assertEquals(List.of(), invocations, "it waits before it tries again");

        pollAfter(Duration.ofSeconds(2));

        assertEquals(List.of(List.of("a"), List.of("b")), invocations);
        assertEquals(Map.of("0", 2L), connectors.get(id).getPositions());
    }

    @Test
    void aBatchThatFailsBeyondTheRetentionOfItsStreamIsDroppedForGood() {
        String id = connectStream("TRIM_HORIZON", Map.of("batchSizeInNum", 1));
        stream.addAll(List.of("a", "b"));
        functionFails = true;
        runner.poll();
        pollAfter(Duration.ofHours(47));
        assertEquals(Map.of(), connectors.get(id).getPositions());
        functionFails = false;

        pollAfter(Duration.ofHours(1));

        assertEquals(List.of(), invocations);
        assertEquals(Map.of("0", 2L), connectors.get(id).getPositions());
        start(Runnable::run);
        stream.add("c");
        runner.poll();
        assertEquals(List.of(List.of("c")), invocations);
    }

    @Test
    void aRetentionShorterThanAStreamCanHaveDropsNothingEarly() {
        streaming.getStream(STREAM).setRetentionInHours(0);
        connectStream("TRIM_HORIZON", Map.of("batchSizeInNum", 1));
        stream.add("a");
        functionFails = true;
        runner.poll();
        functionFails = false;

        pollAfter(Duration.ofHours(23));

        assertEquals(List.of(List.of("a")), invocations);
    }

    @Test
    void aReadThatFailsHalfwayLosesNothing() {
        StoredStream two = new StoredStream();
        two.setPartitions(2);
        lenient().when(streaming.getStream(STREAM)).thenReturn(two);
        lenient().when(streaming.readPartition(eq(STREAM), eq(1), anyLong(), anyInt()))
                .thenThrow(OciException.internalServerError("Broker is not available")).thenReturn(List.of());
        connectStream("TRIM_HORIZON", Map.of("batchSizeInNum", 1));
        stream.add("a");
        runner.poll();
        assertEquals(List.of(), invocations);

        pollAfter(Duration.ofSeconds(2));

        assertEquals(List.of(List.of("a")), invocations);
    }

    @Test
    void aRestartGoesOnAfterTheLastDeliveredBatch() {
        connectStream("TRIM_HORIZON", Map.of("batchSizeInNum", 2));
        stream.addAll(List.of("a", "b", "c"));
        runner.poll();

        start(Runnable::run);
        runner.poll();
        pollAfter(Duration.ofSeconds(5));

        assertEquals(List.of(List.of("a", "b"), List.of("c")), invocations);
    }

    @Test
    void aNewTargetStartsOverAndAnInactiveConnectorMovesNothing() {
        String id = connectStream("TRIM_HORIZON", Map.of("batchSizeInNum", 1));
        stream.add("a");
        runner.poll();
        connectors.deactivate(id, null);
        stream.add("b");
        runner.poll();
        assertEquals(List.of(List.of("a")), invocations);

        connectors.activate(id, null);
        connectors.update(id, Map.of("target", Map.of("kind", "functions", "functionId", FUNCTION,
                "batchSizeInNum", 2)), null);
        runner.poll();

        assertEquals(List.of(List.of("a"), List.of("a", "b")), invocations);
    }

    @Test
    void aConnectorDeletedDuringADeliveryStaysDeletedAndSendsNoMore() {
        String id = connectStream("TRIM_HORIZON", Map.of("batchSizeInNum", 1));
        stream.addAll(List.of("a", "b"));
        whileInvoked = () -> connectors.delete(id, null);

        runner.poll();

        assertEquals(List.of(List.of("a")), invocations);
        assertEquals("DELETED", connectors.get(id).getLifecycleState());
    }

    @Test
    void aSlowConnectorIsNotStartedTwice() {
        List<Runnable> queued = new ArrayList<>();
        start(queued::add);
        connectStream("TRIM_HORIZON", Map.of("batchSizeInNum", 1));

        runner.poll();
        runner.poll();
        assertEquals(1, queued.size());

        queued.removeFirst().run();
        runner.poll();
        assertEquals(1, queued.size());
    }

    @Test
    void aDisabledTargetGetsNothing() {
        lenient().when(config.services().functions().enabled()).thenReturn(false);
        connectStream("TRIM_HORIZON", Map.of("batchSizeInNum", 1));
        stream.add("a");

        runner.poll();

        assertEquals(List.of(), invocations);
    }

    /** The restart is between the two halves of one PutLogs call, and must lose nothing of it. */
    @Test
    void aLogConnectorFiltersAndSplitsTheEntriesOfOneCall() {
        String logId = log();
        put(logId, "before");
        syncClock();
        String id = connect(Map.of("kind", "logging", "logSources", List.of(Map.of("compartmentId", COMPARTMENT),
                        Map.of("compartmentId", COMPARTMENT, "logId", logId))),
                Map.of("batchSizeInNum", 2), List.of(Map.of("kind", "logRule", "condition", "data != 'debug'")));
        syncClock();
        put(logId, "a", "debug", "b", "c");

        runner.poll();
        assertEquals(List.of(List.of("a", "b")), invocations);

        start(Runnable::run);
        runner.poll();
        pollAfter(Duration.ofSeconds(5));

        assertEquals(List.of(List.of("a", "b"), List.of("a", "b"), List.of("c")), invocations);
        long delivered = connectors.get(id).getPositions().get(logId);
        put(logId, "d");
        start(Runnable::run);
        runner.poll();
        pollAfter(Duration.ofSeconds(5));
        assertEquals(List.of("d"), invocations.getLast());
        assertEquals(4, invocations.size());
        assertTrue(connectors.get(id).getPositions().get(logId) > delivered);
    }

    /** The entries say they are two days old. What counts is when they were stored. */
    @Test
    void logEntriesThatFailFor24HoursAreDroppedAndLaterOnesMove() {
        String logId = log();
        syncClock();
        connect(Map.of("kind", "logging", "logSources", List.of(Map.of("compartmentId", COMPARTMENT))),
                Map.of("batchSizeInNum", 1), List.of());
        syncClock();
        put(logId, "a", "b");
        syncClock();
        functionFails = true;
        runner.poll();
        put(logId, "c");
        pollAfter(Duration.ofHours(23));
        assertEquals(List.of(), invocations);
        functionFails = false;

        pollAfter(Duration.ofHours(1).minusMillis(10));

        assertEquals(List.of(List.of("c")), invocations);
    }

    /** Moves the clock to the real time, which stamps log entries, and lets that pass the clock's again. */
    private void syncClock() {
        try {
            Thread.sleep(20);
            clock.advance(Duration.between(clock.instant(), Instant.now()));
            Thread.sleep(20);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private String log() {
        logging.createLogGroup(Map.of("compartmentId", COMPARTMENT, "displayName", "app"));
        String groupId = logging.listLogGroups(COMPARTMENT, null, null, null, null).getFirst().getId();
        logging.createLog(groupId, Map.of("displayName", "app", "logType", "CUSTOM"));
        return logging.listLogs(groupId, null, null, null, null, null, null, null).getFirst().getId();
    }

    /** An entry's own time may be long before it is stored; a connector moves it all the same. */
    private void put(String logId, String... data) {
        List<Map<String, Object>> entries = new ArrayList<>();
        for (String each : data) {
            entries.add(Map.of("data", each, "id", each));
        }
        logging.putLogs(logId, Map.of("specversion", "1.0", "logEntryBatches", List.of(Map.of("source", "app",
                "type", "app", "defaultlogentrytime", Instant.now().minus(Duration.ofDays(2)).toString(),
                "entries", entries))));
    }
}
