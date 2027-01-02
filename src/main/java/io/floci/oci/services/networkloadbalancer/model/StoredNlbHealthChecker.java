package io.floci.oci.services.networkloadbalancer.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A backend set's health checker (HealthChecker in oci-go-sdk/networkloadbalancer). {@code port} is 0 for the
 * backend's own port; {@code requestData} and {@code responseData} stay base64, as sent.
 */
@RegisterForReflection
public record StoredNlbHealthChecker(String protocol, int port, int retries, int timeoutInMillis,
                                     int intervalInMillis, String urlPath, String responseBodyRegex,
                                     Integer returnCode, String requestData, String responseData, Dns dns) {

    /** What a DNS check asks (DnsHealthCheckerDetails). */
    @RegisterForReflection
    public record Dns(String domainName, String transportProtocol, String queryClass, String queryType,
                      List<String> rcodes) {
    }

    public Map<String, Object> toWire() {
        Map<String, Object> wire = new LinkedHashMap<>();
        wire.put("protocol", protocol);
        wire.put("port", port);
        wire.put("retries", retries);
        wire.put("timeoutInMillis", timeoutInMillis);
        wire.put("intervalInMillis", intervalInMillis);
        putIfSet(wire, "urlPath", urlPath);
        putIfSet(wire, "responseBodyRegex", responseBodyRegex);
        putIfSet(wire, "returnCode", returnCode);
        putIfSet(wire, "requestData", requestData);
        putIfSet(wire, "responseData", responseData);
        if (dns != null) {
            Map<String, Object> query = new LinkedHashMap<>();
            query.put("domainName", dns.domainName());
            query.put("transportProtocol", dns.transportProtocol());
            query.put("queryClass", dns.queryClass());
            query.put("queryType", dns.queryType());
            query.put("rcodes", dns.rcodes());
            wire.put("dns", query);
        }
        return wire;
    }

    private static void putIfSet(Map<String, Object> wire, String field, Object value) {
        if (value != null) {
            wire.put(field, value);
        }
    }
}
