package io.floci.oci.services.loadbalancer;

import io.floci.oci.services.loadbalancer.LoadBalancerRedirect.Incoming;
import io.floci.oci.services.loadbalancer.model.StoredListener;
import io.floci.oci.services.loadbalancer.model.StoredLoadBalancer;
import io.vertx.core.MultiMap;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * What the rule sets of a listener do to its traffic, in the order of its {@code ruleSetNames} and of the rules in
 * each. Equal when the rules are, so a change of them can be told from any other change of the load balancer.
 *
 * @param items the rules, in the wire shape {@link LoadBalancerRuleSets} gives them
 */
record LoadBalancerListenerRules(List<Map<String, Object>> items) {

    /** HttpHeaderRule.areInvalidCharactersAllowed: "English letters, digits, hyphens and underscores". */
    private static final Pattern VALID_HEADER_NAME = Pattern.compile("[A-Za-z0-9_-]+");
    /** The headers that frame a message. A rule that names one changes nothing. */
    private static final Set<String> FRAMING = framing();

    /** An answer the load balancer gives itself, instead of a backend. */
    record Answer(int status, String header, String value) {
    }

    static LoadBalancerListenerRules of(StoredLoadBalancer lb, StoredListener listener) {
        return new LoadBalancerListenerRules(LoadBalancerRuleSets.rulesOf(lb, listener));
    }

    private static Set<String> framing() {
        Set<String> names = new HashSet<>(LoadBalancerDataPlane.HOP_BY_HOP_HEADERS);
        names.add("content-length");
        return Set.copyOf(names);
    }

    private Stream<Map<String, Object>> rules(String action) {
        return items.stream().filter(rule -> action.equals(rule.get("action")));
    }

    /**
     * The answer to a request no backend gets: 403 when there are access control rules and none matches the client
     * (the code is inferred), the status of the method rule, or a redirect.
     */
    Optional<Answer> answer(String clientIp, String method, Incoming incoming) {
        List<Map<String, Object>> allowed = rules(LoadBalancerRuleSets.ALLOW).toList();
        if (!allowed.isEmpty() && allowed.stream().noneMatch(rule -> isFrom(rule, clientIp))) {
            return Optional.of(new Answer(403, null, null));
        }
        Optional<Answer> refused = rules(LoadBalancerRuleSets.METHODS)
                .filter(rule -> !((List<?>) rule.get("allowedMethods")).contains(method))
                .findFirst().map(LoadBalancerListenerRules::methodNotAllowed);
        return refused.isPresent() ? refused
                : redirect(incoming.path()).map(rule -> new Answer(rule.get("responseCode") == null
                        ? LoadBalancerRuleSets.DEFAULT_REDIRECT_STATUS : number(rule.get("responseCode")), "Location",
                        LoadBalancerRedirect.location(map(rule.get("redirectUri")), incoming)));
    }

    private static boolean isFrom(Map<String, Object> allow, String clientIp) {
        String block = (String) map(((List<?>) allow.get("conditions")).getFirst()).get("attributeValue");
        return LoadBalancerCidr.parse(block).filter(cidr -> cidr.contains(clientIp)).isPresent();
    }

    /** Only a 405 lists the allowed methods (oci-go-sdk control_access_using_http_methods_rule.go). */
    private static Answer methodNotAllowed(Map<String, Object> rule) {
        int status = number(rule.get("statusCode"));
        return status != LoadBalancerRuleSets.DEFAULT_METHOD_STATUS ? new Answer(status, null, null)
                : new Answer(status, "Allow", String.join(", ", ((List<?>) rule.get("allowedMethods")).stream()
                        .map(String::valueOf).toList()));
    }

    /** An exact match first, then the longest FORCE_LONGEST_PREFIX_MATCH, then the first other match (inferred). */
    private Optional<Map<String, Object>> redirect(String path) {
        Map<String, Object> longest = null;
        Map<String, Object> first = null;
        for (Map<String, Object> rule : rules(LoadBalancerRuleSets.REDIRECT).toList()) {
            Map<String, Object> condition = LoadBalancerRuleSets.pathCondition(rule);
            String expected = (String) condition.get("attributeValue");
            switch ((String) condition.get("operator")) {
                case LoadBalancerRuleSets.EXACT_MATCH -> {
                    if (path.equals(expected)) {
                        return Optional.of(rule);
                    }
                }
                case LoadBalancerRuleSets.LONGEST_PREFIX_MATCH -> {
                    if (path.startsWith(expected) && (longest == null || expected.length()
                            > ((String) LoadBalancerRuleSets.pathCondition(longest).get("attributeValue")).length())) {
                        longest = rule;
                    }
                }
                case LoadBalancerRuleSets.PREFIX_MATCH ->
                        first = first == null && path.startsWith(expected) ? rule : first;
                default -> first = first == null && path.endsWith(expected) ? rule : first;
            }
        }
        return Optional.ofNullable(longest != null ? longest : first);
    }

    /** Changes the client's headers. Those the load balancer sets itself come after and are not changed. */
    void applyToRequest(MultiMap headers) {
        if (rules(LoadBalancerRuleSets.HTTP_HEADER)
                .anyMatch(rule -> Boolean.FALSE.equals(rule.get("areInvalidCharactersAllowed")))) {
            for (String name : List.copyOf(headers.names())) {
                if (!VALID_HEADER_NAME.matcher(name).matches()) {
                    headers.remove(name);
                }
            }
        }
        apply(headers, LoadBalancerRuleSets.ADD_REQUEST_HEADER, LoadBalancerRuleSets.EXTEND_REQUEST_HEADER,
                LoadBalancerRuleSets.REMOVE_REQUEST_HEADER);
    }

    void applyToResponse(MultiMap headers) {
        apply(headers, LoadBalancerRuleSets.ADD_RESPONSE_HEADER, LoadBalancerRuleSets.EXTEND_RESPONSE_HEADER,
                LoadBalancerRuleSets.REMOVE_RESPONSE_HEADER);
    }

    private void apply(MultiMap headers, String add, String extend, String remove) {
        for (Map<String, Object> rule : items) {
            String action = (String) rule.get("action");
            String header = (String) rule.get("header");
            if (header == null || FRAMING.contains(canonical(header))) {
                continue;
            }
            if (action.equals(add)) {
                sameName(headers, header).forEach(headers::remove);
                headers.set(header, (String) rule.get("value"));
            } else if (action.equals(remove)) {
                sameName(headers, header).forEach(headers::remove);
            } else if (action.equals(extend)) {
                extend(headers, rule, sameName(headers, header));
            }
        }
    }

    /** "The system does not support this rule for headers with multiple values": those are left as they are. */
    private static void extend(MultiMap headers, Map<String, Object> rule, List<String> names) {
        if (names.isEmpty() || headers.getAll(names.getFirst()).size() != 1) {
            return;
        }
        headers.set(names.getFirst(), text(rule, "prefix") + headers.get(names.getFirst()) + text(rule, "suffix"));
    }

    private static String text(Map<String, Object> rule, String field) {
        return rule.get(field) == null ? "" : (String) rule.get(field);
    }

    /** "It treats example_header_name and example-header-name as identical." */
    private static List<String> sameName(MultiMap headers, String header) {
        List<String> names = new ArrayList<>();
        for (String name : headers.names()) {
            if (canonical(name).equals(canonical(header))) {
                names.add(name);
            }
        }
        return names;
    }

    private static String canonical(String header) {
        return header.toLowerCase(Locale.ROOT).replace('_', '-');
    }

    /** How many connections {@code clientIp} may have open at a time; the first matching block decides. */
    Optional<Integer> maxConnections(String clientIp) {
        return rules(LoadBalancerRuleSets.MAX_CONNECTIONS).findFirst().flatMap(rule -> {
            for (Object item : (List<?>) rule.get("ipMaxConnections")) {
                Map<String, Object> override = map(item);
                for (Object block : (List<?>) override.get("ipAddresses")) {
                    if (LoadBalancerCidr.parse((String) block).filter(cidr -> cidr.contains(clientIp)).isPresent()) {
                        return Optional.of(number(override.get("maxConnections")));
                    }
                }
            }
            return Optional.ofNullable(rule.get("defaultMaxConnections")).map(LoadBalancerListenerRules::number);
        });
    }

    /** The size in KB of a buffer for the request headers, when a rule sets one. */
    Optional<Integer> headerBufferSize() {
        return rules(LoadBalancerRuleSets.HTTP_HEADER).map(rule -> rule.get("httpLargeHeaderSizeInKB"))
                .filter(size -> size != null).findFirst().map(LoadBalancerListenerRules::number);
    }

    private static int number(Object value) {
        return ((Number) value).intValue();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return (Map<String, Object>) value;
    }
}
