package io.floci.oci.services.loadbalancer;

import io.vertx.core.http.HttpConnection;

import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** The open connections of an HTTP listener by client address, for its IP_BASED_MAX_CONNECTIONS rule. */
final class LoadBalancerClientConnections {

    private final Map<String, Integer> open = new ConcurrentHashMap<>();
    private final Map<HttpConnection, String> clients = new ConcurrentHashMap<>();
    private final Set<HttpConnection> refused = ConcurrentHashMap.newKeySet();

    /** Counts a new connection until it closes. One over the limit is not counted, and gets no request through. */
    void opened(HttpConnection connection, Optional<Integer> limit) {
        String client = connection.remoteAddress().hostAddress();
        clients.put(connection, client);
        int count = open.merge(client, 1, Integer::sum);
        if (limit.isPresent() && count > limit.get()) {
            closed(connection);
            refused.add(connection);
        }
        connection.closeHandler(ignored -> {
            closed(connection);
            refused.remove(connection);
        });
    }

    /** Counts a connection down, once. */
    void closed(HttpConnection connection) {
        String client = clients.remove(connection);
        if (client != null) {
            open.computeIfPresent(client, (ignored, count) -> count == 1 ? null : count - 1);
        }
    }

    boolean isRefused(HttpConnection connection) {
        return refused.contains(connection);
    }
}
