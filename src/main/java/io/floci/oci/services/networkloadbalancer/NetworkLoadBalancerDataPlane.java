package io.floci.oci.services.networkloadbalancer;

import io.floci.core.docker.PortAllocator;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.OciException;
import io.floci.oci.services.networkloadbalancer.model.StoredNetworkLoadBalancer;
import io.floci.oci.services.networkloadbalancer.model.StoredNlbBackend;
import io.floci.oci.services.networkloadbalancer.model.StoredNlbBackendSet;
import io.floci.oci.services.networkloadbalancer.model.StoredNlbListener;
import io.quarkus.runtime.ShutdownEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.event.Reception;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Serves every listener on a host port of its own from {@code floci-oci.services.networkloadbalancer
 * .listener-base-port}..{@code listener-max-port}, the same one for TCP and UDP, since {@code ipAddresses}
 * carries no port and many network load balancers may each listen on 443. A listener for any port, or for IP
 * packets, binds nothing.
 *
 * <p>Driver only: the service decides whether the data plane runs at all.
 */
@ApplicationScoped
public class NetworkLoadBalancerDataPlane implements NetworkLoadBalancerListener.Backends {

    private static final Logger LOG = Logger.getLogger(NetworkLoadBalancerDataPlane.class);

    private final EmulatorConfig config;
    private final PortAllocator portAllocator;
    private final NetworkLoadBalancerHealthChecker healthChecker;
    private final Map<String, Published> published = new ConcurrentHashMap<>();
    /** Host ports kept for the listeners that had them, until {@link #releaseReserved}. */
    private final Set<Integer> reserved = new HashSet<>();

    @Inject
    public NetworkLoadBalancerDataPlane(EmulatorConfig config, PortAllocator portAllocator,
                                        NetworkLoadBalancerHealthChecker healthChecker) {
        this.config = config;
        this.portAllocator = portAllocator;
        this.healthChecker = healthChecker;
        healthChecker.onStatusChanged(this::statusChanged);
    }

    /** A network load balancer's listeners by name. Its methods run under the data plane's lock. */
    private static final class Published {
        private final Map<String, NetworkLoadBalancerListener> listeners = new HashMap<>();
        /** The serving backend of each backend set with areOperationallyActiveBackendsPreferred. */
        private final Map<String, String> active = new ConcurrentHashMap<>();
        private volatile StoredNetworkLoadBalancer nlb;

        private Published(StoredNetworkLoadBalancer nlb) {
            this.nlb = nlb;
        }
    }

    /** Keeps the host ports of {@code nlbs} that are free, so no listener that lost its own takes one of them. */
    synchronized void reserveHostPorts(Collection<StoredNetworkLoadBalancer> nlbs) {
        nlbs.stream().flatMap(nlb -> nlb.getListeners().values().stream())
                .filter(listener -> listener.served() && claim(listener.hostPort()))
                .forEach(listener -> reserved.add(listener.hostPort()));
    }

    synchronized void releaseReserved() {
        reserved.forEach(portAllocator::release);
        reserved.clear();
    }

    /** Takes {@code port} when it is in the range and free. */
    private boolean claim(Integer port) {
        return port != null && port >= config.services().networkloadbalancer().listenerBasePort()
                && port <= config.services().networkloadbalancer().listenerMaxPort()
                && portAllocator.allocateIfFreeForInProcessListener(port).isPresent();
    }

    /**
     * Binds or unbinds the listeners of {@code nlb}, starts its health checks and records each listener's host port
     * on it. A listener that cannot get a port is {@code 400 LimitExceeded}, and then nothing has changed.
     */
    synchronized void publish(StoredNetworkLoadBalancer nlb) {
        Published running = published.get(nlb.getId());
        StoredNetworkLoadBalancer before = running == null ? null : running.nlb;
        Published current = running == null ? new Published(nlb) : running;
        published.put(nlb.getId(), current);
        Map<String, NetworkLoadBalancerListener> bound;
        try {
            bound = bindMissing(nlb, current);
        } catch (RuntimeException e) {
            if (before == null) {
                published.remove(nlb.getId());
            }
            throw e;
        }
        current.nlb = nlb;
        healthChecker.sync(nlb);
        current.active.keySet().retainAll(nlb.getBackendSets().keySet());
        nlb.getBackendSets().values().forEach(set -> refreshActive(current, set));
        for (StoredNlbListener listener : List.copyOf(nlb.getListeners().values())) {
            if (!listener.served()) {
                if (before == null || !listener.equals(before.getListeners().get(listener.name()))) {
                    LOG.warnv("Network load balancer {0} listener {1} ({2} port {3}) binds no host port: floci-oci "
                                    + "forwards TCP and UDP for one port only", nlb.getId(), listener.name(),
                            listener.protocol(), String.valueOf(listener.port()));
                }
                nlb.getListeners().put(listener.name(), listener.withHostPort(null));
                continue;
            }
            NetworkLoadBalancerListener fresh = bound.get(listener.name());
            if (fresh != null) {
                NetworkLoadBalancerListener replaced = current.listeners.put(listener.name(), fresh);
                if (replaced != null) {
                    close(replaced);
                }
                LOG.infov("Network load balancer {0} listener {1} ({2} port {3}) is served on host port {4}",
                        nlb.getId(), listener.name(), listener.protocol(), String.valueOf(listener.port()),
                        String.valueOf(fresh.port()));
            } else {
                current.listeners.get(listener.name()).update(route(nlb, listener));
            }
            nlb.getListeners().put(listener.name(),
                    listener.withHostPort(current.listeners.get(listener.name()).port()));
        }
        current.listeners.entrySet().removeIf(entry -> {
            StoredNlbListener listener = nlb.getListeners().get(entry.getKey());
            if (listener != null && listener.served()) {
                return false;
            }
            close(entry.getValue());
            return true;
        });
    }

    /**
     * Binds what the listeners of {@code nlb} need and {@code current} does not have yet: new listeners, and the
     * ones that take a protocol from now on which is not free on their host port.
     */
    private Map<String, NetworkLoadBalancerListener> bindMissing(StoredNetworkLoadBalancer nlb, Published current) {
        Map<String, NetworkLoadBalancerListener> bound = new HashMap<>();
        try {
            for (StoredNlbListener listener : nlb.getListeners().values()) {
                NetworkLoadBalancerListener running = current.listeners.get(listener.name());
                if (listener.served() && !listens(running, listener)) {
                    bound.put(listener.name(), bind(route(nlb, listener), running == null ? listener.hostPort() : null));
                }
            }
            return bound;
        } catch (RuntimeException e) {
            bound.values().forEach(this::close);
            current.listeners.values().forEach(running -> running.update(running.route()));
            throw e;
        }
    }

    private static boolean listens(NetworkLoadBalancerListener running, StoredNlbListener listener) {
        if (running == null) {
            return false;
        }
        try {
            running.listen(listener);
            return true;
        } catch (IOException e) {
            LOG.warnv("Network load balancer listener {0} leaves host port {1}: {2}", listener.name(),
                    String.valueOf(running.port()), e.getMessage());
            return false;
        }
    }

    /** Stops the listeners and health checks of a deleted network load balancer. */
    synchronized void remove(String networkLoadBalancerId) {
        healthChecker.remove(networkLoadBalancerId);
        Published removed = published.remove(networkLoadBalancerId);
        if (removed != null) {
            removed.listeners.values().forEach(this::close);
        }
    }

    void shutdown(@Observes(notifyObserver = Reception.IF_EXISTS) ShutdownEvent ignored) {
        clear();
    }

    synchronized void clear() {
        List.copyOf(published.keySet()).forEach(this::remove);
    }

    /** Whether new traffic of the backend set goes to {@code backendName} now. */
    boolean takesTraffic(String networkLoadBalancerId, String backendSetName, String backendName) {
        Published current = published.get(networkLoadBalancerId);
        return current != null && candidates(current, current.nlb.getBackendSets().get(backendSetName)).stream()
                .anyMatch(backend -> backend.name().equals(backendName));
    }

    private static NetworkLoadBalancerListener.Route route(StoredNetworkLoadBalancer nlb, StoredNlbListener listener) {
        return new NetworkLoadBalancerListener.Route(nlb.getId(), listener,
                nlb.getBackendSets().get(listener.defaultBackendSetName()));
    }

    /**
     * Binds the {@code previous} host port when it is still free, otherwise another one of the range. The
     * allocator only looks at TCP, so a port can turn out to be taken for UDP: then the next one is tried.
     */
    private NetworkLoadBalancerListener bind(NetworkLoadBalancerListener.Route route, Integer previous) {
        int base = config.services().networkloadbalancer().listenerBasePort();
        int max = config.services().networkloadbalancer().listenerMaxPort();
        List<Integer> refused = new ArrayList<>();
        try {
            boolean reclaimed = reserved.remove(previous) || claim(previous);
            int port = reclaimed ? previous : allocate(base, max);
            while (true) {
                try {
                    return new NetworkLoadBalancerListener(port, route, this);
                } catch (IOException e) {
                    LOG.debugv("Host port {0} is taken: {1}", String.valueOf(port), e.getMessage());
                    refused.add(port);
                }
                port = allocate(base, max);
            }
        } finally {
            refused.forEach(portAllocator::release);
        }
    }

    private int allocate(int base, int max) {
        try {
            return portAllocator.allocateForInProcessListener(base, max);
        } catch (RuntimeException e) {
            throw OciException.limitExceeded("No free host port for a network load balancer listener in " + base + "-"
                    + max + "; raise floci-oci.services.networkloadbalancer.listener-max-port");
        }
    }

    private void close(NetworkLoadBalancerListener listener) {
        listener.close();
        portAllocator.release(listener.port());
    }

    @Override
    public Optional<StoredNlbBackend> choose(NetworkLoadBalancerListener.Route route, NetworkLoadBalancerFlow flow) {
        Published current = published.get(route.networkLoadBalancerId());
        return current == null ? Optional.empty()
                : flow.choose(candidates(current, route.backendSet()), route.backendSet().policy());
    }

    /** A backend for any port gets the listener's, which the traffic was sent to. */
    @Override
    public InetSocketAddress address(NetworkLoadBalancerListener.Route route, StoredNlbBackend backend)
            throws IOException {
        Published current = published.get(route.networkLoadBalancerId());
        if (current == null) {
            throw new IOException("Network load balancer " + route.networkLoadBalancerId() + " is gone");
        }
        return healthChecker.address(current.nlb.getTenancyId(), current.nlb.getRegion(), backend,
                backend.port() > 0 ? backend.port() : route.listener().port());
    }

    private List<StoredNlbBackend> candidates(Published current, StoredNlbBackendSet set) {
        return set == null ? List.of() : NetworkLoadBalancerFlow.candidates(set,
                backend -> healthChecker.healthy(current.nlb.getId(), set.name(), backend.name()),
                current.active.get(set.name()));
    }

    /** The serving backend stays while it is healthy; otherwise the other one takes over for good. */
    private void refreshActive(Published current, StoredNlbBackendSet set) {
        if (!set.activeBackendPreferred()) {
            current.active.remove(set.name());
            return;
        }
        candidates(current, set).stream().findFirst()
                .ifPresent(backend -> current.active.put(set.name(), backend.name()));
    }

    /**
     * Instant failover, once another healthy backend is there to take over: "This feature doesn't work if Fail open
     * is enabled and all backend servers become unhealthy"
     * (https://docs.oracle.com/en-us/iaas/Content/NetworkLoadBalancer/BackendSets/create-backend-set.htm).
     */
    private synchronized void statusChanged(NetworkLoadBalancerHealthChecker.Key key) {
        Published current = published.get(key.networkLoadBalancerId());
        StoredNlbBackendSet set = current == null ? null : current.nlb.getBackendSets().get(key.backendSetName());
        if (set == null) {
            return;
        }
        refreshActive(current, set);
        boolean failed = !healthChecker.healthy(key.networkLoadBalancerId(), set.name(), key.backendName());
        boolean replaced = candidates(current, set).stream().anyMatch(
                backend -> healthChecker.healthy(key.networkLoadBalancerId(), set.name(), backend.name()));
        if (failed && replaced && set.instantFailover()) {
            current.listeners.values().stream()
                    .filter(listener -> listener.route().backendSet().name().equals(set.name()))
                    .forEach(listener -> listener.leaveBackend(key.backendName()));
        }
    }
}
