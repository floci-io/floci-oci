package io.floci.oci.services.loadbalancer;

import io.floci.oci.services.loadbalancer.model.StoredBackend;
import io.netty.channel.ConnectTimeoutException;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.ConnectException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class LoadBalancerBackendPickerTest {

    private static StoredBackend backend(String ip, int weight) {
        StoredBackend backend = new StoredBackend();
        backend.setIpAddress(ip);
        backend.setPort(8080);
        backend.setWeight(weight);
        return backend;
    }

    private static List<String> picks(String policy, List<StoredBackend> backends, int count) {
        List<String> picked = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            picked.add(LoadBalancerBackendPicker.pick(policy, backends, backend -> true, "10.1.1.1", i,
                    backend -> 0).orElseThrow().getIpAddress());
        }
        return picked;
    }

    @Test
    void roundRobinFollowsTheWeights() {
        List<StoredBackend> backends = List.of(backend("10.0.0.1", 1), backend("10.0.0.2", 3));
        List<String> picked = picks("ROUND_ROBIN", backends, 8);
        assertEquals(2, picked.stream().filter("10.0.0.1"::equals).count());
        assertEquals(6, picked.stream().filter("10.0.0.2"::equals).count());
    }

    @Test
    void offlineAndDrainedBackendsGetNoTraffic() {
        StoredBackend offline = backend("10.0.0.1", 1);
        offline.setOffline(true);
        StoredBackend drained = backend("10.0.0.2", 1);
        drained.setDrain(true);
        List<String> picked = picks("ROUND_ROBIN", List.of(offline, drained, backend("10.0.0.3", 1)), 5);
        assertEquals(List.of("10.0.0.3", "10.0.0.3", "10.0.0.3", "10.0.0.3", "10.0.0.3"), picked);
    }

    @Test
    void backupsServeOnlyWhenNoPrimaryIsHealthy() {
        StoredBackend primary = backend("10.0.0.1", 1);
        StoredBackend backup = backend("10.0.0.2", 1);
        backup.setBackup(true);
        List<StoredBackend> backends = List.of(primary, backup);
        assertEquals(List.of("10.0.0.1", "10.0.0.1", "10.0.0.1"), picks("ROUND_ROBIN", backends, 3));

        Optional<StoredBackend> failedOver = LoadBalancerBackendPicker.pick("ROUND_ROBIN", backends,
                candidate -> candidate != primary, null, 0, candidate -> 0);
        assertEquals("10.0.0.2", failedOver.orElseThrow().getIpAddress());
    }

    @Test
    void aDrainedBackendKeepsItsSessionsAnOfflineOrUnhealthyOneDoesNot() {
        StoredBackend drained = backend("10.0.0.1", 1);
        drained.setDrain(true);
        assertTrue(LoadBalancerBackendPicker.keepsSessions(drained, candidate -> true));
        assertFalse(LoadBalancerBackendPicker.keepsSessions(drained, candidate -> false));
        StoredBackend offline = backend("10.0.0.2", 1);
        offline.setOffline(true);
        assertFalse(LoadBalancerBackendPicker.keepsSessions(offline, candidate -> true));
    }

    @Test
    void noHealthyBackendPicksNothing() {
        assertTrue(LoadBalancerBackendPicker.pick("ROUND_ROBIN", List.of(backend("10.0.0.1", 1)),
                candidate -> false, null, 0, candidate -> 0).isEmpty());
        assertTrue(LoadBalancerBackendPicker.pick("IP_HASH", List.of(), candidate -> true, "10.1.1.1", 0,
                candidate -> 0).isEmpty());
    }

    @Test
    void ipHashKeepsAClientOnOneBackend() {
        List<StoredBackend> backends = List.of(backend("10.0.0.1", 1), backend("10.0.0.2", 1),
                backend("10.0.0.3", 1));
        assertEquals(1, Set.copyOf(picks("IP_HASH", backends, 10)).size());
    }

    @Test
    void leastConnectionsPrefersTheIdlestBackendPerWeight() {
        StoredBackend busy = backend("10.0.0.1", 1);
        StoredBackend idle = backend("10.0.0.2", 1);
        StoredBackend heavy = backend("10.0.0.3", 4);
        Map<StoredBackend, Integer> active = new HashMap<>(Map.of(busy, 3, idle, 1, heavy, 2));
        StoredBackend picked = LoadBalancerBackendPicker.pick("LEAST_CONNECTIONS", List.of(busy, idle, heavy),
                candidate -> true, null, 0, active::get).orElseThrow();
        assertSame(heavy, picked, "2 connections at weight 4 is lighter than 1 at weight 1");

        active.put(heavy, 8);
        picked = LoadBalancerBackendPicker.pick("LEAST_CONNECTIONS", List.of(busy, idle, heavy),
                candidate -> true, null, 0, active::get).orElseThrow();
        assertSame(idle, picked);
    }

    @Test
    void leastConnectionsTiesTakeTurns() {
        List<StoredBackend> backends = List.of(backend("10.0.0.1", 1), backend("10.0.0.2", 1));
        assertEquals(List.of("10.0.0.1", "10.0.0.2", "10.0.0.1"), picks("LEAST_CONNECTIONS", backends, 3));
    }

    @Test
    void backendSetStatusFollowsTheSdkRules() {
        assertEquals("UNKNOWN", LoadBalancerHealthRules.backendSetStatus(List.of("OK"), false));
        assertEquals("UNKNOWN", LoadBalancerHealthRules.backendSetStatus(List.of(), true));
        assertEquals("OK", LoadBalancerHealthRules.backendSetStatus(List.of("OK", "OK"), true));
        assertEquals("WARNING", LoadBalancerHealthRules.backendSetStatus(List.of("OK", "CRITICAL"), true));
        assertEquals("CRITICAL", LoadBalancerHealthRules.backendSetStatus(List.of("OK", "CRITICAL", "CRITICAL"),
                true));
        assertEquals("UNKNOWN", LoadBalancerHealthRules.backendSetStatus(List.of("OK", "UNKNOWN", "UNKNOWN"),
                true));
    }

    @Test
    void loadBalancerStatusFollowsTheSdkRules() {
        assertEquals("UNKNOWN", LoadBalancerHealthRules.loadBalancerStatus(List.of("OK"), false));
        assertEquals("UNKNOWN", LoadBalancerHealthRules.loadBalancerStatus(List.of(), true));
        assertEquals("OK", LoadBalancerHealthRules.loadBalancerStatus(List.of("OK", "OK"), true));
        assertEquals("CRITICAL", LoadBalancerHealthRules.loadBalancerStatus(List.of("WARNING", "CRITICAL"), true));
        assertEquals("WARNING", LoadBalancerHealthRules.loadBalancerStatus(List.of("OK", "WARNING"), true));
        assertEquals("UNKNOWN", LoadBalancerHealthRules.loadBalancerStatus(List.of("OK", "UNKNOWN", "UNKNOWN"),
                true));
        assertEquals("WARNING", LoadBalancerHealthRules.loadBalancerStatus(List.of("OK", "UNKNOWN"), true));
    }

    @Test
    void backendStateDecidesOnTheFirstCheckThenWaitsForRetries() {
        LoadBalancerHealthChecker.BackendState state = new LoadBalancerHealthChecker.BackendState();
        assertEquals("UNKNOWN", state.snapshot().status());
        Instant now = Instant.parse("2026-11-29T10:00:00Z");

        state.record("OK", 3, now);
        assertEquals("OK", state.snapshot().status());
        state.record("CONNECT_FAILED", 3, now);
        state.record("TIMED_OUT", 3, now);
        assertEquals("OK", state.snapshot().status(), "two failures are under retries=3");
        state.record("INVALID_STATUS_CODE", 3, now);
        assertEquals("CRITICAL", state.snapshot().status());
        assertEquals("INVALID_STATUS_CODE", state.snapshot().lastResult());
        assertEquals(now, state.snapshot().timestamp());

        state.record("OK", 3, now);
        state.record("OK", 3, now);
        assertEquals("CRITICAL", state.snapshot().status());
        state.record("OK", 3, now);
        assertEquals("OK", state.snapshot().status());
    }

    @Test
    void failuresMapToHealthCheckResults() {
        assertEquals("CONNECT_FAILED", LoadBalancerHealthChecker.failureResult(
                new RuntimeException(new ConnectException("refused"))));
        assertEquals("TIMED_OUT", LoadBalancerHealthChecker.failureResult(
                new ConnectTimeoutException("slow")));
        assertEquals("IO_ERROR", LoadBalancerHealthChecker.failureResult(new IllegalStateException("reset")));
        assertTrue(LoadBalancerHealthChecker.bodyMatches("^((?!false).|\\s)*$", "status: true"));
        assertFalse(LoadBalancerHealthChecker.bodyMatches("^((?!false).|\\s)*$", "healthy: false"));
        assertFalse(LoadBalancerHealthChecker.bodyMatches("(", "anything"));
    }

    @Test
    void metadataAddressesAreRefused() {
        assertThrows(IOException.class, () -> LoadBalancerBackendAddress.checked("169.254.169.254"));
        assertThrows(IOException.class, () -> LoadBalancerBackendAddress.checked("0.0.0.0"));
        assertDoesNotThrow(() -> LoadBalancerBackendAddress.checked("127.0.0.1"));
    }
}
