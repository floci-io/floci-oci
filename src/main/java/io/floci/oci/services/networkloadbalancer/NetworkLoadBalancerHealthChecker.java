package io.floci.oci.services.networkloadbalancer;

import io.floci.oci.core.common.BackendTargets;
import io.floci.oci.services.loadbalancer.LoadBalancerBackendAddress;
import io.floci.oci.services.loadbalancer.LoadBalancerHealthRules;
import io.floci.oci.services.networkloadbalancer.model.StoredNetworkLoadBalancer;
import io.floci.oci.services.networkloadbalancer.model.StoredNlbBackend;
import io.floci.oci.services.networkloadbalancer.model.StoredNlbBackendSet;
import io.floci.oci.services.networkloadbalancer.model.StoredNlbHealthChecker;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Checks every backend of every network load balancer each {@code intervalInMillis} ({@link
 * NetworkLoadBalancerProbe}), in a virtual thread per backend. A backend turns CRITICAL after {@code retries}
 * failed checks in a row and OK after as many passing ones; its first check decides at once (inferred).
 *
 * <p>Driver only: the service decides whether health checks run at all.
 */
@ApplicationScoped
public class NetworkLoadBalancerHealthChecker {

    private static final Logger LOG = Logger.getLogger(NetworkLoadBalancerHealthChecker.class);

    /** Keeps a misconfigured checker from spinning. */
    private static final long MIN_INTERVAL_MILLIS = 100;

    private final BackendTargets targets;
    private final NetworkLoadBalancerProbe probe = new NetworkLoadBalancerProbe();
    private final Map<Key, Monitor> monitors = new ConcurrentHashMap<>();
    private volatile Consumer<Key> statusChanged = ignored -> { };

    @Inject
    public NetworkLoadBalancerHealthChecker(Instance<BackendTargets> targets) {
        this(BackendTargets.of(targets));
    }

    NetworkLoadBalancerHealthChecker(BackendTargets targets) {
        this.targets = targets;
    }

    /** A backend of a backend set. */
    record Key(String networkLoadBalancerId, String backendSetName, String backendName) {
    }

    /** What the health operations report for a backend: UNKNOWN and no timestamp before its first check. */
    record Health(String status, String lastResult, Instant timestamp) {
    }

    private static final Health UNCHECKED = new Health(LoadBalancerHealthRules.UNKNOWN,
            NetworkLoadBalancerProbe.UNKNOWN, null);

    /** Who to tell that a backend's status changed. Called from the backend's own thread. */
    void onStatusChanged(Consumer<Key> listener) {
        statusChanged = listener;
    }

    /** Starts, restarts or stops the checks of {@code nlb}; a backend keeps its status while it stays. */
    synchronized void sync(StoredNetworkLoadBalancer nlb) {
        Map<Key, Monitor> wanted = new HashMap<>();
        for (StoredNlbBackendSet set : nlb.getBackendSets().values()) {
            for (StoredNlbBackend backend : set.backends().values()) {
                wanted.put(new Key(nlb.getId(), set.name(), backend.name()),
                        new Monitor(nlb.getTenancyId(), nlb.getRegion(), backend, set.healthChecker()));
            }
        }
        stop(key -> key.networkLoadBalancerId().equals(nlb.getId()) && !wanted.containsKey(key));
        wanted.forEach((key, monitor) -> {
            Monitor current = monitors.get(key);
            if (current != null && current.sameChecks(monitor)) {
                return;
            }
            if (current != null) {
                current.thread.interrupt();
                if (current.sameTarget(monitor)) {
                    monitor.health = current.health;
                }
            }
            monitors.put(key, monitor);
            monitor.thread = Thread.ofVirtual().name("nlb-health-" + key.backendName())
                    .start(() -> run(key, monitor));
        });
    }

    void remove(String networkLoadBalancerId) {
        stop(key -> key.networkLoadBalancerId().equals(networkLoadBalancerId));
    }

    void clear() {
        stop(key -> true);
    }

    @PreDestroy
    void shutdown() {
        clear();
        probe.close();
    }

    private synchronized void stop(Predicate<Key> which) {
        monitors.entrySet().removeIf(entry -> {
            if (!which.test(entry.getKey())) {
                return false;
            }
            entry.getValue().thread.interrupt();
            return true;
        });
    }

    Health health(String networkLoadBalancerId, String backendSetName, String backendName) {
        Monitor monitor = monitors.get(new Key(networkLoadBalancerId, backendSetName, backendName));
        return monitor == null ? UNCHECKED : monitor.health;
    }

    /** Anything but CRITICAL, so traffic flows before the first check. */
    boolean healthy(String networkLoadBalancerId, String backendSetName, String backendName) {
        return !LoadBalancerHealthRules.CRITICAL.equals(
                health(networkLoadBalancerId, backendSetName, backendName).status());
    }

    private void run(Key key, Monitor monitor) {
        long interval = TimeUnit.MILLISECONDS.toNanos(Math.max(MIN_INTERVAL_MILLIS, monitor.checker.intervalInMillis()));
        try {
            while (!Thread.currentThread().isInterrupted()) {
                long started = System.nanoTime();
                String result = probe.check(() -> address(monitor.tenancyId, monitor.region, monitor.backend,
                        monitor.checker.port() > 0 ? monitor.checker.port() : monitor.backend.port()), monitor.checker);
                String before = monitor.health.status();
                monitor.record(result);
                if (monitors.get(key) == monitor && !before.equals(monitor.health.status())) {
                    LOG.debugv("Backend {0} of backend set {1} is {2}: {3}", key.backendName(), key.backendSetName(),
                            monitor.health.status(), result);
                    statusChanged.accept(key);
                }
                TimeUnit.NANOSECONDS.sleep(interval - (System.nanoTime() - started));
            }
        } catch (InterruptedException stopped) {
            LOG.debugv("Health checks of backend {0} ended", key.backendName());
        }
    }

    /**
     * Where a backend is reached now: the workload behind its {@code targetId}, which can move, or its
     * {@code ipAddress}.
     */
    InetSocketAddress address(String tenancyId, String region, StoredNlbBackend backend, int port) throws IOException {
        Optional<String> target = backend.targetId() == null ? Optional.empty()
                : targets.address(tenancyId, region, backend.targetId());
        String host = target.orElse(backend.ipAddress());
        if (host == null) {
            throw new IOException("Backend " + backend.name() + " has no address right now");
        }
        return new InetSocketAddress(LoadBalancerBackendAddress.checked(host), port);
    }

    private static final class Monitor {
        private final String tenancyId;
        private final String region;
        private final StoredNlbBackend backend;
        private final StoredNlbHealthChecker checker;
        private volatile Health health = UNCHECKED;
        private int streak;
        private boolean passing;
        private Thread thread;

        private Monitor(String tenancyId, String region, StoredNlbBackend backend, StoredNlbHealthChecker checker) {
            this.tenancyId = tenancyId;
            this.region = region;
            this.backend = backend;
            this.checker = checker;
        }

        private boolean sameChecks(Monitor other) {
            return sameTarget(other) && checker.equals(other.checker);
        }

        private boolean sameTarget(Monitor other) {
            return backend.port() == other.backend.port()
                    && String.valueOf(backend.targetId()).equals(String.valueOf(other.backend.targetId()))
                    && String.valueOf(backend.ipAddress()).equals(String.valueOf(other.backend.ipAddress()));
        }

        private void record(String result) {
            boolean passed = NetworkLoadBalancerProbe.OK.equals(result);
            streak = passed == passing ? streak + 1 : 1;
            passing = passed;
            boolean decided = streak >= checker.retries() || LoadBalancerHealthRules.UNKNOWN.equals(health.status());
            String status = !decided ? health.status()
                    : passed ? LoadBalancerHealthRules.OK : LoadBalancerHealthRules.CRITICAL;
            health = new Health(status, result, Instant.now());
        }
    }
}
