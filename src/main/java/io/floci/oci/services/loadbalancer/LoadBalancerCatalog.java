package io.floci.oci.services.loadbalancer;

import io.floci.oci.core.common.OciException;

import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The names ListShapes, ListPolicies and ListProtocols return, and the checks against them. The
 * shape names come from oci-go-sdk/loadbalancer (UpdateLoadBalancerShapeDetails names
 * {@code flexible} and the fixed 10Mbps, 100Mbps, 400Mbps and 8000Mbps shapes); the policy and
 * protocol lists are inferred from the examples and the Load Balancer documentation.
 */
final class LoadBalancerCatalog {

    static final String FLEXIBLE = "flexible";
    static final List<String> SHAPES = List.of("10Mbps-Micro", "10Mbps", "100Mbps", "400Mbps", "8000Mbps", FLEXIBLE);
    static final List<String> POLICIES = List.of("ROUND_ROBIN", "LEAST_CONNECTIONS", "IP_HASH");
    static final List<String> PROTOCOLS = List.of("HTTP", "HTTP2", "TCP", "GRPC");
    /** HealthCheckerDetails.protocol: "either HTTP or TCP". */
    static final Set<String> HEALTH_CHECK_PROTOCOLS = Set.of("HTTP", "TCP");
    /** ShapeDetails: the minimum is at least 10 and the maximum at most 8000 (8Gbps). */
    static final int MIN_BANDWIDTH_MBPS = 10;
    static final int MAX_BANDWIDTH_MBPS = 8000;

    private LoadBalancerCatalog() {
    }

    static boolean isFlexible(String shapeName) {
        return FLEXIBLE.equals(shapeName.toLowerCase(Locale.ROOT));
    }

    static void requireShape(String shapeName) {
        if (!isFlexible(shapeName) && !SHAPES.contains(shapeName)) {
            throw OciException.invalidParameter("Invalid shapeName: " + shapeName + "; expected one of " + SHAPES);
        }
    }

    static void requirePolicy(String policy) {
        if (!POLICIES.contains(policy)) {
            throw OciException.invalidParameter("Invalid policy: " + policy + "; expected one of " + POLICIES);
        }
    }

    static void requireProtocol(String protocol) {
        if (!PROTOCOLS.contains(protocol)) {
            throw OciException.invalidParameter("Invalid protocol: " + protocol + "; expected one of " + PROTOCOLS);
        }
    }

    static void requireHealthCheckProtocol(String protocol) {
        if (!HEALTH_CHECK_PROTOCOLS.contains(protocol)) {
            throw OciException.invalidParameter("Invalid healthChecker.protocol: " + protocol
                    + "; expected HTTP or TCP");
        }
    }
}
