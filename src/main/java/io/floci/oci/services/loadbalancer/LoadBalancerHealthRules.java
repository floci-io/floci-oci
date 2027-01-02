package io.floci.oci.services.loadbalancer;

import java.util.Collection;

/**
 * How backend health rolls up to a backend set and a load balancer, as the status comments of
 * oci-go-sdk loadbalancer/backend_set_health.go and load_balancer_health.go define it. floci-oci
 * runs one load balancer node, not a primary and a standby, so a backend is OK or CRITICAL from
 * its own checks alone.
 */
public final class LoadBalancerHealthRules {

    public static final String OK = "OK";
    public static final String WARNING = "WARNING";
    public static final String CRITICAL = "CRITICAL";
    public static final String UNKNOWN = "UNKNOWN";

    private LoadBalancerHealthRules() {
    }

    /**
     * UNKNOWN without a listener or when more than half the backends are UNKNOWN; OK when every
     * backend is; WARNING when at least half are; CRITICAL otherwise. A set with no backends is
     * UNKNOWN (inferred: nothing reports for it).
     */
    public static String backendSetStatus(Collection<String> backendStatuses, boolean hasListener) {
        int total = backendStatuses.size();
        if (!hasListener || total == 0) {
            return UNKNOWN;
        }
        long ok = backendStatuses.stream().filter(OK::equals).count();
        long unknown = backendStatuses.stream().filter(UNKNOWN::equals).count();
        if (unknown * 2 > total) {
            return UNKNOWN;
        }
        if (ok == total) {
            return OK;
        }
        return ok * 2 >= total ? WARNING : CRITICAL;
    }

    /**
     * UNKNOWN unless ACTIVE with backend sets; CRITICAL when any set is; WARNING when any set is;
     * UNKNOWN when more than half are; OK when all are. A mix of OK and at most half UNKNOWN is
     * WARNING (inferred: the SDK leaves that case open).
     */
    public static String loadBalancerStatus(Collection<String> setStatuses, boolean active) {
        int total = setStatuses.size();
        if (!active || total == 0) {
            return UNKNOWN;
        }
        if (setStatuses.contains(CRITICAL)) {
            return CRITICAL;
        }
        if (setStatuses.contains(WARNING)) {
            return WARNING;
        }
        long unknown = setStatuses.stream().filter(UNKNOWN::equals).count();
        if (unknown * 2 > total) {
            return UNKNOWN;
        }
        return unknown == 0 ? OK : WARNING;
    }
}
