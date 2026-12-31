package io.floci.oci.services.functions;

import io.floci.oci.core.common.OciContext;
import io.floci.oci.core.common.ServiceLogs;
import io.floci.oci.services.functions.model.StoredApplication;
import io.floci.oci.services.functions.model.StoredFunction;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class FunctionInvocationLogTest {

    private static final String PRINTED = """
            {"level":"info","msg":"starting call","call_id":"c1","container_id":"k1","time":"2026-01-01T00:00:00Z"}
            not json, c1
            {"level":"debug","msg":"{\\"order\\":7}\\n","user_log":true,"call_id":"c1","time":"2026-01-01T00:00:01.5Z"}
            {"level":"debug","msg":"other call\\n","user_log":true,"call_id":"c2","time":"2026-01-01T00:00:01Z"}
            {"level":"debug","msg":"\\n","user_log":true,"call_id":"c1","time":"2026-01-01T00:00:02Z"}
            {"level":"debug","msg":"plain\\n","user_log":true,"call_id":"c1","time":"2026-01-01T00:00:03Z"}
            """;

    private final BlockingQueue<List<ServiceLogs.Entry>> written = new LinkedBlockingQueue<>();
    private final FnServerManager fnServer = mock(FnServerManager.class);
    private final StoredApplication application = new StoredApplication();
    private final StoredFunction function = new StoredFunction();
    private boolean enabled = true;
    private FunctionInvocationLog log;

    @BeforeEach
    void setUp() {
        application.setId("app");
        application.setDisplayName("shop");
        function.setId("fn");
        function.setDisplayName("pay");
        OciContext context = mock(OciContext.class);
        when(context.requestId()).thenReturn("request");
        ServiceLogs logs = new ServiceLogs() {
            @Override
            public boolean receives(String service, String category, String resource) {
                return enabled && "functions/invoke/app".equals(service + "/" + category + "/" + resource);
            }

            @Override
            public void write(String service, String category, String resource, List<Entry> entries) {
                written.add(entries);
            }
        };
        log = new FunctionInvocationLog(logs, fnServer, context, UnaryOperator.identity(), Duration.ZERO);
    }

    private void fnServerLogs(String text) {
        when(fnServer.readLogLines(any(), any())).thenAnswer(call -> {
            text.lines().forEach(call.<Consumer<String>>getArgument(1));
            return true;
        });
    }

    private List<ServiceLogs.Entry> next() throws InterruptedException {
        List<ServiceLogs.Entry> entries = written.poll(10, TimeUnit.SECONDS);
        assertNotNull(entries, "nothing was written");
        return entries;
    }

    private static List<Object> messages(List<ServiceLogs.Entry> entries) {
        return entries.stream().map(e -> e.data().get("message")).toList();
    }

    @Test
    void theLinesOfTheCallFollowItsStartAndEnd() throws Exception {
        fnServerLogs(PRINTED);

        FunctionInvocationLog.Invocation invocation = log.begin(application, function);
        invocation.calledAs("c1");
        invocation.served();

        assertEquals(List.of("Received function invocation request"), messages(next()));
        assertTrue(messages(next()).getFirst().toString().startsWith("Served function invocation request in "));
        List<ServiceLogs.Entry> output = next();
        assertEquals(List.of("{\"order\":7}", "plain"), messages(output));
        ServiceLogs.Entry first = output.getFirst();
        assertEquals(Instant.parse("2026-01-01T00:00:01.5Z"), first.time());
        assertEquals("shop", first.source());
        assertEquals("pay", first.subject());
        assertEquals("STDERR", first.data().get("src"));
        assertEquals("request", first.data().get("opcRequestId"));
        assertEquals("k1", first.data().get("containerId"));
    }

    /** As fnserver 0.3.770 logs a line that reaches it after it answered the call. */
    @Test
    void aLineLoggedAfterTheAnswerBelongsToTheLastCallOfItsContainer() throws Exception {
        fnServerLogs("""
                {"msg":"before\\n","tag":"stderr","container_id":"k1","time":"2026-01-01T00:00:00Z"}
                {"msg":"starting call","call_id":"c1","container_id":"k1","time":"2026-01-01T00:00:01Z"}
                {"msg":"docker unpause","call_id":"k1","container_id":"k1","time":"2026-01-01T00:00:01Z"}
                {"msg":"other container\\n","tag":"stderr","container_id":"k2","time":"2026-01-01T00:00:01Z"}
                {"msg":"late\\n","tag":"stderr","container_id":"k1","time":"2026-01-01T00:00:02Z"}
                {"msg":"starting call","call_id":"c2","container_id":"k1","time":"2026-01-01T00:00:03Z"}
                {"msg":"next call\\n","tag":"stderr","container_id":"k1","time":"2026-01-01T00:00:04Z"}
                """);

        FunctionInvocationLog.Invocation invocation = log.begin(application, function);
        invocation.calledAs("c1");
        invocation.served();

        next();
        next();
        assertEquals(List.of("late"), messages(next()));
    }

    @Test
    void theJsonLineFormatKeepsJsonLinesAsJson() throws Exception {
        fnServerLogs(PRINTED);
        application.setSettings(Map.of("logging", Map.of("lineFormat", "JSON")));

        FunctionInvocationLog.Invocation invocation = log.begin(application, function);
        invocation.calledAs("c1");
        invocation.served();

        next();
        next();
        assertEquals(List.of(Map.of("order", 7), "plain"), messages(next()));
    }

    @Test
    void aFailureNamesItsCodeAndReasonOnce() throws Exception {
        FunctionInvocationLog.Invocation invocation = log.begin(application, function);
        invocation.failed(502, "{\"message\":\"function failed\"}");
        invocation.failed(500, "Function invocation failed (502)");

        next();
        assertTrue(messages(next()).getFirst().toString()
                .matches("Served function invocation request in [\\d.]+ seconds with error code 502 - function failed"));
        assertTrue(written.isEmpty());
    }

    @Test
    void withoutALogNothingIsReadOrWritten() {
        enabled = false;

        FunctionInvocationLog.Invocation invocation = log.begin(application, function);
        invocation.calledAs("c1");
        invocation.served();

        assertTrue(written.isEmpty());
        verifyNoInteractions(fnServer);
    }
}
