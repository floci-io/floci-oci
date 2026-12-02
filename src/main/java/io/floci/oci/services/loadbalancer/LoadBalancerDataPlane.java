package io.floci.oci.services.loadbalancer;

import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.common.docker.CurrentContainerNetworkResolver;
import io.floci.oci.core.common.docker.PortAllocator;
import io.floci.oci.services.loadbalancer.model.StoredBackend;
import io.floci.oci.services.loadbalancer.model.StoredBackendSet;
import io.floci.oci.services.loadbalancer.model.StoredListener;
import io.floci.oci.services.loadbalancer.model.StoredLoadBalancer;
import io.netty.channel.ConnectTimeoutException;
import io.vertx.core.Future;
import io.vertx.core.MultiMap;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.http.PoolOptions;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.net.NetClient;
import io.vertx.core.net.NetClientOptions;
import io.vertx.core.net.NetServer;
import io.vertx.core.net.NetServerOptions;
import io.vertx.core.net.NetSocket;
import io.vertx.core.net.SocketAddress;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * The Load Balancer data plane: every listener binds a host port of its own from
 * {@code floci-oci.services.loadbalancer.listener-base-port}..{@code listener-max-port}, since the
 * wire {@code ipAddresses} carries no port and many load balancers may each listen on 80. An
 * HTTP or HTTP2 listener proxies each request, a TCP listener relays each connection, to a
 * backend of its default backend set picked by {@link LoadBalancerBackendPicker}. A GRPC listener
 * binds nothing. The bound port is logged; a listener keeps it across updates and, with persistent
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
    private static final int BACKEND_CONNECT_TIMEOUT_MILLIS = 10_000;

    private final Vertx vertx;
    private final EmulatorConfig config;
    private final PortAllocator portAllocator;
    private final LoadBalancerHealthChecker healthChecker;
    private final CurrentContainerNetworkResolver networkResolver;
    private final Map<String, ListenerRuntime> listeners = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> sequences = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> connections = new ConcurrentHashMap<>();
    private final Set<String> unservedWarned = ConcurrentHashMap.newKeySet();
    private final Object clientLock = new Object();
    private HttpClient proxyClient;
    private NetClient tcpClient;
    private volatile Consumer<MovedHostPort> hostPortMoved = ignored -> { };

    @Inject
    public LoadBalancerDataPlane(Vertx vertx, EmulatorConfig config, PortAllocator portAllocator,
                                 LoadBalancerHealthChecker healthChecker,
                                 CurrentContainerNetworkResolver networkResolver) {
        this.vertx = vertx;
        this.config = config;
        this.portAllocator = portAllocator;
        this.healthChecker = healthChecker;
        this.networkResolver = networkResolver;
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
    record Route(String loadBalancerId, String listenerName, int listenerPort, StoredBackendSet backendSet,
                 boolean requestIdEnabled, String requestIdHeader) {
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
        private volatile Route route;
        private HttpServer httpServer;
        private NetServer netServer;
        private long generation;
        private int attempts;
        private boolean closed;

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
                Route route = route(lb, listener);
                ListenerRuntime runtime = listeners.get(key);
                if (runtime == null) {
                    runtime = new ListenerRuntime(key, lb, listener.getName());
                    runtime.hostPort = claimPort(listener.getHostPort());
                    runtime.tcp = tcp;
                    runtime.idleTimeoutSeconds = idleTimeout;
                    runtime.route = route;
                    listeners.put(key, runtime);
                    created.add(runtime);
                    start(runtime);
                } else {
                    runtime.route = route;
                    if (runtime.tcp != tcp || runtime.idleTimeoutSeconds != idleTimeout) {
                        runtime.tcp = tcp;
                        runtime.idleTimeoutSeconds = idleTimeout;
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

    @PreDestroy
    void shutdown() {
        clear();
        synchronized (clientLock) {
            if (proxyClient != null) {
                proxyClient.close();
                proxyClient = null;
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
        String ownContainerId = ownContainerId();
        if (previous != null && previous >= base && previous <= max
                && portAllocator.reclaim(previous, ownContainerId)) {
            return previous;
        }
        return allocatePort(ownContainerId);
    }

    private int allocatePort(String ownContainerId) {
        int base = config.services().loadbalancer().listenerBasePort();
        int max = config.services().loadbalancer().listenerMaxPort();
        try {
            return portAllocator.allocate(base, max, ownContainerId);
        } catch (RuntimeException e) {
            throw OciException.limitExceeded("No free host port for a load balancer listener in " + base + "-" + max
                    + "; raise floci-oci.services.loadbalancer.listener-max-port");
        }
    }

    private String ownContainerId() {
        return networkResolver.resolveContainerId().orElse(null);
    }

    private void start(ListenerRuntime runtime) {
        long generation = ++runtime.generation;
        int port = runtime.hostPort;
        if (runtime.tcp) {
            NetServer server = vertx.createNetServer(new NetServerOptions()
                    .setHost("0.0.0.0")
                    .setPort(port)
                    .setTcpKeepAlive(true)
                    .setIdleTimeout(runtime.idleTimeoutSeconds)
                    .setIdleTimeoutUnit(TimeUnit.SECONDS));
            server.connectHandler(socket -> handleTcp(runtime, socket));
            runtime.netServer = server;
            server.listen().onComplete(outcome -> onListen(runtime, generation, outcome.cause()));
        } else {
            HttpServer server = vertx.createHttpServer(new HttpServerOptions()
                    .setHost("0.0.0.0")
                    .setPort(port)
                    .setIdleTimeout(runtime.idleTimeoutSeconds)
                    .setIdleTimeoutUnit(TimeUnit.SECONDS));
            server.requestHandler(request -> handleHttp(runtime, request));
            runtime.httpServer = server;
            server.listen().onComplete(outcome -> onListen(runtime, generation, outcome.cause()));
        }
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
     * A port the allocator found free can still be taken before the bind: move to another one.
     * Returns the port a listener moved to once it is bound there, for the service to store.
     */
    private synchronized MovedHostPort listened(ListenerRuntime runtime, long generation, Throwable failure) {
        if (runtime.generation != generation || runtime.closed) {
            return null;
        }
        Route route = runtime.route;
        if (failure == null) {
            runtime.attempts = 0;
            LOG.infov("Load balancer {0} listener {1} ({2} port {3}) is served on host port {4}",
                    runtime.loadBalancerId, runtime.name, runtime.tcp ? "TCP" : "HTTP",
                    String.valueOf(route.listenerPort()), String.valueOf(runtime.hostPort));
            if (!runtime.moved) {
                return null;
            }
            runtime.moved = false;
            return new MovedHostPort(runtime.tenancyId, runtime.region, runtime.loadBalancerId, runtime.name,
                    runtime.hostPort);
        }
        LOG.warnv("Load balancer {0} listener {1} could not bind host port {2}: {3}", runtime.loadBalancerId,
                runtime.name, String.valueOf(runtime.hostPort), failure.getMessage());
        closeServers(runtime);
        int failed = runtime.hostPort;
        if (++runtime.attempts < MAX_BIND_ATTEMPTS) {
            try {
                runtime.hostPort = allocatePort(ownContainerId());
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
        closeServers(runtime).onComplete(ignored -> {
            synchronized (this) {
                if (!runtime.closed && runtime.generation == generation) {
                    start(runtime);
                }
            }
        });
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

    private static Future<Void> closeServers(ListenerRuntime runtime) {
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

    private static Route route(StoredLoadBalancer lb, StoredListener listener) {
        StoredBackendSet set = lb.getBackendSets().get(listener.getDefaultBackendSetName());
        return new Route(lb.getId(), listener.getName(), listener.getPort(),
                set == null ? new StoredBackendSet() : new StoredBackendSet(set),
                lb.isRequestIdEnabled(), lb.getRequestIdHeader());
    }

    private static int idleTimeoutSeconds(StoredListener listener, boolean tcp) {
        Map<String, Object> connection = listener.getConnectionConfiguration();
        Object idle = connection == null ? null : connection.get("idleTimeout");
        if (idle instanceof Number number && number.longValue() > 0) {
            return (int) Math.min(Integer.MAX_VALUE, number.longValue());
        }
        return tcp ? DEFAULT_TCP_IDLE_TIMEOUT_SECONDS : DEFAULT_HTTP_IDLE_TIMEOUT_SECONDS;
    }

    /** The backend for a new connection, with its connection counted until {@code release} runs. */
    private Optional<Pick> pick(Route route, String clientIp) {
        StoredBackendSet set = route.backendSet();
        String setKey = route.loadBalancerId() + "/" + set.getName();
        long sequence = sequences.computeIfAbsent(setKey, ignored -> new AtomicLong()).getAndIncrement();
        String policy = set.getPolicy() == null ? "ROUND_ROBIN" : set.getPolicy();
        return LoadBalancerBackendPicker.pick(policy, set.getBackends().values(),
                        backend -> healthChecker.healthy(route.loadBalancerId(), set.getName(), backend.name()),
                        clientIp, sequence, backend -> counter(setKey, backend).get())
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
        Optional<Pick> picked = pick(route, clientIp);
        if (picked.isEmpty()) {
            request.response().setStatusCode(502).end();
            return;
        }
        Pick pick = picked.get();
        request.response().endHandler(ignored -> pick.release());
        request.response().closeHandler(ignored -> pick.release());
        request.pause();
        LoadBalancerBackendAddress.resolve(vertx, pick.backend.getIpAddress())
                .onSuccess(address -> proxy(request, route, address, pick.backend.getPort(), clientIp))
                .onFailure(error -> {
                    LOG.debugv("Load balancer {0} cannot reach backend {1}: {2}", route.loadBalancerId(),
                            pick.backend.name(), error.getMessage());
                    request.resume();
                    request.response().setStatusCode(502).end();
                });
    }

    private void proxy(HttpServerRequest request, Route route, String address, int port, String clientIp) {
        String requestId = null;
        if (route.requestIdEnabled()) {
            requestId = request.getHeader(route.requestIdHeader());
            if (requestId == null) {
                requestId = UUID.randomUUID().toString().replace("-", "");
            }
        }
        String finalRequestId = requestId;
        RequestOptions options = new RequestOptions()
                .setHost(address)
                .setPort(port)
                .setURI(request.uri())
                .setMethod(request.method());
        proxyClient().request(options)
                .onSuccess(backendRequest -> {
                    Set<String> requestHopByHop = hopByHop(request.headers());
                    request.headers().forEach(entry -> {
                        if (!requestHopByHop.contains(entry.getKey().toLowerCase(Locale.ROOT))) {
                            backendRequest.headers().add(entry.getKey(), entry.getValue());
                        }
                    });
                    forwardedHeaders(request, backendRequest.headers(), route, clientIp);
                    if (finalRequestId != null) {
                        backendRequest.putHeader(route.requestIdHeader(), finalRequestId);
                    }
                    if (!config.services().loadbalancer().backendKeepAlive()) {
                        backendRequest.putHeader("Connection", "close");
                    }
                    backendRequest.response()
                            .onSuccess(backendResponse -> {
                                HttpServerResponse response = request.response();
                                response.setStatusCode(backendResponse.statusCode());
                                copyResponseHeaders(backendResponse.headers(), response);
                                if (finalRequestId != null) {
                                    response.putHeader(route.requestIdHeader(), finalRequestId);
                                }
                                if (backendResponse.getHeader("Content-Length") == null) {
                                    response.setChunked(true);
                                }
                                backendResponse.pipeTo(response);
                            })
                            .onFailure(error -> {
                                if (request.response().headWritten()) {
                                    request.connection().close();
                                } else {
                                    request.response().setStatusCode(502).end();
                                }
                            });
                    backendRequest.send(request);
                    request.resume();
                })
                .onFailure(error -> {
                    request.resume();
                    request.response().setStatusCode(isTimeout(error) ? 504 : 502).end();
                });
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
        String host = request.getHeader("Host");
        if (host != null) {
            headers.set("X-Forwarded-Host", host);
        }
        headers.set("X-Forwarded-Port", String.valueOf(route.listenerPort()));
        headers.set("X-Forwarded-Proto", "http");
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
        Optional<Pick> picked = pick(route, hostAddress(socket.remoteAddress()));
        if (picked.isEmpty()) {
            socket.close();
            return;
        }
        Pick pick = picked.get();
        AtomicBoolean disconnected = new AtomicBoolean();
        socket.exceptionHandler(error -> socket.close());
        socket.closeHandler(ignored -> {
            disconnected.set(true);
            pick.release();
        });
        LoadBalancerBackendAddress.resolve(vertx, pick.backend.getIpAddress())
                .compose(address -> tcpClient().connect(pick.backend.getPort(), address))
                .onSuccess(upstream -> {
                    if (disconnected.get()) {
                        upstream.close();
                        return;
                    }
                    socket.closeHandler(ignored -> {
                        pick.release();
                        upstream.close();
                    });
                    upstream.exceptionHandler(error -> upstream.close());
                    upstream.closeHandler(ignored -> socket.close());
                    socket.pipeTo(upstream);
                    upstream.pipeTo(socket);
                })
                .onFailure(error -> {
                    LOG.debugv("Load balancer {0} cannot reach backend {1}: {2}", route.loadBalancerId(),
                            pick.backend.name(), error.getMessage());
                    socket.close();
                });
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
