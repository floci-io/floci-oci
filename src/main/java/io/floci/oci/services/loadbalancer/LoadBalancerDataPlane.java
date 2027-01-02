package io.floci.oci.services.loadbalancer;

import io.floci.core.docker.PortAllocator;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.OciException;
import io.floci.oci.services.loadbalancer.model.StoredBackend;
import io.floci.oci.services.loadbalancer.model.StoredBackendSet;
import io.floci.oci.services.loadbalancer.model.StoredListener;
import io.floci.oci.services.loadbalancer.model.StoredLoadBalancer;
import io.netty.channel.ConnectTimeoutException;
import io.quarkus.runtime.ShutdownEvent;
import io.vertx.core.Future;
import io.vertx.core.MultiMap;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.http.HttpVersion;
import io.vertx.core.http.PoolOptions;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.net.HostAndPort;
import io.vertx.core.net.NetClient;
import io.vertx.core.net.NetClientOptions;
import io.vertx.core.net.NetServer;
import io.vertx.core.net.NetServerOptions;
import io.vertx.core.net.NetSocket;
import io.vertx.core.net.SocketAddress;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.event.Reception;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * The Load Balancer data plane: every listener binds a host port of its own from
 * {@code floci-oci.services.loadbalancer.listener-base-port}..{@code listener-max-port}, since the
 * wire {@code ipAddresses} carries no port and many load balancers may each listen on 80. An
 * HTTP or HTTP2 listener proxies each request, a TCP listener relays each connection, to a
 * backend of its default backend set picked by {@link LoadBalancerBackendPicker}, or the one the
 * client's session is kept on ({@link LoadBalancerSessionCookies}). An HTTP or HTTP2 listener also
 * passes WebSocket handshakes on and tunnels the connection ({@link LoadBalancerTunnel}). A listener with an SSL
 * configuration terminates TLS ({@link LoadBalancerListenerTls}) and reaches its backends in plain text. A GRPC
 * listener binds nothing. The bound port is logged; a listener keeps it across updates and, with persistent
 * storage, across restarts when it is still free.
 *
 * <p>Driver only: the service decides whether the data plane runs at all.
 */
@ApplicationScoped
public class LoadBalancerDataPlane {

    private static final Logger LOG = Logger.getLogger(LoadBalancerDataPlane.class);

    static final List<String> HOP_BY_HOP_HEADERS = List.of(
            "connection", "keep-alive", "transfer-encoding", "upgrade", "te", "trailers",
            "proxy-authorization", "proxy-authenticate");
    /** The OCI Load Balancer idle timeouts when a listener sets no connectionConfiguration. */
    static final int DEFAULT_HTTP_IDLE_TIMEOUT_SECONDS = 60;
    static final int DEFAULT_TCP_IDLE_TIMEOUT_SECONDS = 300;
    private static final int MAX_BIND_ATTEMPTS = 5;
    /** How long a restarted listener tries to get its own host port back before it moves to another one. */
    private static final long REBIND_NANOS = TimeUnit.SECONDS.toNanos(3);
    private static final long REBIND_DELAY_MILLIS = 50;
    private static final int BACKEND_CONNECT_TIMEOUT_MILLIS = 10_000;
    /** WebSockets open to one backend at a time. They hold their connection, so requests have a pool apart. */
    private static final int MAX_TUNNELS_PER_BACKEND = 10_000;

    private final Vertx vertx;
    private final EmulatorConfig config;
    private final PortAllocator portAllocator;
    private final LoadBalancerHealthChecker healthChecker;
    private final Map<String, ListenerRuntime> listeners = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> sequences = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> connections = new ConcurrentHashMap<>();
    private final Set<String> unservedWarned = ConcurrentHashMap.newKeySet();
    private final LoadBalancerSessionCookies sessionCookies = new LoadBalancerSessionCookies();
    private final Object clientLock = new Object();
    private HttpClient proxyClient;
    private HttpClient tunnelClient;
    private NetClient tcpClient;
    private volatile Consumer<MovedHostPort> hostPortMoved = ignored -> { };

    @Inject
    public LoadBalancerDataPlane(Vertx vertx, EmulatorConfig config, PortAllocator portAllocator,
                                 LoadBalancerHealthChecker healthChecker) {
        this.vertx = vertx;
        this.config = config;
        this.portAllocator = portAllocator;
        this.healthChecker = healthChecker;
    }

    /** A listener now served on another host port than the one {@link #publish} recorded on it. */
    public record MovedHostPort(String tenancyId, String region, String loadBalancerId, String listenerName,
                                int hostPort) {
    }

    /**
     * Who to tell when a listener moved to another host port because its first one could not be
     * bound. Called off the event loop and outside this data plane's lock.
     */
    public void onHostPortMoved(Consumer<MovedHostPort> listener) {
        this.hostPortMoved = listener;
    }

    /** What a listener forwards to, swapped whole on every change of its load balancer. */
    record Route(String loadBalancerId, String listenerName, int listenerPort, int idleTimeoutSeconds,
                 String defaultBackendSetName, Map<String, StoredBackendSet> backendSets,
                 List<LoadBalancerRoutingPolicies.CompiledRule> routingRules,
                 List<LoadBalancerPathRouteSets.CompiledRoute> pathRoutes,
                 boolean requestIdEnabled, String requestIdHeader, boolean tls,
                 LoadBalancerListenerRules rules) {

        StoredBackendSet defaultBackendSet() {
            return backendSets.getOrDefault(defaultBackendSetName, new StoredBackendSet());
        }

        boolean choosesByRequest() {
            return !routingRules.isEmpty() || !pathRoutes.isEmpty();
        }

        /** The routing policy is asked first, then the path route set (the order of the two is inferred). */
        String chooseBackendSetName(LoadBalancerRoutingCondition.Request request) {
            for (LoadBalancerRoutingPolicies.CompiledRule rule : routingRules) {
                if (rule.condition().matches(request)) {
                    return rule.backendSetName();
                }
            }
            return LoadBalancerPathRouteSets.match(pathRoutes, request.path())
                    .map(LoadBalancerPathRouteSets.CompiledRoute::backendSetName)
                    .orElse(defaultBackendSetName);
        }

        StoredBackendSet backendSetFor(LoadBalancerRoutingCondition.Request request) {
            return backendSets.getOrDefault(chooseBackendSetName(request), defaultBackendSet());
        }

        /**
         * Whether a connection opened to {@code backendName} of {@code backendSetName} under this route may stay
         * open under {@code current}: the handshake request still routes to the same backend set with the same
         * settings, the listener settings match, and the backend is still present and not offline.
         */
        boolean keepsConnectionTo(Route current, LoadBalancerRoutingCondition.Request request,
                                  String backendSetName, String backendName) {
            if (!backendSetName.equals(current.chooseBackendSetName(request))) {
                return false;
            }
            StoredBackendSet oldSet = backendSets.get(backendSetName);
            StoredBackendSet currentSet = current.backendSets.get(backendSetName);
            if (oldSet == null || currentSet == null) {
                return false;
            }
            StoredBackend backend = currentSet.getBackends().get(backendName);
            return backend != null && !backend.isOffline()
                    && listenerPort == current.listenerPort
                    && idleTimeoutSeconds == current.idleTimeoutSeconds
                    && requestIdEnabled == current.requestIdEnabled
                    && Objects.equals(requestIdHeader, current.requestIdHeader)
                    && rules.equals(current.rules)
                    && settings(oldSet).equals(settings(currentSet));
        }

        private static Map<String, Object> settings(StoredBackendSet set) {
            Map<String, Object> settings = set.toWire();
            settings.remove("backends");
            return settings;
        }
    }

    private static final class ListenerRuntime {
        private final String key;
        private final String tenancyId;
        private final String region;
        private final String loadBalancerId;
        private final String name;
        private volatile int hostPort;
        private boolean moved;
        private boolean tcp;
        private int idleTimeoutSeconds;
        /** The size in KB a rule gives the buffers of the request headers; null without one. */
        private Integer headerBufferSize;
        /** Null when the listener serves plain text. */
        private LoadBalancerListenerTls tls;
        private volatile Route route;
        private HttpServer httpServer;
        private NetServer netServer;
        private long generation;
        private int attempts;
        /** Until when ({@link System#nanoTime}) a failed bind is tried again on the same port; null when it is not. */
        private Long rebindUntil;
        private volatile boolean closed;
        /** The WebSockets through this listener, those still in their handshake included. */
        private final Set<LoadBalancerTunnel> tunnels = ConcurrentHashMap.newKeySet();
        private final LoadBalancerClientConnections clients = new LoadBalancerClientConnections();

        private ListenerRuntime(String key, StoredLoadBalancer lb, String name) {
            this.key = key;
            this.tenancyId = lb.getTenancyId();
            this.region = lb.getRegion();
            this.loadBalancerId = lb.getId();
            this.name = name;
        }
    }

    /**
     * Binds, rebinds or unbinds the listeners of {@code lb} and records each listener's host port
     * on it. A listener that cannot get a port is {@code 400 LimitExceeded}, and the listeners
     * this call bound are closed again.
     */
    public synchronized void publish(StoredLoadBalancer lb) {
        List<ListenerRuntime> created = new ArrayList<>();
        Set<String> keep = new HashSet<>();
        try {
            for (StoredListener listener : lb.getListeners().values()) {
                String key = key(lb.getId(), listener.getName());
                if ("GRPC".equals(listener.getProtocol())) {
                    if (unservedWarned.add(key)) {
                        LOG.warnv("Load balancer {0} listener {1} uses GRPC, which floci-oci does not proxy: "
                                + "it binds no port", lb.getId(), listener.getName());
                    }
                    listener.setHostPort(null);
                    continue;
                }
                unservedWarned.remove(key);
                keep.add(key);
                boolean tcp = "TCP".equals(listener.getProtocol());
                int idleTimeout = idleTimeoutSeconds(listener, tcp);
                LoadBalancerListenerTls tls = LoadBalancerListenerTls.of(lb, listener);
                Route route = route(lb, listener, idleTimeout);
                Integer headerBufferSize = route.rules().headerBufferSize().orElse(null);
                ListenerRuntime runtime = listeners.get(key);
                if (runtime == null) {
                    runtime = new ListenerRuntime(key, lb, listener.getName());
                    runtime.hostPort = claimPort(listener.getHostPort());
                    runtime.tcp = tcp;
                    runtime.idleTimeoutSeconds = idleTimeout;
                    runtime.tls = tls;
                    runtime.headerBufferSize = headerBufferSize;
                    runtime.route = route;
                    listeners.put(key, runtime);
                    created.add(runtime);
                    start(runtime);
                } else {
                    runtime.route = route;
                    closeTunnels(runtime, tunnel -> !tunnel.servedBy(route));
                    if (runtime.tcp != tcp || runtime.idleTimeoutSeconds != idleTimeout
                            || !Objects.equals(runtime.tls, tls)
                            || !Objects.equals(runtime.headerBufferSize, headerBufferSize)) {
                        runtime.tcp = tcp;
                        runtime.idleTimeoutSeconds = idleTimeout;
                        runtime.tls = tls;
                        runtime.headerBufferSize = headerBufferSize;
                        restart(runtime);
                    }
                }
                listener.setHostPort(runtime.hostPort);
            }
        } catch (RuntimeException failure) {
            created.forEach(this::close);
            throw failure;
        }
        for (ListenerRuntime runtime : List.copyOf(listeners.values())) {
            if (runtime.loadBalancerId.equals(lb.getId()) && !keep.contains(runtime.key)) {
                close(runtime);
            }
        }
    }

    /** Unbinds every listener of a deleted load balancer and releases its host ports. */
    public synchronized void remove(String loadBalancerId) {
        for (ListenerRuntime runtime : List.copyOf(listeners.values())) {
            if (runtime.loadBalancerId.equals(loadBalancerId)) {
                close(runtime);
            }
        }
        String prefix = loadBalancerId + "/";
        sequences.keySet().removeIf(key -> key.startsWith(prefix));
        connections.keySet().removeIf(key -> key.startsWith(prefix));
        unservedWarned.removeIf(key -> key.startsWith(prefix));
    }

    public synchronized void clear() {
        List.copyOf(listeners.values()).forEach(this::close);
        sequences.clear();
        connections.clear();
        unservedWarned.clear();
    }

    /** On the event and not before destruction, when Vert.x has stopped and its servers cannot be closed any more. */
    void shutdown(@Observes(notifyObserver = Reception.IF_EXISTS) ShutdownEvent ignored) {
        clear();
        synchronized (clientLock) {
            if (proxyClient != null) {
                proxyClient.close();
                proxyClient = null;
            }
            if (tunnelClient != null) {
                tunnelClient.close();
                tunnelClient = null;
            }
            if (tcpClient != null) {
                tcpClient.close();
                tcpClient = null;
            }
        }
    }

    /** The host port a listener is served on, when it has one. */
    public Optional<Integer> hostPort(String loadBalancerId, String listenerName) {
        ListenerRuntime runtime = listeners.get(key(loadBalancerId, listenerName));
        return runtime == null ? Optional.empty() : Optional.of(runtime.hostPort);
    }

    // ── Binding ────────────────────────────────────────────────────────────────

    /**
     * The listener's previous host port when nothing else holds it, otherwise a free one of the
     * range. A listener is served by floci-oci itself, so the ports floci-oci's own container
     * publishes (the listener range, run in Docker) do not count as taken.
     */
    int claimPort(Integer previous) {
        int base = config.services().loadbalancer().listenerBasePort();
        int max = config.services().loadbalancer().listenerMaxPort();
        if (previous != null && previous >= base && previous <= max
                && portAllocator.allocateIfFreeForInProcessListener(previous).isPresent()) {
            return previous;
        }
        return allocatePort();
    }

    private int allocatePort() {
        int base = config.services().loadbalancer().listenerBasePort();
        int max = config.services().loadbalancer().listenerMaxPort();
        try {
            return portAllocator.allocateForInProcessListener(base, max);
        } catch (RuntimeException e) {
            throw OciException.limitExceeded("No free host port for a load balancer listener in " + base + "-" + max
                    + "; raise floci-oci.services.loadbalancer.listener-max-port");
        }
    }

    private void start(ListenerRuntime runtime) {
        long generation = ++runtime.generation;
        int port = runtime.hostPort;
        if (runtime.tcp) {
            NetServerOptions options = new NetServerOptions()
                    .setHost("0.0.0.0")
                    .setPort(port)
                    .setTcpKeepAlive(true)
                    .setIdleTimeout(runtime.idleTimeoutSeconds)
                    .setIdleTimeoutUnit(TimeUnit.SECONDS);
            if (runtime.tls != null) {
                runtime.tls.applyTo(options);
            }
            NetServer server = vertx.createNetServer(options);
            server.connectHandler(socket -> handleTcp(runtime, socket));
            runtime.netServer = server;
            server.listen().onComplete(outcome -> onListen(runtime, generation, outcome.cause()));
        } else {
            HttpServerOptions options = new HttpServerOptions()
                    .setHost("0.0.0.0")
                    .setPort(port)
                    .setIdleTimeout(runtime.idleTimeoutSeconds)
                    .setIdleTimeoutUnit(TimeUnit.SECONDS);
            if (runtime.tls != null) {
                runtime.tls.applyTo(options);
            }
            if (runtime.headerBufferSize != null) {
                setHeaderBuffers(options, runtime.headerBufferSize * 1024);
            }
            HttpServer server = vertx.createHttpServer(options);
            server.connectionHandler(connection -> runtime.clients.opened(connection,
                    runtime.route.rules().maxConnections(hostAddress(connection.remoteAddress()))));
            server.requestHandler(request -> handleHttp(runtime, request));
            runtime.httpServer = server;
            server.listen().onComplete(outcome -> onListen(runtime, generation, outcome.cause()));
        }
    }

    /** "For example httpLargeHeaderSizeInKB=32, the http header could have 4 buffers of 32KBs each". */
    private static void setHeaderBuffers(HttpServerOptions options, int size) {
        options.setMaxInitialLineLength(size)
                .setMaxHeaderSize(4 * size)
                .getInitialSettings().setMaxHeaderListSize(4L * size);
    }

    /** Moving to another port asks Docker which ports are taken, so it runs off the event loop. */
    private void onListen(ListenerRuntime runtime, long generation, Throwable failure) {
        if (failure == null) {
            MovedHostPort moved = listened(runtime, generation, null);
            if (moved != null) {
                vertx.executeBlocking(() -> {
                    hostPortMoved.accept(moved);
                    return null;
                }, false);
            }
        } else {
            vertx.executeBlocking(() -> {
                listened(runtime, generation, failure);
                return null;
            }, false);
        }
    }

    /**
     * A port the allocator found free can still be taken before the bind: move to another one. The
     * port of a restarted listener can stay in use for a moment after its old server is closed, so
     * that one is tried again first. Returns the port a listener moved to once it is bound there, for
     * the service to store.
     */
    private synchronized MovedHostPort listened(ListenerRuntime runtime, long generation, Throwable failure) {
        if (runtime.generation != generation || runtime.closed) {
            return null;
        }
        Route route = runtime.route;
        if (failure == null) {
            runtime.attempts = 0;
            runtime.rebindUntil = null;
            LOG.infov("Load balancer {0} listener {1} ({2} port {3}) is served on host port {4}",
                    runtime.loadBalancerId, runtime.name,
                    (runtime.tcp ? "TCP" : "HTTP") + (runtime.tls != null ? " over TLS" : ""),
                    String.valueOf(route.listenerPort()), String.valueOf(runtime.hostPort));
            if (!runtime.moved) {
                return null;
            }
            runtime.moved = false;
            return new MovedHostPort(runtime.tenancyId, runtime.region, runtime.loadBalancerId, runtime.name,
                    runtime.hostPort);
        }
        if (runtime.rebindUntil != null && System.nanoTime() - runtime.rebindUntil < 0) {
            LOG.debugv("Load balancer {0} listener {1} waits for host port {2}: {3}", runtime.loadBalancerId,
                    runtime.name, String.valueOf(runtime.hostPort), failure.getMessage());
            closeServers(runtime);
            vertx.setTimer(REBIND_DELAY_MILLIS, ignored -> startAgain(runtime, generation));
            return null;
        }
        runtime.rebindUntil = null;
        LOG.warnv("Load balancer {0} listener {1} could not bind host port {2}: {3}", runtime.loadBalancerId,
                runtime.name, String.valueOf(runtime.hostPort), failure.getMessage());
        closeServers(runtime);
        int failed = runtime.hostPort;
        if (++runtime.attempts < MAX_BIND_ATTEMPTS) {
            try {
                runtime.hostPort = allocatePort();
                runtime.moved = true;
                portAllocator.release(failed);
                start(runtime);
                return null;
            } catch (RuntimeException e) {
                LOG.warnv("No other host port for load balancer {0} listener {1}: {2}", runtime.loadBalancerId,
                        runtime.name, e.getMessage());
            }
        }
        LOG.errorv("Load balancer {0} listener {1} carries no traffic: no host port could be bound. "
                + "Update the listener to try again.", runtime.loadBalancerId, runtime.name);
        runtime.closed = true;
        listeners.remove(runtime.key, runtime);
        portAllocator.release(failed);
        return null;
    }

    /** Rebinds the same host port once the old server has let go of it. */
    private void restart(ListenerRuntime runtime) {
        long generation = ++runtime.generation;
        runtime.rebindUntil = System.nanoTime() + REBIND_NANOS;
        closeServers(runtime).onComplete(ignored -> startAgain(runtime, generation));
    }

    private synchronized void startAgain(ListenerRuntime runtime, long generation) {
        if (!runtime.closed && runtime.generation == generation) {
            start(runtime);
        }
    }

    private void close(ListenerRuntime runtime) {
        runtime.closed = true;
        runtime.generation++;
        listeners.remove(runtime.key, runtime);
        int port = runtime.hostPort;
        closeServers(runtime).onComplete(ignored -> portAllocator.release(port));
        LOG.infov("Load balancer {0} listener {1} released host port {2}", runtime.loadBalancerId, runtime.name,
                String.valueOf(port));
    }

    private static void closeTunnels(ListenerRuntime runtime, Predicate<LoadBalancerTunnel> which) {
        for (LoadBalancerTunnel tunnel : runtime.tunnels) {
            if (which.test(tunnel)) {
                tunnel.close();
            }
        }
    }

    private static Future<Void> closeServers(ListenerRuntime runtime) {
        closeTunnels(runtime, tunnel -> true);
        List<Future<Void>> closing = new ArrayList<>();
        if (runtime.httpServer != null) {
            closing.add(runtime.httpServer.close());
            runtime.httpServer = null;
        }
        if (runtime.netServer != null) {
            closing.add(runtime.netServer.close());
            runtime.netServer = null;
        }
        return Future.join(closing).mapEmpty();
    }

    // ── Routing ────────────────────────────────────────────────────────────────

    private static Route route(StoredLoadBalancer lb, StoredListener listener, int idleTimeoutSeconds) {
        Map<String, StoredBackendSet> sets = new LinkedHashMap<>();
        for (String setName : LoadBalancerService.backendSetsOf(lb, listener)) {
            StoredBackendSet set = lb.getBackendSets().get(setName);
            if (set != null) {
                sets.put(setName, new StoredBackendSet(set));
            }
        }
        List<LoadBalancerRoutingPolicies.CompiledRule> routingRules = listener.getRoutingPolicyName() == null
                ? List.of()
                : LoadBalancerRoutingPolicies.compile(lb.getRoutingPolicies().get(listener.getRoutingPolicyName()));
        List<LoadBalancerPathRouteSets.CompiledRoute> pathRoutes = listener.getPathRouteSetName() == null
                ? List.of()
                : LoadBalancerPathRouteSets.compile(lb.getPathRouteSets().get(listener.getPathRouteSetName()));
        return new Route(lb.getId(), listener.getName(), listener.getPort(), idleTimeoutSeconds,
                listener.getDefaultBackendSetName(), Map.copyOf(sets), routingRules, pathRoutes,
                lb.isRequestIdEnabled(), lb.getRequestIdHeader(), listener.getSslConfiguration() != null,
                LoadBalancerListenerRules.of(lb, listener));
    }

    private static int idleTimeoutSeconds(StoredListener listener, boolean tcp) {
        Map<String, Object> connection = listener.getConnectionConfiguration();
        Object idle = connection == null ? null : connection.get("idleTimeout");
        if (idle instanceof Number number && number.longValue() > 0) {
            return (int) Math.min(Integer.MAX_VALUE, number.longValue());
        }
        return tcp ? DEFAULT_TCP_IDLE_TIMEOUT_SECONDS : DEFAULT_HTTP_IDLE_TIMEOUT_SECONDS;
    }

    /**
     * The backend for a new connection, with its connection counted until {@code release} runs: the
     * one the client's session is kept on while it is available, otherwise one by the policy, or
     * none when the backend set disables that fallback.
     */
    private Optional<Pick> pick(Route route, StoredBackendSet set, String clientIp, List<String> cookieHeaders) {
        String setKey = route.loadBalancerId() + "/" + set.getName();
        Predicate<StoredBackend> healthy =
                backend -> healthChecker.healthy(route.loadBalancerId(), set.getName(), backend.name());
        Optional<LoadBalancerSessionCookies.Session> session =
                sessionCookies.session(route.loadBalancerId(), set, cookieHeaders);
        if (session.isPresent()) {
            Optional<StoredBackend> kept = session.get().backend()
                    .filter(backend -> LoadBalancerBackendPicker.keepsSessions(backend, healthy));
            if (kept.isPresent() || session.get().disableFallback()) {
                return kept.map(backend -> new Pick(backend, counter(setKey, backend)));
            }
        }
        long sequence = sequences.computeIfAbsent(setKey, ignored -> new AtomicLong()).getAndIncrement();
        String policy = set.getPolicy() == null ? "ROUND_ROBIN" : set.getPolicy();
        return LoadBalancerBackendPicker.pick(policy, set.getBackends().values(), healthy, clientIp, sequence,
                        backend -> counter(setKey, backend).get())
                .map(backend -> new Pick(backend, counter(setKey, backend)));
    }

    private AtomicInteger counter(String setKey, StoredBackend backend) {
        return connections.computeIfAbsent(setKey + "/" + backend.name(), ignored -> new AtomicInteger());
    }

    private static final class Pick {
        private final StoredBackend backend;
        private final AtomicInteger active;
        private final AtomicBoolean released = new AtomicBoolean();

        private Pick(StoredBackend backend, AtomicInteger active) {
            this.backend = backend;
            this.active = active;
            active.incrementAndGet();
        }

        private void release() {
            if (released.compareAndSet(false, true)) {
                active.decrementAndGet();
            }
        }
    }

    // ── HTTP ───────────────────────────────────────────────────────────────────

    private void handleHttp(ListenerRuntime runtime, HttpServerRequest request) {
        Route route = runtime.route;
        String clientIp = hostAddress(request.remoteAddress());
        if (runtime.clients.isRefused(request.connection())) {
            if (request.version() != HttpVersion.HTTP_2) {
                request.response().putHeader("Connection", "close");
            }
            request.response().setStatusCode(503).end().onComplete(ignored -> request.connection().close());
            return;
        }
        Optional<LoadBalancerListenerRules.Answer> answer = route.rules().answer(clientIp, request.method().name(),
                incoming(request, route));
        if (answer.isPresent()) {
            if (answer.get().header() != null) {
                request.response().putHeader(answer.get().header(), answer.get().value());
            }
            request.response().setStatusCode(answer.get().status()).end();
            return;
        }
        boolean upgrade = LoadBalancerTunnel.isHandshake(request);
        LoadBalancerRoutingCondition.Request routingRequest =
                upgrade || route.choosesByRequest() ? routingRequest(request) : null;
        StoredBackendSet backendSet = routingRequest == null
                ? route.defaultBackendSet() : route.backendSetFor(routingRequest);
        Optional<Pick> picked = pick(route, backendSet, clientIp, request.headers().getAll("Cookie"));
        if (picked.isEmpty()) {
            request.response().setStatusCode(502).end();
            return;
        }
        Pick pick = picked.get();
        if (upgrade) {
            handleUpgrade(runtime, route, routingRequest, request, backendSet, pick, clientIp);
            return;
        }
        request.response().endHandler(ignored -> pick.release());
        request.response().closeHandler(ignored -> pick.release());
        request.pause();
        LoadBalancerBackendAddress.resolve(vertx, pick.backend.getIpAddress())
                .onSuccess(address -> proxy(request, route, backendSet, address, pick.backend, clientIp))
                .onFailure(error -> {
                    LOG.debugv("Load balancer {0} cannot reach backend {1}: {2}", route.loadBalancerId(),
                            pick.backend.name(), error.getMessage());
                    request.resume();
                    request.response().setStatusCode(502).end();
                });
    }

    private static LoadBalancerRoutingCondition.Request routingRequest(HttpServerRequest request) {
        String authority = request.authority() == null ? null : request.authority().toString();
        return LoadBalancerRoutingCondition.Request.of(request.path(), request.query(), request.headers(), authority);
    }

    private static LoadBalancerRedirect.Incoming incoming(HttpServerRequest request, Route route) {
        HostAndPort authority = request.authority();
        String host = authority == null ? hostAddress(request.localAddress()) : authority.host();
        int port = authority == null || authority.port() <= 0 ? route.listenerPort() : authority.port();
        String path = request.path() == null ? "" : request.path();
        String query = request.query() == null ? "" : request.query();
        return new LoadBalancerRedirect.Incoming(route.tls() ? "https" : "http", host, port, path, query);
    }

    private void proxy(HttpServerRequest request, Route route, StoredBackendSet backendSet, String address,
                       StoredBackend backend, String clientIp) {
        String requestId = requestId(request, route);
        proxyClient().request(backendRequestOptions(request, address, backend.getPort()))
                .onSuccess(backendRequest -> {
                    copyRequestHeaders(request, backendRequest.headers(), route, clientIp, requestId);
                    if (!config.services().loadbalancer().backendKeepAlive()) {
                        backendRequest.putHeader("Connection", "close");
                    }
                    backendRequest.response()
                            .onSuccess(backendResponse -> relayResponse(backendResponse, request.response(), route,
                                    backendSet, backend, requestId))
                            .onFailure(error -> {
                                if (request.response().headWritten()) {
                                    request.connection().close();
                                } else {
                                    request.response().setStatusCode(502).end();
                                }
                            });
                    if (isBodylessHttp1Request(request)) {
                        backendRequest.end();
                    } else {
                        backendRequest.send(request);
                    }
                    request.resume();
                })
                .onFailure(error -> {
                    request.resume();
                    request.response().setStatusCode(isTimeout(error) ? 504 : 502).end();
                });
    }

    private static boolean isBodylessHttp1Request(HttpServerRequest request) {
        return request.version() == HttpVersion.HTTP_1_1
                && request.getHeader("Content-Length") == null
                && request.getHeader("Transfer-Encoding") == null;
    }

    private static RequestOptions backendRequestOptions(HttpServerRequest request, String address, int port) {
        return new RequestOptions()
                .setHost(address)
                .setPort(port)
                .setURI(request.uri())
                .setMethod(request.method());
    }

    private static String requestId(HttpServerRequest request, Route route) {
        if (!route.requestIdEnabled()) {
            return null;
        }
        String sent = request.getHeader(route.requestIdHeader());
        return sent != null ? sent : UUID.randomUUID().toString().replace("-", "");
    }

    private static void copyRequestHeaders(HttpServerRequest request, MultiMap headers, Route route, String clientIp,
                                           String requestId) {
        Set<String> dropped = hopByHop(request.headers());
        request.headers().forEach(entry -> {
            if (!dropped.contains(entry.getKey().toLowerCase(Locale.ROOT))) {
                headers.add(entry.getKey(), entry.getValue());
            }
        });
        route.rules().applyToRequest(headers);
        forwardedHeaders(request, headers, route, clientIp);
        if (requestId != null) {
            headers.set(route.requestIdHeader(), requestId);
        }
    }

    private Future<Void> relayResponse(HttpClientResponse backendResponse, HttpServerResponse response, Route route,
                                       StoredBackendSet backendSet, StoredBackend backend, String requestId) {
        relayHead(backendResponse, response, route, backendSet, backend, requestId);
        if (backendResponse.getHeader("Content-Length") == null) {
            response.setChunked(true);
        }
        return backendResponse.pipeTo(response);
    }

    /** The backend's status and headers, with the load balancer's session cookie next to its cookies. */
    private void relayHead(HttpClientResponse backendResponse, HttpServerResponse response, Route route,
                           StoredBackendSet backendSet, StoredBackend backend, String requestId) {
        response.setStatusCode(backendResponse.statusCode());
        copyResponseHeaders(backendResponse.headers(), response);
        route.rules().applyToResponse(response.headers());
        if (requestId != null) {
            response.putHeader(route.requestIdHeader(), requestId);
        }
        sessionCookies.setCookie(route.loadBalancerId(), backendSet, backend,
                        backendResponse.headers().getAll("Set-Cookie"), Instant.now())
                .ifPresent(cookie -> response.headers().add("Set-Cookie", cookie));
    }

    // ── WebSocket ──────────────────────────────────────────────────────────────

    /** The connection counts against its backend until the WebSocket closes, not only for the handshake. */
    private void handleUpgrade(ListenerRuntime runtime, Route route,
                               LoadBalancerRoutingCondition.Request routingRequest, HttpServerRequest request,
                               StoredBackendSet backendSet, Pick pick, String clientIp) {
        AtomicReference<LoadBalancerTunnel> self = new AtomicReference<>();
        LoadBalancerTunnel tunnel = new LoadBalancerTunnel(vertx, route, routingRequest, backendSet.getName(),
                pick.backend.name(), request.connection(), () -> {
                    pick.release();
                    runtime.tunnels.remove(self.get());
                    if (self.get().isJoined()) {
                        runtime.clients.closed(request.connection());
                    }
                });
        self.set(tunnel);
        runtime.tunnels.add(tunnel);
        request.response().closeHandler(ignored -> tunnel.close());
        request.pause();
        if (runtime.closed || !tunnel.servedBy(runtime.route)) {
            tunnel.close();
            return;
        }
        LoadBalancerBackendAddress.resolve(vertx, pick.backend.getIpAddress())
                .compose(address -> tunnelClient().request(
                        backendRequestOptions(request, address, pick.backend.getPort())))
                .onSuccess(backendRequest -> sendHandshake(tunnel, route, request, backendRequest, backendSet,
                        pick.backend, clientIp))
                .onFailure(error -> refuseUpgrade(tunnel, route, request, pick.backend, error));
    }

    private void sendHandshake(LoadBalancerTunnel tunnel, Route route, HttpServerRequest request,
                               HttpClientRequest backendRequest, StoredBackendSet backendSet, StoredBackend backend,
                               String clientIp) {
        tunnel.backend(backendRequest.connection());
        if (tunnel.isOver()) {
            return;
        }
        String requestId = requestId(request, route);
        copyRequestHeaders(request, backendRequest.headers(), route, clientIp, requestId);
        backendRequest.putHeader("Connection", "Upgrade");
        backendRequest.putHeader("Upgrade", "websocket");
        backendRequest.exceptionHandler(error -> LOG.debugv(
                "WebSocket connection of load balancer {0} to backend {1} ended: {2}", route.loadBalancerId(),
                backend.name(), error.getMessage()));
        backendRequest.connect()
                .onSuccess(backendResponse -> {
                    if (tunnel.isOver()) {
                        return;
                    }
                    if (backendResponse.statusCode() == 101) {
                        switchProtocols(tunnel, route, request, backendResponse, backendSet, backend, requestId);
                        return;
                    }
                    request.resume();
                    relayResponse(backendResponse, request.response(), route, backendSet, backend, requestId)
                            .onComplete(outcome -> {
                                if (outcome.failed()) {
                                    tunnel.close();
                                } else {
                                    tunnel.refused();
                                }
                            });
                })
                .onFailure(error -> refuseUpgrade(tunnel, route, request, backend, error));
    }

    private void switchProtocols(LoadBalancerTunnel tunnel, Route route, HttpServerRequest request,
                                 HttpClientResponse backendResponse, StoredBackendSet backendSet,
                                 StoredBackend backend, String requestId) {
        NetSocket backendSocket = backendResponse.netSocket();
        backendSocket.pause();
        relayHead(backendResponse, request.response(), route, backendSet, backend, requestId);
        request.response().putHeader("Connection", "Upgrade");
        request.response().putHeader("Upgrade", "websocket");
        request.toNetSocket()
                .onSuccess(clientSocket -> {
                    clientSocket.pause();
                    tunnel.join(clientSocket, backendSocket);
                })
                .onFailure(error -> {
                    LOG.debugv("Load balancer {0} lost the client of a WebSocket to {1}: {2}",
                            route.loadBalancerId(), backend.name(), error.getMessage());
                    tunnel.close();
                });
    }

    /** The backend could not be reached, or closed the connection without an answer. */
    private static void refuseUpgrade(LoadBalancerTunnel tunnel, Route route, HttpServerRequest request,
                                      StoredBackend backend, Throwable error) {
        LOG.debugv("Load balancer {0} cannot open a WebSocket to backend {1}: {2}", route.loadBalancerId(),
                backend.name(), error.getMessage());
        if (tunnel.isOver()) {
            return;
        }
        tunnel.refused();
        request.resume();
        request.response().setStatusCode(isTimeout(error) ? 504 : 502).end();
    }

    /**
     * The headers the OCI Load Balancer documentation says an HTTP listener adds: X-Forwarded-For
     * (appended to), X-Forwarded-Host, X-Forwarded-Port (the listener's port), X-Forwarded-Proto
     * and X-Real-IP.
     */
    private static void forwardedHeaders(HttpServerRequest request, MultiMap headers, Route route, String clientIp) {
        if (clientIp != null) {
            String forwardedFor = request.getHeader("X-Forwarded-For");
            headers.set("X-Forwarded-For", forwardedFor == null || forwardedFor.isBlank()
                    ? clientIp : forwardedFor + ", " + clientIp);
            headers.set("X-Real-IP", clientIp);
        }
        String host = host(request);
        if (host != null) {
            headers.set("Host", host);
            headers.set("X-Forwarded-Host", host);
        }
        headers.set("X-Forwarded-Port", String.valueOf(route.listenerPort()));
        headers.set("X-Forwarded-Proto", route.tls() ? "https" : "http");
    }

    /** An HTTP/2 client names the host in the {@code :authority} pseudo-header, which its backend cannot get. */
    private static String host(HttpServerRequest request) {
        String host = request.getHeader("Host");
        return host == null && request.authority() != null ? request.authority().toString() : host;
    }

    private static void copyResponseHeaders(MultiMap headers, HttpServerResponse response) {
        Set<String> dropped = hopByHop(headers);
        for (String name : headers.names()) {
            if (!dropped.contains(name.toLowerCase(Locale.ROOT))) {
                response.putHeader(name, headers.getAll(name));
            }
        }
    }

    /**
     * The lower-case names a proxy must not forward: the fixed hop-by-hop headers and the ones the
     * Connection header's comma-separated tokens name (RFC 7230 section 6.1, across every
     * Connection header), as ApiGatewayHttpBackend.endToEnd drops them.
     */
    static Set<String> hopByHop(MultiMap headers) {
        Set<String> dropped = new HashSet<>(HOP_BY_HOP_HEADERS);
        for (String value : headers.getAll("Connection")) {
            for (String token : value.split(",")) {
                String trimmed = token.trim().toLowerCase(Locale.ROOT);
                if (!trimmed.isEmpty()) {
                    dropped.add(trimmed);
                }
            }
        }
        return dropped;
    }

    private static boolean isTimeout(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof ConnectTimeoutException) {
                return true;
            }
        }
        return false;
    }

    // ── TCP ────────────────────────────────────────────────────────────────────

    private void handleTcp(ListenerRuntime runtime, NetSocket socket) {
        socket.pause();
        Route route = runtime.route;
        Optional<Pick> picked = pick(route, route.defaultBackendSet(), hostAddress(socket.remoteAddress()), List.of());
        if (picked.isEmpty()) {
            socket.close();
            return;
        }
        Pick pick = picked.get();
        AtomicBoolean disconnected = new AtomicBoolean();
        socket.exceptionHandler(error -> socket.close());
        socket.closeHandler(ignored -> disconnected.set(true));
        LoadBalancerBackendAddress.resolve(vertx, pick.backend.getIpAddress())
                .compose(address -> tcpClient().connect(pick.backend.getPort(), address))
                .onSuccess(upstream -> joinTcp(route, pick, socket, upstream, disconnected.get()))
                .onFailure(error -> {
                    LOG.debugv("Load balancer {0} cannot reach backend {1}: {2}", route.loadBalancerId(),
                            pick.backend.name(), error.getMessage());
                    pick.release();
                    socket.close();
                });
    }

    /**
     * Relays both ways until either side closes, and closes the other once it has what was still on its
     * way. A client that closed already may have sent bytes, so its connection is relayed all the same.
     */
    private void joinTcp(Route route, Pick pick, NetSocket client, NetSocket upstream, boolean clientClosed) {
        upstream.pause();
        AtomicBoolean over = new AtomicBoolean();
        AtomicLong timer = new AtomicLong(-1);
        Runnable finish = () -> {
            if (over.compareAndSet(false, true)) {
                vertx.cancelTimer(timer.get());
                pick.release();
                client.close();
                upstream.close();
            }
        };
        Consumer<Throwable> failed = error -> LOG.debugv("TCP connection through load balancer {0} listener {1} "
                + "failed: {2}", route.loadBalancerId(), route.listenerName(), error.getMessage());
        // The listener's idle timeout ends with the client's socket, and the backend's has none: a backend
        // that stopped reading would keep what is left, and the connection, forever.
        Runnable clientEnded = () -> {
            if (!over.get() && timer.get() == -1) {
                timer.set(vertx.setTimer(TimeUnit.SECONDS.toMillis(route.idleTimeoutSeconds()),
                        ignored -> finish.run()));
            }
        };
        LoadBalancerRelay fromClient = new LoadBalancerRelay(vertx, client, upstream, () -> { }, finish);
        fromClient.start(failed);
        new LoadBalancerRelay(vertx, upstream, client, () -> { }, finish).start(failed);
        client.closeHandler(ignored -> {
            clientEnded.run();
            fromClient.end();
        });
        client.resume();
        upstream.resume();
        if (clientClosed) {
            clientEnded.run();
            fromClient.end();
        }
    }

    // ── Clients ────────────────────────────────────────────────────────────────

    private HttpClient proxyClient() {
        synchronized (clientLock) {
            return proxyClientLocked();
        }
    }

    private HttpClient proxyClientLocked() {
        if (proxyClient == null) {
            int keepAliveTimeout = config.services().loadbalancer().backendKeepAliveTimeoutSeconds();
            if (keepAliveTimeout < 0) {
                throw new IllegalArgumentException(
                        "floci-oci.services.loadbalancer.backend-keep-alive-timeout-seconds must be non-negative");
            }
            proxyClient = vertx.createHttpClient(new HttpClientOptions()
                    .setConnectTimeout(BACKEND_CONNECT_TIMEOUT_MILLIS)
                    .setKeepAlive(config.services().loadbalancer().backendKeepAlive())
                    .setKeepAliveTimeout(keepAliveTimeout),
                    new PoolOptions().setHttp1MaxSize(100));
        }
        return proxyClient;
    }

    private HttpClient tunnelClient() {
        synchronized (clientLock) {
            if (tunnelClient == null) {
                tunnelClient = vertx.createHttpClient(new HttpClientOptions()
                                .setConnectTimeout(BACKEND_CONNECT_TIMEOUT_MILLIS)
                                .setTcpKeepAlive(true),
                        new PoolOptions().setHttp1MaxSize(MAX_TUNNELS_PER_BACKEND));
            }
            return tunnelClient;
        }
    }

    private NetClient tcpClient() {
        synchronized (clientLock) {
            if (tcpClient == null) {
                tcpClient = vertx.createNetClient(new NetClientOptions()
                        .setConnectTimeout(BACKEND_CONNECT_TIMEOUT_MILLIS)
                        .setTcpKeepAlive(true));
            }
            return tcpClient;
        }
    }

    private static String hostAddress(SocketAddress address) {
        return address == null ? null : address.hostAddress();
    }

    private static String key(String loadBalancerId, String listenerName) {
        return loadBalancerId + "/" + listenerName;
    }
}
