package io.floci.oci.services.networkloadbalancer;

import io.floci.oci.services.networkloadbalancer.model.StoredNlbBackend;
import io.floci.oci.services.networkloadbalancer.model.StoredNlbBackendSet;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * A client's TCP connection or UDP exchange with a listener, and the backend its policy gives it: "Routes
 * incoming traffic based on 5-Tuple (source IP and port, destination IP and port, protocol) Hash", or on fewer
 * of them (https://docs.oracle.com/en-us/iaas/Content/NetworkLoadBalancer/introduction.htm#Policies).
 */
record NetworkLoadBalancerFlow(String protocol, String sourceAddress, int sourcePort, String networkLoadBalancerId,
                               int listenerPort) {

    /**
     * The backends that take new traffic: those neither offline, drained nor unhealthy, and a backup only when no
     * other one is left. With {@code isFailOpen}, unhealthy ones count again once every backend is.
     *
     * @param active the backend that serves a set with {@code areOperationallyActiveBackendsPreferred} now, or null
     */
    static List<StoredNlbBackend> candidates(StoredNlbBackendSet set, Predicate<StoredNlbBackend> healthy,
                                             String active) {
        List<StoredNlbBackend> open = set.backends().values().stream()
                .filter(backend -> !backend.offline() && !backend.drain())
                .toList();
        List<StoredNlbBackend> usable = open.stream().filter(healthy).toList();
        if (usable.isEmpty() && set.failOpen()) {
            usable = open;
        }
        if (set.activeBackendPreferred()) {
            List<StoredNlbBackend> serving = usable.stream().filter(b -> b.name().equals(active)).toList();
            if (!serving.isEmpty()) {
                return serving;
            }
        }
        List<StoredNlbBackend> primaries = usable.stream().filter(backend -> !backend.backup()).toList();
        List<StoredNlbBackend> chosen = primaries.isEmpty() ? usable : primaries;
        return set.activeBackendPreferred() && chosen.size() > 1 ? chosen.subList(0, 1) : chosen;
    }

    /**
     * Weighted rendezvous hashing: each backend draws a score from the flow's hash and the highest one wins, in
     * proportion to the weights. Only the flows of a backend that leaves move, so the others keep theirs.
     */
    Optional<StoredNlbBackend> choose(Collection<StoredNlbBackend> candidates, String policy) {
        String tuple = switch (policy) {
            case "TWO_TUPLE" -> sourceAddress + "|" + networkLoadBalancerId;
            case "THREE_TUPLE" -> sourceAddress + "|" + networkLoadBalancerId + "|" + protocol;
            default -> sourceAddress + "|" + networkLoadBalancerId + "|" + protocol + "|" + sourcePort + "|"
                    + listenerPort;
        };
        StoredNlbBackend best = null;
        double bestScore = Double.NEGATIVE_INFINITY;
        for (StoredNlbBackend backend : candidates) {
            double score = -backend.weight() / Math.log(unit(tuple + "|" + backend.name()));
            if (score > bestScore) {
                best = backend;
                bestScore = score;
            }
        }
        return Optional.ofNullable(best);
    }

    /** A hash of {@code text} as a number strictly between 0 and 1: FNV-1a with the finalizer of MurmurHash3. */
    private static double unit(String text) {
        long hash = 0xcbf29ce484222325L;
        for (int i = 0; i < text.length(); i++) {
            hash = (hash ^ text.charAt(i)) * 0x100000001b3L;
        }
        hash = (hash ^ (hash >>> 33)) * 0xff51afd7ed558ccdL;
        hash = (hash ^ (hash >>> 33)) * 0xc4ceb9fe1a85ec53L;
        hash ^= hash >>> 33;
        return ((hash >>> 11) + 0.5) / (1L << 53);
    }
}
