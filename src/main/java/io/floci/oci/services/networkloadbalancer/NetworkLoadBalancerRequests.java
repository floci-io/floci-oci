package io.floci.oci.services.networkloadbalancer;

import io.floci.oci.core.common.OciException;
import io.floci.oci.services.networkloadbalancer.model.StoredNetworkLoadBalancer;
import io.floci.oci.services.networkloadbalancer.model.StoredNlbBackend;
import io.floci.oci.services.networkloadbalancer.model.StoredNlbBackendSet;
import io.floci.oci.services.networkloadbalancer.model.StoredNlbHealthChecker;
import io.floci.oci.services.networkloadbalancer.model.StoredNlbListener;

import java.math.BigDecimal;
import java.util.Base64;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Reads the request models of oci-go-sdk/networkloadbalancer and checks what the models and the Network Load
 * Balancer documentation say about them. An update names only what it changes, so it is read over the current
 * value. Where an update from Terraform sends 0 or an empty text for a field nobody set, that reads as unset.
 */
final class NetworkLoadBalancerRequests {

    static final List<String> POLICIES = List.of("TWO_TUPLE", "THREE_TUPLE", "FIVE_TUPLE");
    static final List<String> LISTENER_PROTOCOLS = List.of("ANY", "TCP", "UDP", "TCP_AND_UDP", "L3IP");
    private static final List<String> HEALTH_PROTOCOLS = List.of("HTTP", "HTTPS", "TCP", "UDP", "DNS");
    private static final List<String> IP_VERSIONS = List.of("IPV4", "IPV6");

    static final int DEFAULT_TCP_IDLE_SECONDS = 360;
    static final int DEFAULT_UDP_IDLE_SECONDS = 120;
    private static final int DEFAULT_L3IP_IDLE_SECONDS = 120;
    private static final int DEFAULT_RETRIES = 3;
    private static final int DEFAULT_TIMEOUT_MILLIS = 3000;
    private static final int DEFAULT_INTERVAL_MILLIS = 10000;
    private static final int MAX_WEIGHT = 100;
    private static final int MAX_HEALTH_DATA_BYTES = 1024;

    private static final int MAX_LISTENERS = 50;
    private static final int MAX_BACKEND_SETS = 50;
    private static final int MAX_BACKENDS_PER_SET = 512;
    private static final int MAX_BACKENDS = 1024;
    private static final int MAX_ACTIVE_STANDBY_BACKENDS = 2;

    private static final Pattern BACKEND_SET_NAME = Pattern.compile("[A-Za-z0-9_-]+");

    private NetworkLoadBalancerRequests() {
    }

    /** A new backend set, or {@code current} with what {@code details} changes. */
    static StoredNlbBackendSet backendSet(String name, Map<String, Object> details, StoredNlbBackendSet current) {
        if (current == null && !BACKEND_SET_NAME.matcher(name).matches()) {
            throw OciException.invalidParameter("Invalid backend set name " + name
                    + ": only letters, digits, dashes and underscores are allowed");
        }
        String policy = choice(details, "policy", POLICIES, current == null ? null : current.policy());
        Map<String, Object> checker = map(details, "healthChecker");
        if (checker == null && current == null) {
            throw OciException.missingParameter("Missing required parameter: healthChecker");
        }
        return new StoredNlbBackendSet(name, policy != null ? policy : "FIVE_TUPLE",
                checker == null ? current.healthChecker()
                        : healthChecker(checker, current == null ? null : current.healthChecker()),
                flag(details, "isPreserveSource", current == null || current.preserveSource()),
                flag(details, "isFailOpen", current != null && current.failOpen()),
                flag(details, "isInstantFailoverEnabled", current != null && current.instantFailover()),
                flag(details, "isInstantFailoverTcpResetEnabled",
                        current == null || current.instantFailoverTcpReset()),
                flag(details, "areOperationallyActiveBackendsPreferred",
                        current != null && current.activeBackendPreferred()),
                choice(details, "ipVersion", IP_VERSIONS, current == null ? "IPV4" : current.ipVersion()),
                details.get("backends") == null && current != null ? current.backends() : backends(details, name));
    }

    private static Map<String, StoredNlbBackend> backends(Map<String, Object> details, String backendSetName) {
        Map<String, StoredNlbBackend> backends = new LinkedHashMap<>();
        Object value = details.get("backends");
        if (value == null) {
            return backends;
        }
        if (!(value instanceof Collection<?> items)) {
            throw OciException.invalidParameter("backends must be a list");
        }
        for (Object item : items) {
            StoredNlbBackend backend = backend(asMap(item, "backends"), null);
            if (backends.putIfAbsent(backend.name(), backend) != null) {
                throw OciException.conflict("Backend " + backend.name() + " is listed twice in backend set "
                        + backendSetName);
            }
        }
        return backends;
    }

    /** A new backend, or {@code current} with what an update can change: its weight and its three flags. */
    static StoredNlbBackend backend(Map<String, Object> details, StoredNlbBackend current) {
        String ipAddress = current != null ? current.ipAddress() : string(details, "ipAddress");
        String targetId = current != null ? current.targetId() : string(details, "targetId");
        if (ipAddress == null && targetId == null) {
            throw OciException.missingParameter("A backend needs an ipAddress or a targetId");
        }
        int port = current != null ? current.port() : requirePort(details);
        String name = current != null ? current.name() : string(details, "name");
        int weight = positive(details, "weight", current == null ? 1 : current.weight());
        if (weight > MAX_WEIGHT) {
            throw OciException.invalidParameter("weight must be between 1 and " + MAX_WEIGHT);
        }
        return new StoredNlbBackend(name != null ? name : (targetId != null ? targetId : ipAddress) + ":" + port,
                ipAddress, targetId, port, weight,
                flag(details, "isDrain", current != null && current.drain()),
                flag(details, "isBackup", current != null && current.backup()),
                flag(details, "isOffline", current != null && current.offline()));
    }

    /** A new health checker, or {@code current} with what {@code details} changes while the protocol stays. */
    static StoredNlbHealthChecker healthChecker(Map<String, Object> details, StoredNlbHealthChecker current) {
        String protocol = choice(details, "protocol", HEALTH_PROTOCOLS, current == null ? null : current.protocol());
        if (protocol == null) {
            throw OciException.missingParameter("Missing required parameter: healthChecker.protocol");
        }
        StoredNlbHealthChecker same = current != null && current.protocol().equals(protocol) ? current : null;
        boolean http = protocol.startsWith("HTTP");
        Integer port = integer(details, "port");
        if (port != null) {
            checkPort(port);
        }
        String urlPath = string(details, "urlPath");
        String regex = string(details, "responseBodyRegex");
        int returnCode = positive(details, "returnCode", same != null && same.returnCode() != null
                ? same.returnCode() : http ? 200 : 0);
        String requestData = healthData(details, "requestData", same == null ? null : same.requestData());
        String responseData = healthData(details, "responseData", same == null ? null : same.responseData());
        if ("UDP".equals(protocol) && (requestData == null || responseData == null)) {
            throw OciException.missingParameter("A UDP health checker needs requestData and responseData");
        }
        return new StoredNlbHealthChecker(protocol,
                port != null ? port : current != null ? current.port() : 0,
                positive(details, "retries", current != null ? current.retries() : DEFAULT_RETRIES),
                positive(details, "timeoutInMillis", current != null ? current.timeoutInMillis()
                        : DEFAULT_TIMEOUT_MILLIS),
                positive(details, "intervalInMillis", current != null ? current.intervalInMillis()
                        : DEFAULT_INTERVAL_MILLIS),
                urlPath != null ? urlPath : same != null ? same.urlPath() : http ? "/" : null,
                regex != null ? regex : same != null ? same.responseBodyRegex() : null,
                returnCode == 0 ? null : returnCode,
                requestData, responseData,
                "DNS".equals(protocol) ? dns(map(details, "dns"), same == null ? null : same.dns()) : null);
    }

    private static StoredNlbHealthChecker.Dns dns(Map<String, Object> details, StoredNlbHealthChecker.Dns current) {
        if (details == null && current != null) {
            return current;
        }
        String named = details == null ? null : string(details, "domainName");
        String domainName = named == null && current != null ? current.domainName() : named;
        if (domainName == null) {
            throw OciException.missingParameter("A DNS health checker needs dns.domainName");
        }
        for (String label : domainName.split("\\.")) {
            if (label.isEmpty() || label.length() > 63 || domainName.length() > 253
                    || !label.chars().allMatch(c -> c > ' ' && c < 127)) {
                throw OciException.invalidParameter("Invalid dns.domainName: " + domainName);
            }
        }
        List<String> rcodes = current == null ? List.of("NOERROR") : current.rcodes();
        if (details.get("rcodes") instanceof Collection<?> sent && !sent.isEmpty()) {
            rcodes = sent.stream().map(String::valueOf).toList();
            for (String rcode : rcodes) {
                requireChoice(rcode, NetworkLoadBalancerProbe.DNS_RCODES.keySet(), "dns.rcodes");
            }
        }
        return new StoredNlbHealthChecker.Dns(domainName,
                choice(details, "transportProtocol", List.of("UDP", "TCP"),
                        current == null ? "UDP" : current.transportProtocol()),
                choice(details, "queryClass", NetworkLoadBalancerProbe.DNS_CLASSES.keySet(),
                        current == null ? "IN" : current.queryClass()),
                choice(details, "queryType", NetworkLoadBalancerProbe.DNS_TYPES.keySet(),
                        current == null ? "A" : current.queryType()), rcodes);
    }

    private static String healthData(Map<String, Object> details, String field, String fallback) {
        String value = string(details, field);
        if (value == null) {
            return fallback;
        }
        int length;
        try {
            length = Base64.getDecoder().decode(value).length;
        } catch (IllegalArgumentException e) {
            throw OciException.invalidParameter(field + " must be base64 encoded");
        }
        if (length > MAX_HEALTH_DATA_BYTES) {
            throw OciException.invalidParameter(field + " must be at most " + MAX_HEALTH_DATA_BYTES
                    + " bytes before it is encoded");
        }
        return value;
    }

    /** A new listener, or {@code current} with what {@code details} changes. */
    static StoredNlbListener listener(String name, Map<String, Object> details, StoredNlbListener current) {
        String backendSetName = string(details, "defaultBackendSetName");
        String protocol = choice(details, "protocol", LISTENER_PROTOCOLS, current == null ? null : current.protocol());
        if (current == null && (backendSetName == null || protocol == null)) {
            throw OciException.missingParameter("Missing required parameter: "
                    + (backendSetName == null ? "defaultBackendSetName" : "protocol"));
        }
        int port = current != null && details.get("port") == null ? current.port() : requirePort(details);
        boolean l3Ip = "L3IP".equals(protocol);
        return new StoredNlbListener(name,
                backendSetName != null ? backendSetName : current.defaultBackendSetName(), port, protocol,
                choice(details, "ipVersion", IP_VERSIONS, current == null ? "IPV4" : current.ipVersion()),
                flag(details, "isPpv2Enabled", current != null && current.ppv2()),
                idleTimeout(details, "tcpIdleTimeout", !"UDP".equals(protocol),
                        current == null ? null : current.tcpIdleTimeout(), DEFAULT_TCP_IDLE_SECONDS),
                idleTimeout(details, "udpIdleTimeout", !"TCP".equals(protocol),
                        current == null ? null : current.udpIdleTimeout(), DEFAULT_UDP_IDLE_SECONDS),
                idleTimeout(details, "l3IpIdleTimeout", l3Ip,
                        current == null ? null : current.l3IpIdleTimeout(), DEFAULT_L3IP_IDLE_SECONDS),
                current == null ? null : current.hostPort());
    }

    /** A timeout the listener's protocol does not use is only kept when this request names it. */
    private static Integer idleTimeout(Map<String, Object> details, String field, boolean used, Integer current,
                                       int fallback) {
        int seconds = positive(details, field, !used ? 0 : current != null ? current : fallback);
        return seconds == 0 ? null : seconds;
    }

    static void requireConsistent(StoredNetworkLoadBalancer nlb) {
        requireWithinLimits(nlb);
        if (nlb.isPreserveSourceDestination() && !nlb.isPrivate()) {
            throw OciException.invalidParameter("isPreserveSourceDestination needs a private network load balancer");
        }
        if (nlb.isSymmetricHashEnabled() && !nlb.isPreserveSourceDestination()) {
            throw OciException.invalidParameter("isSymmetricHashEnabled needs isPreserveSourceDestination");
        }
        nlb.getBackendSets().values().forEach(set -> requireConsistent(nlb, set));
        List<StoredNlbListener> listeners = List.copyOf(nlb.getListeners().values());
        for (int i = 0; i < listeners.size(); i++) {
            requireConsistent(nlb, listeners.get(i));
            for (StoredNlbListener other : listeners.subList(0, i)) {
                requireApart(other, listeners.get(i));
            }
        }
    }

    private static void requireWithinLimits(StoredNetworkLoadBalancer nlb) {
        int backends = 0;
        for (StoredNlbBackendSet set : nlb.getBackendSets().values()) {
            requireAtMost(MAX_BACKENDS_PER_SET, set.backends().size(), "backends in backend set " + set.name());
            backends += set.backends().size();
        }
        requireAtMost(MAX_BACKENDS, backends, "backends");
        requireAtMost(MAX_BACKEND_SETS, nlb.getBackendSets().size(), "backend sets");
        requireAtMost(MAX_LISTENERS, nlb.getListeners().size(), "listeners");
    }

    private static void requireAtMost(int limit, int count, String what) {
        if (count > limit) {
            throw OciException.limitExceeded("A network load balancer can have at most " + limit + " " + what);
        }
    }

    private static void requireConsistent(StoredNetworkLoadBalancer nlb, StoredNlbBackendSet set) {
        if (nlb.isPreserveSourceDestination() && !set.preserveSource()) {
            throw OciException.invalidParameter("Backend set " + set.name() + ": isPreserveSource cannot be false "
                    + "when the network load balancer has isPreserveSourceDestination");
        }
        int backups = 0;
        for (StoredNlbBackend backend : set.backends().values()) {
            if (nlb.isPreserveSourceDestination() && backend.targetId() == null) {
                throw OciException.invalidParameter("Backend " + backend.name() + " needs a targetId when the network "
                        + "load balancer has isPreserveSourceDestination");
            }
            if (backend.port() == 0 && set.healthChecker().port() == 0) {
                throw OciException.invalidParameter("Backend set " + set.name() + ": the health checker needs a port "
                        + "when a backend's port is 0");
            }
            backups += backend.backup() ? 1 : 0;
        }
        if (set.activeBackendPreferred() && (set.backends().size() > MAX_ACTIVE_STANDBY_BACKENDS || backups > 1)) {
            throw OciException.invalidParameter("Backend set " + set.name() + ": with "
                    + "areOperationallyActiveBackendsPreferred it can have at most two backends, one of them a backup");
        }
    }

    private static void requireConsistent(StoredNetworkLoadBalancer nlb, StoredNlbListener listener) {
        StoredNlbBackendSet set = nlb.getBackendSets().get(listener.defaultBackendSetName());
        if (set == null) {
            throw OciException.invalidParameter("Listener " + listener.name() + ": backend set "
                    + listener.defaultBackendSetName() + " does not exist in this network load balancer");
        }
        if (!set.ipVersion().equals(listener.ipVersion())) {
            throw OciException.invalidParameter("Listener " + listener.name() + " and backend set " + set.name()
                    + " must have the same ipVersion");
        }
        if (listener.ppv2() && nlb.isPreserveSourceDestination()) {
            throw OciException.invalidParameter("Listener " + listener.name() + ": isPpv2Enabled cannot be used with "
                    + "isPreserveSourceDestination");
        }
        if ("L3IP".equals(listener.protocol())) {
            boolean anyPort = listener.port() == 0
                    && set.backends().values().stream().allMatch(backend -> backend.port() == 0);
            if (!anyPort || "FIVE_TUPLE".equals(set.policy()) || !set.preserveSource()) {
                throw OciException.invalidParameter("Listener " + listener.name() + ": an L3IP listener needs port 0 on "
                        + "it and on its backends, and a backend set with isPreserveSource and a TWO_TUPLE or "
                        + "THREE_TUPLE policy");
            }
        }
    }

    private static void requireApart(StoredNlbListener first, StoredNlbListener second) {
        boolean overlap = first.takesTcp() && second.takesTcp() || first.takesUdp() && second.takesUdp();
        if (overlap && first.port() == second.port() && first.ipVersion().equals(second.ipVersion())) {
            throw OciException.conflict("Listeners " + first.name() + " and " + second.name() + " both use port "
                    + first.port());
        }
    }

    static String string(Map<String, Object> body, String key) {
        Object value = body.get(key);
        return value == null || value.toString().isBlank() ? null : value.toString();
    }

    static String requireString(Map<String, Object> body, String key) {
        String value = string(body, key);
        if (value == null) {
            throw OciException.missingParameter("Missing required parameter: " + key);
        }
        return value;
    }

    static String choice(Map<String, Object> body, String key, Collection<String> allowed, String fallback) {
        String value = string(body, key);
        if (value == null) {
            return fallback;
        }
        requireChoice(value, allowed, key);
        return value;
    }

    static void requireChoice(String value, Collection<String> allowed, String key) {
        if (value != null && !allowed.contains(value)) {
            throw OciException.invalidParameter("Invalid " + key + ": " + value + "; expected one of " + allowed);
        }
    }

    static boolean flag(Map<String, Object> body, String key, boolean fallback) {
        Object value = body.get(key);
        if (value == null) {
            return fallback;
        }
        if (value instanceof Boolean flag) {
            return flag;
        }
        throw OciException.invalidParameter("Invalid " + key + ": expected true or false");
    }

    private static int positive(Map<String, Object> body, String key, int fallback) {
        Integer value = integer(body, key);
        if (value == null || value == 0) {
            return fallback;
        }
        if (value < 0) {
            throw OciException.invalidParameter(key + " must be positive");
        }
        return value;
    }

    private static int requirePort(Map<String, Object> details) {
        Integer port = integer(details, "port");
        if (port == null) {
            throw OciException.missingParameter("Missing required parameter: port");
        }
        checkPort(port);
        return port;
    }

    private static void checkPort(int port) {
        if (port < 0 || port > 65535) {
            throw OciException.invalidParameter("port must be between 0 and 65535");
        }
    }

    private static Integer integer(Map<String, Object> body, String key) {
        Object value = body.get(key);
        if (value == null) {
            return null;
        }
        try {
            return new BigDecimal(((Number) value).toString()).intValueExact();
        } catch (ArithmeticException | ClassCastException e) {
            throw OciException.invalidParameter("Invalid " + key + ": expected a whole number");
        }
    }

    static Map<String, Object> map(Map<String, Object> body, String key) {
        Object value = body.get(key);
        return value == null ? null : asMap(value, key);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> asMap(Object value, String key) {
        if (value instanceof Map<?, ?> map) {
            return (Map<String, Object>) map;
        }
        throw OciException.invalidParameter("Invalid " + key + ": expected an object");
    }

    static Map<String, String> freeformTags(Map<String, Object> details) {
        Map<String, String> result = new LinkedHashMap<>();
        Map<String, Object> tags = map(details, "freeformTags");
        if (tags != null) {
            tags.forEach((key, value) -> result.put(key, value == null ? null : value.toString()));
        }
        return result;
    }

    static Map<String, Map<String, Object>> nestedTags(Map<String, Object> details, String field) {
        Map<String, Map<String, Object>> result = new LinkedHashMap<>();
        Map<String, Object> tags = map(details, field);
        if (tags != null) {
            tags.forEach((namespace, values) -> result.put(namespace,
                    new LinkedHashMap<>(asMap(values, field + "." + namespace))));
        }
        return result;
    }
}
