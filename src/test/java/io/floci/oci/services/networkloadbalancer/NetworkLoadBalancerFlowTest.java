package io.floci.oci.services.networkloadbalancer;

import io.floci.oci.services.networkloadbalancer.model.StoredNlbBackend;
import io.floci.oci.services.networkloadbalancer.model.StoredNlbBackendSet;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NetworkLoadBalancerFlowTest {

    private static final StoredNlbBackend A = backend("a", 1, false, false, false);
    private static final StoredNlbBackend B = backend("b", 1, false, false, false);
    private static final StoredNlbBackend BACKUP = backend("backup", 1, false, true, false);

    private static StoredNlbBackend backend(String name, int weight, boolean drain, boolean backup, boolean offline) {
        return new StoredNlbBackend(name, "127.0.0.1", null, 80, weight, drain, backup, offline);
    }

    private static List<String> candidates(boolean failOpen, boolean activePreferred, String active,
                                           Set<String> unhealthy, StoredNlbBackend... backends) {
        Map<String, StoredNlbBackend> byName = new LinkedHashMap<>();
        for (StoredNlbBackend backend : backends) {
            byName.put(backend.name(), backend);
        }
        Predicate<StoredNlbBackend> healthy = backend -> !unhealthy.contains(backend.name());
        return NetworkLoadBalancerFlow.candidates(new StoredNlbBackendSet("set", "FIVE_TUPLE", null, true, failOpen,
                false, true, activePreferred, "IPV4", byName), healthy, active).stream()
                .map(StoredNlbBackend::name).toList();
    }

    private static NetworkLoadBalancerFlow flow(String protocol, String address, int port) {
        return new NetworkLoadBalancerFlow(protocol, address, port, "nlb", 443);
    }

    private static String chosen(NetworkLoadBalancerFlow flow, String policy, StoredNlbBackend... backends) {
        return flow.choose(List.of(backends), policy).orElseThrow().name();
    }

    @Test
    void offlineDrainedAndUnhealthyBackendsTakeNoNewTraffic() {
        assertEquals(List.of("b"), candidates(false, false, null, Set.of("a"), A, B,
                backend("drained", 1, true, false, false), backend("offline", 1, false, false, true)));
    }

    @Test
    void aBackupTakesTrafficOnlyWhenNoOtherBackendCan() {
        assertEquals(List.of("a"), candidates(false, false, null, Set.of(), BACKUP, A));
        assertEquals(List.of("backup"), candidates(false, false, null, Set.of("a"), BACKUP, A));
    }

    @Test
    void failOpenKeepsTheConfiguredDistributionOnceEveryBackendIsUnhealthy() {
        Set<String> all = Set.of("a", "b", "backup");
        assertEquals(List.of(), candidates(false, false, null, all, A, B, BACKUP));
        assertEquals(List.of("a", "b"), candidates(true, false, null, all, A, B, BACKUP));
        assertEquals(List.of("b"), candidates(true, false, null, Set.of("a", "backup"), A, B, BACKUP));
    }

    @Test
    void theActiveBackendStaysWhileItIsHealthy() {
        assertEquals(List.of("a"), candidates(false, true, null, Set.of(), A, BACKUP));
        assertEquals(List.of("backup"), candidates(false, true, "backup", Set.of(), A, BACKUP));
        assertEquals(List.of("a"), candidates(false, true, "backup", Set.of("backup"), A, BACKUP));
        assertEquals(List.of("a"), candidates(false, true, null, Set.of(), A, B));
    }

    @Test
    void eachPolicyHashesItsOwnPartOfTheFlow() {
        StoredNlbBackend[] backends = new StoredNlbBackend[16];
        for (int i = 0; i < backends.length; i++) {
            backends[i] = backend("backend-" + i, 1, false, false, false);
        }
        NetworkLoadBalancerFlow first = flow("TCP", "10.0.0.1", 50_000);
        for (String policy : List.of("TWO_TUPLE", "THREE_TUPLE")) {
            for (int port = 50_001; port < 50_020; port++) {
                assertEquals(chosen(first, policy, backends), chosen(flow("TCP", "10.0.0.1", port), policy, backends));
            }
        }
        assertEquals(chosen(first, "TWO_TUPLE", backends),
                chosen(flow("UDP", "10.0.0.1", 9), "TWO_TUPLE", backends));
        assertTrue(differs("THREE_TUPLE", backends, false), "the protocol is part of a 3-tuple");
        assertTrue(differs("FIVE_TUPLE", backends, true), "the source port is part of a 5-tuple");
    }

    private static boolean differs(String policy, StoredNlbBackend[] backends, boolean byPort) {
        for (int i = 1; i < 20; i++) {
            NetworkLoadBalancerFlow flow = flow("TCP", "10.0.0." + i, 50_000);
            NetworkLoadBalancerFlow other = byPort ? flow("TCP", "10.0.0." + i, 50_001)
                    : flow("UDP", "10.0.0." + i, 50_000);
            if (!chosen(flow, policy, backends).equals(chosen(other, policy, backends))) {
                return true;
            }
        }
        return false;
    }

    @Test
    void weightsShareTheFlows() {
        Map<String, Integer> shares = new TreeMap<>();
        StoredNlbBackend heavy = backend("heavy", 3, false, false, false);
        for (int port = 1024; port < 41_024; port++) {
            shares.merge(chosen(flow("TCP", "10.0.0.1", port), "FIVE_TUPLE", A, heavy), 1, Integer::sum);
        }
        assertEquals(0.75, shares.get("heavy") / 40_000.0, 0.02);
    }

    @Test
    void onlyTheFlowsOfABackendThatLeavesMove() {
        StoredNlbBackend c = backend("c", 1, false, false, false);
        for (int port = 1024; port < 3024; port++) {
            NetworkLoadBalancerFlow flow = flow("TCP", "10.0.0.1", port);
            String before = chosen(flow, "FIVE_TUPLE", A, B, c);
            if (!before.equals("c")) {
                assertEquals(before, chosen(flow, "FIVE_TUPLE", A, B));
            }
        }
    }
}
