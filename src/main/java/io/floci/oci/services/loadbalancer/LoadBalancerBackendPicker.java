package io.floci.oci.services.loadbalancer;

import io.floci.oci.services.loadbalancer.model.StoredBackend;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;

/**
 * Chooses the backend a new connection goes to, by the backend set's policy (oci-go-sdk
 * loadbalancer/backend.go and the Load Balancer policies documentation):
 *
 * <ul>
 *   <li>an {@code offline} or {@code drain} backend gets no new traffic;</li>
 *   <li>a backend that failed its health check gets none either;</li>
 *   <li>a {@code backup} backend gets traffic only when no other backend can take it;</li>
 *   <li>{@code weight} gives a backend that many shares of the new connections.</li>
 * </ul>
 */
final class LoadBalancerBackendPicker {

    private LoadBalancerBackendPicker() {
    }

    /**
     * @param sequence          a counter that grows by one per pick, for round robin and for
     *                          breaking least-connections ties
     * @param activeConnections the connections each backend serves right now
     */
    static Optional<StoredBackend> pick(String policy, Collection<StoredBackend> backends,
                                        Predicate<StoredBackend> healthy, String clientIp, long sequence,
                                        ToIntFunction<StoredBackend> activeConnections) {
        List<StoredBackend> candidates = candidates(backends, healthy);
        if (candidates.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(switch (policy) {
            case "IP_HASH" -> weighted(candidates, clientIp == null ? 0 : clientIp.hashCode());
            case "LEAST_CONNECTIONS" -> leastConnections(candidates, sequence, activeConnections);
            default -> weighted(candidates, sequence);
        });
    }

    /**
     * Whether a backend still takes the requests of a session kept on it. A drained one does: "The
     * Load Balancer service considers a server marked drain available for existing persisted
     * sessions" (https://docs.oracle.com/en-us/iaas/Content/Balance/Reference/sessionpersistence.htm).
     */
    static boolean keepsSessions(StoredBackend backend, Predicate<StoredBackend> healthy) {
        return !backend.isOffline() && healthy.test(backend);
    }

    /** The backends that may take a new connection: the primaries, or the backups when no primary can. */
    static List<StoredBackend> candidates(Collection<StoredBackend> backends, Predicate<StoredBackend> healthy) {
        List<StoredBackend> primaries = new ArrayList<>();
        List<StoredBackend> backups = new ArrayList<>();
        for (StoredBackend backend : backends) {
            if (backend.isOffline() || backend.isDrain() || !healthy.test(backend)) {
                continue;
            }
            if (backend.isBackup()) {
                backups.add(backend);
            } else {
                primaries.add(backend);
            }
        }
        return primaries.isEmpty() ? backups : primaries;
    }

    private static StoredBackend weighted(List<StoredBackend> candidates, long slot) {
        long total = 0;
        for (StoredBackend backend : candidates) {
            total += weight(backend);
        }
        long position = Math.floorMod(slot, total);
        for (StoredBackend backend : candidates) {
            position -= weight(backend);
            if (position < 0) {
                return backend;
            }
        }
        return candidates.getLast();
    }

    /** The fewest connections per unit of weight; ties take turns. */
    private static StoredBackend leastConnections(List<StoredBackend> candidates, long sequence,
                                                  ToIntFunction<StoredBackend> activeConnections) {
        List<StoredBackend> least = new ArrayList<>();
        StoredBackend best = null;
        for (StoredBackend backend : candidates) {
            if (best == null) {
                best = backend;
                least.add(backend);
                continue;
            }
            long comparison = (long) activeConnections.applyAsInt(backend) * weight(best)
                    - (long) activeConnections.applyAsInt(best) * weight(backend);
            if (comparison < 0) {
                best = backend;
                least.clear();
                least.add(backend);
            } else if (comparison == 0) {
                least.add(backend);
            }
        }
        return least.get((int) Math.floorMod(sequence, (long) least.size()));
    }

    private static int weight(StoredBackend backend) {
        return Math.max(1, backend.getWeight());
    }
}
