package io.floci.oci.services.loadbalancer;

import io.vertx.core.MultiMap;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpConnection;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpVersion;
import io.vertx.core.net.NetSocket;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A WebSocket connection through an HTTP listener, from the client's handshake until either side
 * closes. Once the backend has switched protocols the two connections are joined and relay bytes.
 *
 * <p>The listener's idle timeout applies to each direction by itself: "for HTTP and WebSocket
 * connections, a send operation doesn't reset the timer for receive operations and a receive
 * operation doesn't reset the timer for send operations"
 * (https://docs.oracle.com/en-us/iaas/Content/Balance/Reference/connectionreuse.htm).
 */
final class LoadBalancerTunnel {

    private static final Logger LOG = Logger.getLogger(LoadBalancerTunnel.class);

    private final Vertx vertx;
    private final LoadBalancerDataPlane.Route route;
    private final LoadBalancerRoutingCondition.Request request;
    private final String backendSetName;
    private final String backendName;
    private final HttpConnection client;
    private final Runnable onOver;
    private final AtomicBoolean over = new AtomicBoolean();
    private volatile HttpConnection backend;
    private volatile NetSocket clientSocket;
    private volatile NetSocket backendSocket;
    private volatile long lastFromClient;
    private volatile long lastFromBackend;
    private volatile long timer = -1;

    /** @param onOver runs once, when the tunnel closed or the handshake came to nothing */
    LoadBalancerTunnel(Vertx vertx, LoadBalancerDataPlane.Route route, LoadBalancerRoutingCondition.Request request,
                       String backendSetName, String backendName, HttpConnection client, Runnable onOver) {
        this.vertx = vertx;
        this.route = route;
        this.request = request;
        this.backendSetName = backendSetName;
        this.backendName = backendName;
        this.client = client;
        this.onOver = onOver;
    }

    /** Whether this is the opening handshake of RFC 6455 section 4.1, the only upgrade a listener passes on. */
    static boolean isHandshake(HttpServerRequest request) {
        MultiMap headers = request.headers();
        String length = headers.get("Content-Length");
        return request.version() == HttpVersion.HTTP_1_1
                && request.method() == HttpMethod.GET
                && hasToken(headers.getAll("Connection"), "upgrade")
                && hasToken(headers.getAll("Upgrade"), "websocket")
                && headers.contains("Sec-WebSocket-Key")
                && !headers.contains("Transfer-Encoding")
                && (length == null || "0".equals(length.trim()));
    }

    static boolean hasToken(List<String> values, String token) {
        for (String value : values) {
            for (String candidate : value.split(",")) {
                if (token.equalsIgnoreCase(candidate.trim())) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Whether the listener, as it is now, would still have this connection go where it goes. */
    boolean servedBy(LoadBalancerDataPlane.Route current) {
        return route.keepsConnectionTo(current, request, backendSetName, backendName);
    }

    boolean isOver() {
        return over.get();
    }

    /** Whether the client's connection became a WebSocket, after which it reports no close of its own. */
    boolean isJoined() {
        return clientSocket != null;
    }

    /** The connection the handshake goes out on; closed at once when the tunnel is over already. */
    void backend(HttpConnection connection) {
        backend = connection;
        if (over.get()) {
            closeBackend();
        }
    }

    /** Joins the two ends. Both have to be paused, so what came with the handshake is still to be read. */
    void join(NetSocket fromClient, NetSocket fromBackend) {
        clientSocket = fromClient;
        backendSocket = fromBackend;
        long now = System.nanoTime();
        lastFromClient = now;
        lastFromBackend = now;
        new LoadBalancerRelay(vertx, fromClient, fromBackend, () -> lastFromClient = System.nanoTime(), this::close)
                .start(this::failed);
        new LoadBalancerRelay(vertx, fromBackend, fromClient, () -> lastFromBackend = System.nanoTime(), this::close)
                .start(this::failed);
        scheduleIdleCheck(TimeUnit.SECONDS.toNanos(route.idleTimeoutSeconds()));
        if (over.get()) {
            closeEnds();
            return;
        }
        fromClient.resume();
        fromBackend.resume();
    }

    /** Closes both ends. */
    void close() {
        if (finish()) {
            closeEnds();
        }
    }

    /** The backend did not switch protocols: lets go of it and leaves the client its HTTP connection. */
    void refused() {
        if (finish()) {
            closeBackend();
        }
    }

    private boolean finish() {
        if (!over.compareAndSet(false, true)) {
            return false;
        }
        vertx.cancelTimer(timer);
        onOver.run();
        return true;
    }

    private void closeEnds() {
        NetSocket socket = clientSocket;
        if (socket != null) {
            socket.close();
        } else {
            client.close();
        }
        closeBackend();
    }

    private void closeBackend() {
        NetSocket socket = backendSocket;
        HttpConnection connection = backend;
        if (socket != null) {
            socket.close();
        } else if (connection != null) {
            connection.close();
        }
    }

    private void failed(Throwable error) {
        LOG.debugv("WebSocket through load balancer {0} listener {1} failed: {2}", route.loadBalancerId(),
                route.listenerName(), error.getMessage());
    }

    private void scheduleIdleCheck(long delayNanos) {
        long delayMillis = Math.max(1, TimeUnit.NANOSECONDS.toMillis(delayNanos) + 1);
        timer = vertx.setTimer(delayMillis, ignored -> {
            long timeout = TimeUnit.SECONDS.toNanos(route.idleTimeoutSeconds());
            long now = System.nanoTime();
            long idle = Math.max(now - lastFromClient, now - lastFromBackend);
            if (idle >= timeout) {
                LOG.debugv("WebSocket through load balancer {0} listener {1} idle for {2} s: closing it",
                        route.loadBalancerId(), route.listenerName(), String.valueOf(route.idleTimeoutSeconds()));
                close();
            } else if (!over.get()) {
                scheduleIdleCheck(timeout - idle);
            }
        });
        if (over.get()) {
            vertx.cancelTimer(timer);
        }
    }
}
