package io.floci.oci.services.connectorhub;

import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.common.PartitionRunner;
import io.floci.oci.core.common.RequestContextPropagation;
import io.floci.oci.services.connectorhub.ConnectorHubService.Active;
import io.floci.oci.services.connectorhub.ConnectorSource.Item;
import io.floci.oci.services.connectorhub.model.StoredServiceConnector;
import io.floci.oci.services.functions.FunctionsService;
import io.floci.oci.services.logging.LoggingService;
import io.floci.oci.services.objectstorage.ObjectStorageService;
import io.floci.oci.services.streaming.StreamingService;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Moves the data of the active connectors. Every {@code poll-interval-seconds} each one reads what is new in its
 * source and sends the batches that are full or due. A connector works on its own thread and one step at a time, so
 * a slow function holds up only its own connector.
 *
 * <p>Delivery is "at least once", as in OCI: what was delivered is recorded after the target took it, and a batch the
 * target refuses is sent again before any other, until its items are older than the source's retention period. An
 * unfinished batch is only in memory, so a restart reads it again.
 */
@ApplicationScoped
public class ConnectorRunner {

    private static final Logger LOG = Logger.getLogger(ConnectorRunner.class);
    private static final int MAX_RETRY_SECONDS = 60;
    /** Ends the step of a connector whose source never runs dry, as when its target leads back to it. */
    private static final int MAX_READS_PER_STEP = 10;

    /** The work in progress of one connector and generation. Only the thread that set {@code busy} touches the rest. */
    private static final class Run {
        private final String generation;
        private final AtomicBoolean busy = new AtomicBoolean();
        /** How far the source has been read. */
        private Map<String, Long> read;
        /** How far {@code batch} reaches; what it was before the batch is what is stored. */
        private final Map<String, Long> batched;
        private final Deque<Item> pending = new ArrayDeque<>();
        private final List<Item> batch = new ArrayList<>();
        private long batchBytes;
        private Instant batchStart;
        private int readsLeft;
        private int failures;
        private Instant retryAt = Instant.MIN;

        private Run(StoredServiceConnector connector) {
            this.generation = connector.getGeneration();
            this.read = new LinkedHashMap<>(connector.getPositions());
            this.batched = new LinkedHashMap<>(connector.getPositions());
        }
    }

    private final ConnectorHubService connectors;
    private final EmulatorConfig config;
    private final ConnectorSource source;
    private final ConnectorTarget target;
    private final PartitionRunner partitions;
    private final Executor workers;
    private final Clock clock;
    private final Map<String, Run> runs = new ConcurrentHashMap<>();
    private ScheduledExecutorService scheduler;

    @Inject
    public ConnectorRunner(ConnectorHubService connectors, EmulatorConfig config, StreamingService streaming,
                           LoggingService logging, ObjectStorageService objectStorage, FunctionsService functions,
                           RequestContextPropagation requestContexts, ObjectMapper mapper) {
        this(connectors, config, streaming, logging, objectStorage, functions, requestContexts::runAs, mapper,
                Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("connector-", 0).factory()),
                Clock.systemUTC());
    }

    ConnectorRunner(ConnectorHubService connectors, EmulatorConfig config, StreamingService streaming,
                    LoggingService logging, ObjectStorageService objectStorage, FunctionsService functions,
                    PartitionRunner partitions, ObjectMapper mapper, Executor workers, Clock clock) {
        this.connectors = connectors;
        this.config = config;
        this.source = new ConnectorSource(streaming, logging, mapper, clock);
        this.target = new ConnectorTarget(objectStorage, functions, streaming,
                Duration.ofSeconds(config.services().connectorhub().defaultBatchTimeSeconds()));
        this.partitions = partitions;
        this.workers = workers;
        this.clock = clock;
    }

    void onStart(@Observes StartupEvent ev) {
        if (!config.services().connectorhub().enabled()) {
            return;
        }
        long seconds = Math.max(1, config.services().connectorhub().pollIntervalSeconds());
        scheduler = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform()
                .name("connector-hub").daemon(true).factory());
        scheduler.scheduleWithFixedDelay(this::poll, seconds, seconds, TimeUnit.SECONDS);
    }

    @PreDestroy
    void shutdown() {
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
    }

    /** Gives every active connector that is not still working a step. */
    void poll() {
        try {
            Set<String> active = new HashSet<>();
            for (Active each : connectors.active()) {
                StoredServiceConnector connector = each.connector();
                active.add(connector.getId());
                Run run = runs.compute(connector.getId(), (id, current) ->
                        current != null && current.generation.equals(connector.getGeneration())
                                ? current : new Run(connector));
                if (run.busy.compareAndSet(false, true)) {
                    workers.execute(() -> {
                        try {
                            partitions.runAs(each.tenancyId(), each.region(), () -> step(connector, run));
                        } finally {
                            run.busy.set(false);
                        }
                    });
                }
            }
            runs.keySet().retainAll(active);
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not run the connectors");
        }
    }

    private void step(StoredServiceConnector connector, Run run) {
        if (clock.instant().isBefore(run.retryAt)) {
            return;
        }
        try {
            requireEnabled((String) connector.getSource().get("kind"));
            requireEnabled((String) connector.getTarget().get("kind"));
            ConnectorTarget.Limits limits = target.limits(connector);
            run.readsLeft = MAX_READS_PER_STEP;
            if (run.failures > 0) {
                dropExpired(connector, run);
            }
            boolean full = fill(connector, run, limits);
            while (full || isDue(run, limits)) {
                if (!connectors.runs(connector.getId(), run.generation)) {
                    return;
                }
                target.deliver(connector, run.batch);
                connectors.delivered(connector.getId(), run.generation, run.batched);
                LOG.debugv("Connector {0} delivered {1} items", connector.getId(), run.batch.size());
                run.batch.clear();
                run.batchBytes = 0;
                run.failures = 0;
                full = fill(connector, run, limits);
            }
        } catch (RuntimeException e) {
            run.failures++;
            int delay = Math.min(MAX_RETRY_SECONDS, 1 << Math.min(run.failures, 6));
            run.retryAt = clock.instant().plusSeconds(delay);
            LOG.warnv("Connector {0} ({1}) could not move its data, trying again in {2} s: {3}",
                    connector.getDisplayName(), connector.getId(), delay, e.getMessage());
        }
    }

    /**
     * "If the move operation continues to fail beyond the source's retention period, then that batch of data isn't
     * delivered." The position moves past what is dropped, unless newer items of the batch still have to be sent.
     */
    private void dropExpired(StoredServiceConnector connector, Run run) {
        Instant retainedAfter = source.retainedAfter(connector);
        int dropped = run.batch.size();
        run.batch.removeIf(item -> !item.stored().isAfter(retainedAfter));
        dropped -= run.batch.size();
        while (!run.pending.isEmpty() && !run.pending.peek().stored().isAfter(retainedAfter)) {
            Item item = run.pending.remove();
            run.batched.put(item.position(), item.next());
            dropped += item.json() == null ? 0 : 1;
        }
        if (dropped == 0) {
            return;
        }
        run.batchBytes = run.batch.stream().mapToLong(item -> item.json().length + 1L).sum();
        if (run.batch.isEmpty()) {
            connectors.delivered(connector.getId(), run.generation, run.batched);
        }
        LOG.warnv("Connector {0} ({1}) dropped {2} items that it could not move within the retention period",
                connector.getDisplayName(), connector.getId(), dropped);
    }

    /**
     * Adds what the source has to the batch until it is full, and returns whether it is. Every item counts one byte
     * more for the comma or line break after it. A batch that is due does not wait for another read. A read that
     * fails halfway, as when one of several logs is gone, returns nothing, so its positions are kept only once it
     * succeeds.
     */
    private boolean fill(StoredServiceConnector connector, Run run, ConnectorTarget.Limits limits) {
        while (true) {
            if (run.pending.isEmpty()) {
                if (isDue(run, limits) || run.readsLeft == 0) {
                    return false;
                }
                run.readsLeft--;
                Map<String, Long> read = new LinkedHashMap<>(run.read);
                run.pending.addAll(source.read(connector, read));
                run.read = read;
                if (run.pending.isEmpty()) {
                    return false;
                }
            }
            Item item = run.pending.peek();
            if (item.json() != null) {
                long bytes = item.json().length + 1L;
                if (run.batch.size() >= limits.items()
                        || (!run.batch.isEmpty() && run.batchBytes + bytes > limits.bytes())) {
                    return true;
                }
                if (run.batch.isEmpty()) {
                    run.batchStart = clock.instant();
                }
                run.batch.add(item);
                run.batchBytes += bytes;
            }
            run.batched.put(item.position(), item.next());
            run.pending.remove();
        }
    }

    private boolean isDue(Run run, ConnectorTarget.Limits limits) {
        return !run.batch.isEmpty() && (run.batch.size() >= limits.items()
                || !clock.instant().isBefore(run.batchStart.plus(limits.time())));
    }

    /** A disabled service takes no part in a connector, as its API answers no request. */
    private void requireEnabled(String kind) {
        EmulatorConfig.ServicesConfig services = config.services();
        boolean enabled = switch (kind) {
            case "streaming" -> services.streaming().enabled();
            case "logging" -> services.logging().enabled();
            case "objectStorage" -> services.objectstorage().enabled();
            default -> services.functions().enabled();
        };
        if (!enabled) {
            throw OciException.serviceUnavailable("Service " + kind.toLowerCase(Locale.ROOT) + " is not enabled.");
        }
    }
}
