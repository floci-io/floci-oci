package io.floci.oci.services.loadbalancer;

import io.floci.oci.services.loadbalancer.model.StoredBackend;
import io.floci.oci.services.loadbalancer.model.StoredBackendSet;
import io.floci.oci.services.loadbalancer.model.StoredLoadBalancer;
import io.netty.channel.ConnectTimeoutException;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.PoolOptions;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.net.NetClient;
import io.vertx.core.net.NetClientOptions;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.net.ConnectException;
import java.net.UnknownHostException;
import java.time.Clock;
import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Runs each backend set's health checker against its backends, every {@code intervalInMillis},
 * with the HealthChecker fields of oci-go-sdk loadbalancer/health_checker.go: an HTTP GET of
 * {@code urlPath} that must answer {@code returnCode} with a body matching
 * {@code responseBodyRegex}, or a TCP connect, on {@code port} (0 is the backend's port), within
 * {@code timeoutInMillis}. A backend turns CRITICAL after {@code retries} failed checks in a row
 * and OK again after as many passing ones; its first check decides at once (inferred). Each check
 * reports a HealthCheckResult status: OK, INVALID_STATUS_CODE, TIMED_OUT, REGEX_MISMATCH,
 * CONNECT_FAILED, IO_ERROR or OFFLINE.
 *
 * <p>Driver only: the service decides whether health checks run at all.
 */
@ApplicationScoped
public class LoadBalancerHealthChecker {

    private static final Logger LOG = Logger.getLogger(LoadBalancerHealthChecker.class);

    static final String RESULT_OK = "OK";
    static final String RESULT_INVALID_STATUS_CODE = "INVALID_STATUS_CODE";
    static final String RESULT_TIMED_OUT = "TIMED_OUT";
    static final String RESULT_REGEX_MISMATCH = "REGEX_MISMATCH";
    static final String RESULT_CONNECT_FAILED = "CONNECT_FAILED";
    static final String RESULT_IO_ERROR = "IO_ERROR";
    static final String RESULT_OFFLINE = "OFFLINE";
    static final String RESULT_UNKNOWN = "UNKNOWN";
    /** Keeps a misconfigured checker from spinning the event loop. */
    private static final long MIN_INTERVAL_MILLIS = 100;
    /** The client's own timeouts trail the check's, so the check's timer decides TIMED_OUT. */
    private static final int CLIENT_TIMEOUT_SLACK_MILLIS = 1000;
    /** A TCP check still connecting when its own timeout fires is closed once it connects. */
    private static final int TCP_CONNECT_TIMEOUT_MILLIS = 10_000;
    /** How much of an HTTP check's response body responseBodyRegex is matched against. */
    static final int MAX_BODY_BYTES = 64 * 1024;

    private final Vertx vertx;
    private final Clock clock;
    private final Map<String, SetMonitor> monitors = new ConcurrentHashMap<>();
    private HttpClient httpClient;
    private NetClient netClient;

    @Inject
    public LoadBalancerHealthChecker(Vertx vertx) {
        this(vertx, Clock.systemUTC());
    }

    LoadBalancerHealthChecker(Vertx vertx, Clock clock) {
        this.vertx = vertx;
        this.clock = clock;
    }

    /** What the health endpoints report for one backend. */
    public record BackendHealth(String status, String lastResult, Instant timestamp) {
    }

    /** One backend's health state machine. */
    static final class BackendState {
        private String status = LoadBalancerHealthRules.UNKNOWN;
        private String lastResult = RESULT_UNKNOWN;
        private Instant timestamp;
        private int successes;
        private int failures;
        private boolean inFlight;

        synchronized void record(String result, int retries, Instant now) {
            lastResult = result;
            timestamp = now;
            int threshold = Math.max(1, retries);
            boolean first = LoadBalancerHealthRules.UNKNOWN.equals(status);
            if (RESULT_OK.equals(result)) {
                failures = 0;
                successes++;
                if (first || successes >= threshold) {
                    status = LoadBalancerHealthRules.OK;
                }
            } else {
                successes = 0;
                failures++;
                if (first || failures >= threshold) {
                    status = LoadBalancerHealthRules.CRITICAL;
                }
            }
        }

        synchronized boolean tryStart() {
            if (inFlight) {
                return false;
            }
            inFlight = true;
            return true;
        }

        synchronized void finish() {
            inFlight = false;
        }

        synchronized BackendHealth snapshot() {
            return new BackendHealth(status, lastResult, timestamp);
        }
    }

    private static final class SetMonitor {
        private final Map<String, BackendState> states = new ConcurrentHashMap<>();
        private volatile Map<String, Object> checker;
        private volatile List<StoredBackend> backends = List.of();
        private long timerId = -1;
    }

    /** Starts, reschedules or stops the checks of every backend set of {@code lb}. */
    public synchronized void sync(StoredLoadBalancer lb) {
        Set<String> keep = new HashSet<>();
        for (StoredBackendSet set : lb.getBackendSets().values()) {
            String key = key(lb.getId(), set.getName());
            keep.add(key);
            SetMonitor monitor = monitors.computeIfAbsent(key, ignored -> new SetMonitor());
            List<StoredBackend> backends = set.getBackends().values().stream().map(StoredBackend::new).toList();
            Set<String> names = new HashSet<>(set.getBackends().keySet());
            monitor.states.keySet().retainAll(names);
            boolean added = false;
            for (String name : names) {
                added |= monitor.states.putIfAbsent(name, new BackendState()) == null;
            }
            monitor.backends = backends;
            if (!Objects.equals(monitor.checker, set.getHealthChecker())) {
                monitor.checker = new LinkedHashMap<>(set.getHealthChecker());
                cancel(monitor);
                long interval = Math.max(MIN_INTERVAL_MILLIS,
                        number(monitor.checker, "intervalInMillis", LoadBalancerService.DEFAULT_INTERVAL_MILLIS));
                monitor.timerId = vertx.setPeriodic(1, interval, id -> probeAll(key, monitor));
            } else if (added) {
                vertx.setTimer(1, id -> probeAll(key, monitor));
            }
        }
        monitors.entrySet().removeIf(entry -> {
            if (entry.getKey().startsWith(lb.getId() + "/") && !keep.contains(entry.getKey())) {
                cancel(entry.getValue());
                return true;
            }
            return false;
        });
    }

    public synchronized void remove(String loadBalancerId) {
        monitors.entrySet().removeIf(entry -> {
            if (entry.getKey().startsWith(loadBalancerId + "/")) {
                cancel(entry.getValue());
                return true;
            }
            return false;
        });
    }

    public synchronized void clear() {
        monitors.values().forEach(this::cancel);
        monitors.clear();
    }

    @PreDestroy
    synchronized void shutdown() {
        clear();
        if (httpClient != null) {
            httpClient.close();
            httpClient = null;
        }
        if (netClient != null) {
            netClient.close();
            netClient = null;
        }
    }

    public Optional<BackendHealth> health(String loadBalancerId, String backendSetName, String backendName) {
        SetMonitor monitor = monitors.get(key(loadBalancerId, backendSetName));
        BackendState state = monitor == null ? null : monitor.states.get(backendName);
        return state == null ? Optional.empty() : Optional.of(state.snapshot());
    }

    /** Whether new traffic may go to the backend: anything but CRITICAL, so it flows before the first check. */
    public boolean healthy(String loadBalancerId, String backendSetName, String backendName) {
        return health(loadBalancerId, backendSetName, backendName)
                .map(health -> !LoadBalancerHealthRules.CRITICAL.equals(health.status()))
                .orElse(true);
    }

    private void cancel(SetMonitor monitor) {
        if (monitor.timerId != -1) {
            vertx.cancelTimer(monitor.timerId);
            monitor.timerId = -1;
        }
    }

    private void probeAll(String key, SetMonitor monitor) {
        if (monitors.get(key) != monitor) {
            return;
        }
        Map<String, Object> checker = monitor.checker;
        int retries = (int) number(checker, "retries", LoadBalancerService.DEFAULT_RETRIES);
        for (StoredBackend backend : monitor.backends) {
            BackendState state = monitor.states.get(backend.name());
            if (state == null) {
                continue;
            }
            if (backend.isOffline()) {
                state.record(RESULT_OFFLINE, 1, clock.instant());
                continue;
            }
            if (!state.tryStart()) {
                continue;
            }
            Check check = probe(backend, checker);
            check.result().onComplete(outcome -> {
                String result = outcome.succeeded() ? outcome.result() : RESULT_IO_ERROR;
                state.record(result, retries, clock.instant());
                LOG.debugv("Health check of backend {0} in {1}: {2}", backend.name(), key, result);
            });
            check.settled().onComplete(ignored -> state.finish());
        }
    }

    /**
     * One health check: {@code result} completes with a HealthCheckResult status and never fails;
     * {@code settled} completes once the check's connection is gone, which a timed-out HTTP check
     * hastens by resetting its request. The next check of the backend waits for {@code settled}.
     */
    record Check(Future<String> result, Future<Void> settled) {
    }

    Check probe(StoredBackend backend, Map<String, Object> checker) {
        int configuredPort = (int) number(checker, "port", LoadBalancerService.DEFAULT_HEALTH_PORT);
        int port = configuredPort > 0 ? configuredPort : backend.getPort();
        int timeout = (int) Math.max(1, number(checker, "timeoutInMillis", LoadBalancerService.DEFAULT_TIMEOUT_MILLIS));
        boolean tcp = "TCP".equals(checker.get("protocol"));
        Promise<String> promise = Promise.promise();
        Promise<Void> settled = Promise.promise();
        long timer = vertx.setTimer(timeout, id -> promise.tryComplete(RESULT_TIMED_OUT));
        LoadBalancerBackendAddress.resolve(vertx, backend.getIpAddress())
                .compose(address -> tcp ? tcpCheck(address, port)
                        : httpCheck(address, port, checker, timeout, promise.future()))
                .onComplete(outcome -> {
                    vertx.cancelTimer(timer);
                    promise.tryComplete(outcome.succeeded() ? outcome.result() : failureResult(outcome.cause()));
                    settled.tryComplete();
                });
        return new Check(promise.future(), settled.future());
    }

    private Future<String> tcpCheck(String address, int port) {
        return netClient().connect(port, address).map(socket -> {
            socket.close();
            return RESULT_OK;
        });
    }

    /**
     * An HTTP GET whose request is reset as soon as {@code verdict} completes: on a timeout, on a
     * wrong status code, and once {@link #MAX_BODY_BYTES} of the body are read, so a slow or
     * endless body neither outlives the check nor fills memory.
     */
    private Future<String> httpCheck(String address, int port, Map<String, Object> checker, int timeout,
                                     Future<String> verdict) {
        Object path = checker.get("urlPath");
        int returnCode = (int) number(checker, "returnCode", LoadBalancerService.DEFAULT_RETURN_CODE);
        String regex = checker.get("responseBodyRegex") == null ? LoadBalancerService.DEFAULT_RESPONSE_BODY_REGEX
                : checker.get("responseBodyRegex").toString();
        RequestOptions options = new RequestOptions()
                .setMethod(HttpMethod.GET)
                .setHost(address)
                .setPort(port)
                .setURI(path == null ? LoadBalancerService.DEFAULT_URL_PATH : path.toString())
                .setConnectTimeout(timeout + CLIENT_TIMEOUT_SLACK_MILLIS)
                .setIdleTimeout(timeout + CLIENT_TIMEOUT_SLACK_MILLIS);
        return httpClient().request(options)
                .compose(request -> {
                    // A request that has already completed ignores the reset.
                    verdict.onComplete(ignored -> request.reset());
                    return request.send();
                })
                .compose(response -> {
                    if (response.statusCode() != returnCode) {
                        return Future.succeededFuture(RESULT_INVALID_STATUS_CODE);
                    }
                    return readCapped(response).map(body ->
                            bodyMatches(regex, body.toString()) ? RESULT_OK : RESULT_REGEX_MISMATCH);
                });
    }

    /** The response body up to {@link #MAX_BODY_BYTES}: complete at the end of the body or at the cap. */
    private static Future<Buffer> readCapped(HttpClientResponse response) {
        Promise<Buffer> read = Promise.promise();
        Buffer body = Buffer.buffer();
        response.handler(chunk -> {
            if (read.future().isComplete()) {
                return;
            }
            int room = MAX_BODY_BYTES - body.length();
            body.appendBuffer(chunk.length() > room ? chunk.getBuffer(0, room) : chunk);
            if (body.length() >= MAX_BODY_BYTES) {
                read.tryComplete(body);
            }
        });
        response.endHandler(ignored -> read.tryComplete(body));
        response.exceptionHandler(read::tryFail);
        return read.future();
    }

    static boolean bodyMatches(String regex, String body) {
        try {
            return Pattern.compile(regex).matcher(body).find();
        } catch (PatternSyntaxException e) {
            LOG.debugv("Health checker responseBodyRegex {0} does not compile: {1}", regex, e.getMessage());
            return false;
        }
    }

    static String failureResult(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof ConnectTimeoutException) {
                return RESULT_TIMED_OUT;
            }
            if (cause instanceof ConnectException || cause instanceof UnknownHostException) {
                return RESULT_CONNECT_FAILED;
            }
        }
        return RESULT_IO_ERROR;
    }

    private synchronized HttpClient httpClient() {
        if (httpClient == null) {
            httpClient = vertx.createHttpClient(new HttpClientOptions().setKeepAlive(false),
                    new PoolOptions().setHttp1MaxSize(50));
        }
        return httpClient;
    }

    private synchronized NetClient netClient() {
        if (netClient == null) {
            netClient = vertx.createNetClient(new NetClientOptions().setConnectTimeout(TCP_CONNECT_TIMEOUT_MILLIS));
        }
        return netClient;
    }

    private static long number(Map<String, Object> checker, String field, long fallback) {
        Object value = checker == null ? null : checker.get(field);
        return value instanceof Number number ? number.longValue() : fallback;
    }

    private static String key(String loadBalancerId, String backendSetName) {
        return loadBalancerId + "/" + backendSetName;
    }
}
