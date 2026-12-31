package io.floci.oci.services.functions;

import io.floci.core.json.CoreJackson;
import io.floci.oci.core.common.OciContext;
import io.floci.oci.core.common.RequestContextPropagation;
import io.floci.oci.core.common.ServiceLogs;
import io.floci.oci.services.functions.model.StoredApplication;
import io.floci.oci.services.functions.model.StoredFunction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

/**
 * Writes the {@code invoke} log of an application: Oracle's start and end entries around each invocation, and one
 * entry for each line the function printed
 * (<a href="https://docs.oracle.com/en-us/iaas/Content/Logging/Reference/details_for_functions.htm">Details for
 * Functions</a>).
 *
 * <p>The lines come from fnserver's debug log, read a second after the answer, on another thread. Each carries the id
 * of its call, except one that reaches fnserver just after the answer: that one carries only its container, which
 * serves one call at a time. Nothing is read unless a log is there to take the lines.
 */
@ApplicationScoped
class FunctionInvocationLog {

    /** Writes nothing. */
    static final FunctionInvocationLog NONE =
            new FunctionInvocationLog(ServiceLogs.NONE, null, null, UnaryOperator.identity(), Duration.ZERO);

    private static final Logger LOG = Logger.getLogger(FunctionInvocationLog.class);
    private static final ObjectMapper MAPPER = CoreJackson.jsonMapper();
    private static final String SERVICE = "functions";
    private static final String CATEGORY = "invoke";
    private static final String TYPE = "com.oraclecloud.functions.application.functioninvoke";

    private final ServiceLogs logs;
    private final FnServerManager fnServer;
    private final OciContext ociContext;
    private final UnaryOperator<Runnable> inRequestContext;
    private final Duration outputDelay;

    @Inject
    FunctionInvocationLog(Instance<ServiceLogs> logs, FnServerManager fnServer, OciContext ociContext,
                          RequestContextPropagation contextPropagation) {
        this(ServiceLogs.of(logs), fnServer, ociContext, contextPropagation::withCurrentContext,
                Duration.ofSeconds(1));
    }

    FunctionInvocationLog(ServiceLogs logs, FnServerManager fnServer, OciContext ociContext,
                          UnaryOperator<Runnable> inRequestContext, Duration outputDelay) {
        this.logs = logs;
        this.fnServer = fnServer;
        this.ociContext = ociContext;
        this.inRequestContext = inRequestContext;
        this.outputDelay = outputDelay;
    }

    /** Starts the invocation of {@code fn}, which ends with {@code served} or {@code failed}. */
    Invocation begin(StoredApplication application, StoredFunction fn) {
        if (!logs.receives(SERVICE, CATEGORY, application.getId())) {
            return new Invocation(null, null, null);
        }
        Invocation invocation = new Invocation(application, fn, ociContext.requestId());
        invocation.write("Received function invocation request");
        return invocation;
    }

    final class Invocation {

        private final StoredApplication application;
        private final StoredFunction fn;
        private final String requestId;
        private final Instant started = Instant.now();
        private String callId;
        private boolean ended;

        private Invocation(StoredApplication application, StoredFunction fn, String requestId) {
            this.application = application;
            this.fn = fn;
            this.requestId = requestId;
        }

        /** The id fnserver gave the call, which its log lines carry; null when the call never reached it. */
        void calledAs(String callId) {
            this.callId = callId;
        }

        void served() {
            end("");
        }

        void failed(int status, String message) {
            end(" with error code " + status + " - " + reason(message));
        }

        private void end(String outcome) {
            if (application == null || ended) {
                return;
            }
            ended = true;
            double seconds = Duration.between(started, Instant.now()).toMillis() / 1000.0;
            write("Served function invocation request in " + seconds + " seconds" + outcome);
            if (callId != null) {
                Thread.ofVirtual().name("function-output-" + callId).start(inRequestContext.apply(this::writeOutput));
            }
        }

        private void write(String message) {
            logs.write(SERVICE, CATEGORY, application.getId(), List.of(entry(Instant.now(), message, null)));
        }

        private void writeOutput() {
            try {
                Thread.sleep(outputDelay);
                Output output = new Output(this);
                if (!fnServer.readLogLines(started, output::read)) {
                    LOG.warnv("What function {0} printed in call {1} may be incomplete: fnserver''s log took too long",
                            fn.getId(), callId);
                }
                List<ServiceLogs.Entry> printed = output.entries();
                if (!printed.isEmpty()) {
                    logs.write(SERVICE, CATEGORY, application.getId(), printed);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (RuntimeException e) {
                LOG.warnv("Could not read what function {0} printed: {1}", fn.getId(), e.getMessage());
            }
        }

        /** The application's {@code lineFormat} JSON keeps a line that is valid JSON as JSON. */
        private Object lineOf(String message) {
            if (application.getSettings() != null
                    && application.getSettings().get("logging") instanceof Map<?, ?> logging
                    && "JSON".equals(logging.get("lineFormat"))) {
                try {
                    return MAPPER.readValue(message, Object.class);
                } catch (JacksonException e) {
                    LOG.tracev("Not a JSON line, kept as text: {0}", e.getOriginalMessage());
                }
            }
            return message;
        }

        private ServiceLogs.Entry entry(Instant time, Object message, String src) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("applicationId", application.getId());
            data.put("functionId", fn.getId());
            data.put("requestId", requestId);
            data.put("opcRequestId", requestId);
            if (src != null) {
                data.put("src", src);
            }
            data.put("message", message);
            return new ServiceLogs.Entry(TYPE, application.getDisplayName(), fn.getDisplayName(), time, data);
        }
    }

    /** The lines the function printed in one call, up to the next call its container serves. */
    private static final class Output {

        private final Invocation invocation;
        private final List<ServiceLogs.Entry> entries = new ArrayList<>();
        private String container;
        private boolean ended;

        private Output(Invocation invocation) {
            this.invocation = invocation;
        }

        private synchronized List<ServiceLogs.Entry> entries() {
            return List.copyOf(entries);
        }

        /** Takes the next line of fnserver's log. */
        private synchronized void read(String line) {
            if (ended || !line.contains(invocation.callId) && (container == null || !line.contains(container))) {
                return;
            }
            JsonNode logged = parse(line);
            boolean ofThisCall = invocation.callId.equals(logged.path("call_id").asString(""));
            boolean inItsContainer = container != null && container.equals(logged.path("container_id").asString(""));
            if (ofThisCall && logged.path("user_log").asBoolean(false)
                    || inItsContainer && "stderr".equals(logged.path("tag").asString(""))) {
                add(logged);
            } else if ("starting call".equals(logged.path("msg").asString(""))) {
                if (ofThisCall) {
                    container = logged.path("container_id").asString(null);
                } else if (inItsContainer) {
                    ended = true;
                }
            }
        }

        private void add(JsonNode logged) {
            String message = logged.path("msg").asString("").stripTrailing();
            if (message.isEmpty()) {
                return;
            }
            try {
                Instant time = OffsetDateTime.parse(logged.path("time").asString("")).toInstant();
                ServiceLogs.Entry entry = invocation.entry(time, invocation.lineOf(message), "STDERR");
                if (container != null) {
                    entry.data().put("containerId", container);
                }
                entries.add(entry);
            } catch (DateTimeParseException e) {
                LOG.debugv("Skipped a line of fnserver''s log: {0}", e.getMessage());
            }
        }

        private static JsonNode parse(String line) {
            try {
                return MAPPER.readTree(line);
            } catch (JacksonException e) {
                LOG.debugv("Skipped a line of fnserver''s log: {0}", e.getOriginalMessage());
                return MAPPER.missingNode();
            }
        }
    }

    /** fnserver answers a failure with {@code {"message": "..."}}; the text of any other one is the reason. */
    private static String reason(String message) {
        try {
            String text = MAPPER.readTree(message).path("message").asString("");
            return text.isEmpty() ? message : text;
        } catch (JacksonException e) {
            return message;
        }
    }
}
