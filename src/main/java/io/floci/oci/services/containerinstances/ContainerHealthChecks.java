package io.floci.oci.services.containerinstances;

import io.floci.oci.services.containerinstances.model.StoredContainer.HealthState;

import java.time.Instant;
import java.util.Map;

/**
 * Evaluates the HTTP and TCP health checks of a container (ContainerHealthCheck,
 * oci-go-sdk/containerinstances/container_health_check.go). The SDK documents what each setting
 * means and that {@code failureAction} defaults to KILL; it documents no defaults for the timings,
 * so these follow Kubernetes probes (inferred): no initial delay, every 10 seconds, a 1 second
 * timeout, 1 success and 3 failures.
 */
final class ContainerHealthChecks {

    static final int DEFAULT_INITIAL_DELAY = 0;
    static final int DEFAULT_INTERVAL = 10;
    static final int DEFAULT_TIMEOUT = 1;
    static final int DEFAULT_SUCCESS_THRESHOLD = 1;
    static final int DEFAULT_FAILURE_THRESHOLD = 3;

    /** The timings and failure action of one check, defaults applied. */
    record Settings(String name, int initialDelaySeconds, int intervalSeconds, int timeoutSeconds,
                    int successThreshold, int failureThreshold, boolean kill) {

        static Settings of(Map<String, Object> check, int index) {
            return new Settings(
                    check.get("name") instanceof String name ? name : String.valueOf(check.get("healthCheckType"))
                            + " health check " + (index + 1),
                    number(check, "initialDelayInSeconds", DEFAULT_INITIAL_DELAY),
                    number(check, "intervalInSeconds", DEFAULT_INTERVAL),
                    number(check, "timeoutInSeconds", DEFAULT_TIMEOUT),
                    number(check, "successThreshold", DEFAULT_SUCCESS_THRESHOLD),
                    number(check, "failureThreshold", DEFAULT_FAILURE_THRESHOLD),
                    !"NONE".equals(check.get("failureAction")));
        }

        private static int number(Map<String, Object> check, String key, int fallback) {
            return check.get(key) instanceof Number value ? value.intValue() : fallback;
        }
    }

    /** The outcome of one run of a check. */
    record Result(boolean healthy, String details) {
    }

    private ContainerHealthChecks() {
    }

    /**
     * Whether the check is due: the container has been running for its initial delay, and its
     * interval has passed since the last run.
     */
    static boolean due(HealthState state, Settings settings, Instant startedAt, Instant now) {
        if (startedAt != null && now.isBefore(startedAt.plusSeconds(settings.initialDelaySeconds()))) {
            return false;
        }
        return state.getLastRun() == null
                || !now.isBefore(Instant.parse(state.getLastRun()).plusSeconds(settings.intervalSeconds()));
    }

    /**
     * Records one run. A success clears the failures; the check is HEALTHY at its first success, or
     * after {@code successThreshold} consecutive successes once it was UNHEALTHY ("the check
     * succeeded again after it was in failure state", as the SDK puts it). A failure clears the
     * successes, and {@code failureThreshold} consecutive failures make it UNHEALTHY.
     *
     * @return true while the check is at or past its failure threshold, so a failure action that
     *         Docker refused is tried again at the next failing run until it succeeds (the
     *         container's restart clears the streak)
     */
    static boolean record(HealthState state, Settings settings, Result result, Instant now) {
        state.setLastRun(now.toString());
        if (result.healthy()) {
            state.setSuccesses(state.getSuccesses() + 1);
            state.setFailures(0);
            boolean recovered = !"UNHEALTHY".equals(state.getStatus())
                    || state.getSuccesses() >= settings.successThreshold();
            if (recovered) {
                state.setStatus("HEALTHY");
                state.setStatusDetails(null);
            }
            return false;
        }
        state.setFailures(state.getFailures() + 1);
        state.setSuccesses(0);
        if (state.getFailures() >= settings.failureThreshold()) {
            state.setStatus("UNHEALTHY");
            state.setStatusDetails(result.details());
        }
        return state.getFailures() >= settings.failureThreshold();
    }

    /**
     * After the container restarts: the streaks and the last run are cleared, so the initial delay
     * and both thresholds apply again, and the status stays until a run changes it.
     */
    static void restarted(HealthState state) {
        state.setSuccesses(0);
        state.setFailures(0);
        state.setLastRun(null);
    }
}
