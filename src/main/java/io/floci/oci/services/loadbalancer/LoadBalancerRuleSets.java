package io.floci.oci.services.loadbalancer;

import io.floci.oci.core.common.OciException;
import io.floci.oci.services.loadbalancer.model.StoredListener;
import io.floci.oci.services.loadbalancer.model.StoredLoadBalancer;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Rule sets, checked and put in their wire shape: the {@code Rule} types of oci-go-sdk/loadbalancer with their
 * documented defaults filled in. {@link LoadBalancerListenerRules} applies them.
 */
final class LoadBalancerRuleSets {

    static final String ADD_REQUEST_HEADER = "ADD_HTTP_REQUEST_HEADER";
    static final String EXTEND_REQUEST_HEADER = "EXTEND_HTTP_REQUEST_HEADER_VALUE";
    static final String REMOVE_REQUEST_HEADER = "REMOVE_HTTP_REQUEST_HEADER";
    static final String ADD_RESPONSE_HEADER = "ADD_HTTP_RESPONSE_HEADER";
    static final String EXTEND_RESPONSE_HEADER = "EXTEND_HTTP_RESPONSE_HEADER_VALUE";
    static final String REMOVE_RESPONSE_HEADER = "REMOVE_HTTP_RESPONSE_HEADER";
    static final String ALLOW = "ALLOW";
    static final String METHODS = "CONTROL_ACCESS_USING_HTTP_METHODS";
    static final String REDIRECT = "REDIRECT";
    static final String HTTP_HEADER = "HTTP_HEADER";
    static final String MAX_CONNECTIONS = "IP_BASED_MAX_CONNECTIONS";

    static final String EXACT_MATCH = "EXACT_MATCH";
    static final String LONGEST_PREFIX_MATCH = "FORCE_LONGEST_PREFIX_MATCH";
    static final String PREFIX_MATCH = "PREFIX_MATCH";
    static final String SUFFIX_MATCH = "SUFFIX_MATCH";

    static final int DEFAULT_METHOD_STATUS = 405;
    /** RedirectRule.responseCode: "The default value is `302` (Found)". */
    static final int DEFAULT_REDIRECT_STATUS = 302;
    /** "Up to 20 rules are allowed in a rule set. You can associate a maximum of 50 rules with a load balancer." */
    private static final int MAX_RULES_PER_SET = 20;
    private static final int MAX_RULES_PER_LOAD_BALANCER = 50;

    private static final Set<Integer> REDIRECT_STATUSES = new TreeSet<>(Set.of(301, 302, 303, 307, 308));
    private static final Set<Integer> HEADER_SIZES = new TreeSet<>(Set.of(8, 16, 32, 64));
    private static final List<String> MATCH_OPERATORS = List.of(EXACT_MATCH, LONGEST_PREFIX_MATCH, PREFIX_MATCH,
            SUFFIX_MATCH);
    /** The default HTTP methods of managingrulesets.htm. */
    private static final Set<String> HTTP_METHODS = Set.of("ACL", "BASELINE-CONTROL", "BIND", "CHECKIN", "CHECKOUT",
            "CONNECT", "COPY", "DELETE", "GET", "HEAD", "LABEL", "LINK", "LOCK", "MERGE", "MKACTIVITY", "MKCALENDAR",
            "MKCOL", "MKREDIRECTREF", "MKWORKSPACE", "MOVE", "OPTIONS", "ORDERPATCH", "PATCH", "POST", "PRI",
            "PROPFIND", "PROPPATCH", "PUT", "REBIND", "REPORT", "SEARCH", "TRACE", "UNBIND", "UNCHECKOUT", "UNLINK",
            "UNLOCK", "UPDATE", "UPDATEREDIRECTREF", "VERSION-CONTROL");
    /** An RFC 7230 token. */
    private static final Pattern HEADER_NAME = Pattern.compile("[!#$%&'*+.^_`|~0-9A-Za-z-]+");
    private static final Pattern HEADER_VALUE = Pattern.compile("[\\x20-\\x7E\\t]*");
    /** "value cannot contain `$`" and "patterns like `{variable_name}`". */
    private static final Pattern RESERVED_VALUE = Pattern.compile("\\$|\\{[^{}]*}");
    private static final Pattern URI_TEXT = Pattern.compile("[\\x21-\\x7E]*");

    private LoadBalancerRuleSets() {
    }

    /** The rules of CreateRuleSetDetails, UpdateRuleSetDetails or RuleSetDetails. */
    static List<Map<String, Object>> items(Map<String, Object> details, String prefix) {
        Object items = details.get("items");
        if (items == null) {
            throw OciException.missingParameter("Missing required parameter: " + prefix + "items");
        }
        List<Map<String, Object>> rules = new ArrayList<>();
        for (Object item : list(items, prefix + "items")) {
            rules.add(rule(LoadBalancerService.asMap(item, prefix + "items")));
        }
        if (rules.size() > MAX_RULES_PER_SET) {
            throw OciException.limitExceeded("A rule set can have up to " + MAX_RULES_PER_SET + " rules");
        }
        return rules;
    }

    /** The limits that span rule sets. Checked on every change of a rule set or listener. */
    static void requireFits(StoredLoadBalancer lb) {
        if (lb.getRuleSets().values().stream().mapToInt(List::size).sum() > MAX_RULES_PER_LOAD_BALANCER) {
            throw OciException.limitExceeded("A load balancer can have up to " + MAX_RULES_PER_LOAD_BALANCER
                    + " rules in its rule sets");
        }
        for (StoredListener listener : lb.getListeners().values()) {
            requireListenerFits(lb, listener);
        }
    }

    private static void requireListenerFits(StoredLoadBalancer lb, StoredListener listener) {
        Set<String> single = new HashSet<>();
        Set<Object> redirected = new HashSet<>();
        for (Map<String, Object> rule : rulesOf(lb, listener)) {
            String action = (String) rule.get("action");
            if ((METHODS.equals(action) || HTTP_HEADER.equals(action)) && !single.add(action)) {
                throw OciException.invalidParameter("Listener " + listener.getName() + " can have only one " + action
                        + " rule");
            }
            if (REDIRECT.equals(action) && !redirected.add(pathCondition(rule).get("attributeValue"))) {
                throw OciException.invalidParameter("Listener " + listener.getName() + " can have only one REDIRECT "
                        + "rule for the path " + pathCondition(rule).get("attributeValue"));
            }
        }
    }

    /** The rules of a listener, in the order of its rule sets. */
    static List<Map<String, Object>> rulesOf(StoredLoadBalancer lb, StoredListener listener) {
        return listener.getRuleSetNames().stream().flatMap(name -> lb.getRuleSets().get(name).stream()).toList();
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> pathCondition(Map<String, Object> redirect) {
        return ((List<Map<String, Object>>) redirect.get("conditions")).getFirst();
    }

    private static Map<String, Object> rule(Map<String, Object> details) {
        String action = LoadBalancerService.requireString(details, "action");
        Map<String, Object> rule = new LinkedHashMap<>();
        rule.put("action", action);
        switch (action) {
            case ADD_REQUEST_HEADER, ADD_RESPONSE_HEADER -> {
                rule.put("header", headerName(details));
                rule.put("value", headerValue(details, "value", true));
            }
            case EXTEND_REQUEST_HEADER, EXTEND_RESPONSE_HEADER -> {
                rule.put("header", headerName(details));
                putIfSet(rule, "prefix", headerValue(details, "prefix", false));
                putIfSet(rule, "suffix", headerValue(details, "suffix", false));
                if (!rule.containsKey("prefix") && !rule.containsKey("suffix")) {
                    throw OciException.invalidParameter("A " + action + " rule needs a prefix, a suffix or both");
                }
            }
            case REMOVE_REQUEST_HEADER, REMOVE_RESPONSE_HEADER -> rule.put("header", headerName(details));
            case ALLOW -> allow(rule, details);
            case METHODS -> methods(rule, details);
            case REDIRECT -> redirect(rule, details);
            case HTTP_HEADER -> httpHeader(rule, details);
            case MAX_CONNECTIONS -> maxConnections(rule, details);
            default -> throw OciException.invalidParameter("Invalid action: " + action);
        }
        return rule;
    }

    private static void allow(Map<String, Object> rule, Map<String, Object> details) {
        Map<String, Object> condition = onlyCondition(details, ALLOW);
        String attribute = LoadBalancerService.requireString(condition, "attributeName");
        if (!"SOURCE_IP_ADDRESS".equals(attribute)) {
            throw OciException.invalidParameter("An ALLOW rule cannot have a " + attribute + " condition");
        }
        String cidr = LoadBalancerService.requireString(condition, "attributeValue");
        requireCidr(cidr, "attributeValue");
        rule.put("conditions", List.of(wire("attributeName", attribute, "attributeValue", cidr)));
        putIfSet(rule, "description", LoadBalancerService.string(details, "description"));
    }

    private static void methods(Map<String, Object> rule, Map<String, Object> details) {
        List<String> methods = new ArrayList<>();
        for (Object method : list(details.get("allowedMethods"), "allowedMethods")) {
            if (!(method instanceof String name) || !HTTP_METHODS.contains(name)) {
                throw OciException.invalidParameter("Invalid allowedMethods: " + method
                        + " is not a standard HTTP method");
            }
            methods.add(name);
        }
        if (methods.isEmpty()) {
            throw OciException.missingParameter("Missing required parameter: allowedMethods");
        }
        rule.put("allowedMethods", methods);
        Integer status = optionalNumber(details, "statusCode");
        if (status != null && (status < 200 || status > 599)) {
            throw OciException.invalidParameter("Invalid statusCode: " + status + " is not an HTTP status code");
        }
        rule.put("statusCode", status == null ? DEFAULT_METHOD_STATUS : status);
    }

    /**
     * A responseCode that is not set is not read back: the Terraform provider would plan a change for it at every
     * run, which it only avoids for the default statusCode of a method rule.
     */
    private static void redirect(Map<String, Object> rule, Map<String, Object> details) {
        Map<String, Object> condition = onlyCondition(details, REDIRECT);
        String attribute = LoadBalancerService.requireString(condition, "attributeName");
        if (!"PATH".equals(attribute)) {
            throw OciException.invalidParameter("A REDIRECT rule cannot have a " + attribute + " condition");
        }
        String path = LoadBalancerService.requireString(condition, "attributeValue");
        if (path.contains("?")) {
            throw OciException.invalidParameter("Invalid attributeValue: a path cannot include a query");
        }
        String operator = LoadBalancerService.requireString(condition, "operator");
        if (!MATCH_OPERATORS.contains(operator)) {
            throw OciException.invalidParameter("Invalid operator: " + operator + "; expected one of "
                    + MATCH_OPERATORS);
        }
        Map<String, Object> uri = LoadBalancerService.map(details, "redirectUri");
        if (uri == null) {
            throw OciException.missingParameter("Missing required parameter: redirectUri");
        }
        Integer responseCode = optionalNumber(details, "responseCode");
        if (responseCode != null && !REDIRECT_STATUSES.contains(responseCode)) {
            throw OciException.invalidParameter("Invalid responseCode: " + responseCode + "; expected one of "
                    + REDIRECT_STATUSES);
        }
        rule.put("conditions", List.of(wire("attributeName", attribute, "attributeValue", path, "operator", operator)));
        rule.put("redirectUri", redirectUri(uri));
        putIfSet(rule, "responseCode", responseCode);
    }

    /** An empty path or query leaves that part out, so it is kept apart from one that is not set. */
    private static Map<String, Object> redirectUri(Map<String, Object> details) {
        Map<String, Object> uri = new LinkedHashMap<>();
        String protocol = LoadBalancerService.string(details, "protocol");
        if (protocol != null && !List.of("HTTP", "HTTPS", "{protocol}").contains(protocol)) {
            throw OciException.invalidParameter("Invalid redirectUri.protocol: " + protocol
                    + "; expected HTTP, HTTPS or {protocol}");
        }
        putIfSet(uri, "protocol", protocol);
        putIfSet(uri, "host", template(LoadBalancerService.string(details, "host"), "host", false));
        Integer port = optionalNumber(details, "port");
        if (port != null) {
            LoadBalancerService.requirePort(port, "redirectUri.port");
            uri.put("port", port);
        }
        String path = template(text(details, "path"), "path", true);
        if (path != null && !path.isEmpty() && !path.startsWith("/") && !path.startsWith("{path}")) {
            throw OciException.invalidParameter("Invalid redirectUri.path: it must begin with / or {path}");
        }
        putIfSet(uri, "path", path);
        putIfSet(uri, "query", template(text(details, "query"), "query", true));
        return uri;
    }

    private static String template(String text, String field, boolean escapes) {
        if (text != null && (!URI_TEXT.matcher(text).matches() || !LoadBalancerRedirect.isTemplate(text, escapes))) {
            throw OciException.invalidParameter("Invalid redirectUri." + field + ": only printable characters and the "
                    + "tokens {protocol}, {host}, {port}, {path} and {query} are allowed");
        }
        return text;
    }

    private static void httpHeader(Map<String, Object> rule, Map<String, Object> details) {
        Boolean invalidAllowed = LoadBalancerService.bool(details, "areInvalidCharactersAllowed");
        Integer size = optionalNumber(details, "httpLargeHeaderSizeInKB");
        if (size != null && !HEADER_SIZES.contains(size)) {
            throw OciException.invalidParameter("Invalid httpLargeHeaderSizeInKB: " + size + "; expected one of "
                    + HEADER_SIZES);
        }
        putIfSet(rule, "areInvalidCharactersAllowed", invalidAllowed);
        putIfSet(rule, "httpLargeHeaderSizeInKB", size);
    }

    private static void maxConnections(Map<String, Object> rule, Map<String, Object> details) {
        Integer fallback = optionalNumber(details, "defaultMaxConnections");
        requirePositive(fallback, "defaultMaxConnections");
        List<Map<String, Object>> overrides = new ArrayList<>();
        for (Object item : list(details.get("ipMaxConnections"), "ipMaxConnections")) {
            Map<String, Object> override = LoadBalancerService.asMap(item, "ipMaxConnections");
            Integer max = LoadBalancerService.integer(override, "maxConnections");
            if (max == null) {
                throw OciException.missingParameter("Missing required parameter: ipMaxConnections.maxConnections");
            }
            requirePositive(max, "ipMaxConnections.maxConnections");
            List<String> blocks = new ArrayList<>();
            for (Object block : list(override.get("ipAddresses"), "ipMaxConnections.ipAddresses")) {
                requireCidr(String.valueOf(block), "ipMaxConnections.ipAddresses");
                blocks.add(String.valueOf(block));
            }
            if (blocks.isEmpty()) {
                throw OciException.missingParameter("Missing required parameter: ipMaxConnections.ipAddresses");
            }
            overrides.add(wire("ipAddresses", blocks, "maxConnections", max));
        }
        if (fallback == null && overrides.isEmpty()) {
            throw OciException.invalidParameter("An " + MAX_CONNECTIONS + " rule needs defaultMaxConnections, "
                    + "ipMaxConnections or both");
        }
        putIfSet(rule, "defaultMaxConnections", fallback);
        rule.put("ipMaxConnections", overrides);
    }

    /** The VCN conditions, alone or together, need the addresses of a VCN, which no client of floci-oci has. */
    private static Map<String, Object> onlyCondition(Map<String, Object> details, String action) {
        List<Map<String, Object>> conditions = new ArrayList<>();
        for (Object item : list(details.get("conditions"), "conditions")) {
            Map<String, Object> condition = LoadBalancerService.asMap(item, "conditions");
            if (String.valueOf(condition.get("attributeName")).startsWith("SOURCE_VCN_")) {
                throw OciException.notImplemented("Rule condition " + condition.get("attributeName")
                        + " is not emulated by floci-oci; use SOURCE_IP_ADDRESS");
            }
            conditions.add(condition);
        }
        if (conditions.isEmpty()) {
            throw OciException.missingParameter("Missing required parameter: conditions");
        }
        if (conditions.size() > 1) {
            throw OciException.invalidParameter("This " + action + " rule can have only one condition");
        }
        return conditions.getFirst();
    }

    private static String headerName(Map<String, Object> details) {
        String name = LoadBalancerService.requireString(details, "header");
        if (!HEADER_NAME.matcher(name).matches()) {
            throw OciException.invalidParameter("Invalid header: not a valid header name");
        }
        return name;
    }

    private static String headerValue(Map<String, Object> details, String field, boolean required) {
        String value = text(details, field);
        if (value == null || (!required && value.isEmpty())) {
            if (required) {
                throw OciException.missingParameter("Missing required parameter: " + field);
            }
            return null;
        }
        if (!HEADER_VALUE.matcher(value).matches() || RESERVED_VALUE.matcher(value).find()) {
            throw OciException.invalidParameter("Invalid " + field + ": a header value cannot contain control "
                    + "characters, $ or {variable_name} patterns");
        }
        return value;
    }

    private static void requireCidr(String cidr, String field) {
        if (LoadBalancerCidr.parse(cidr).isEmpty()) {
            throw OciException.invalidParameter("Invalid " + field + ": " + cidr + " is not an IPv4 or IPv6 CIDR block");
        }
    }

    private static void requirePositive(Integer value, String field) {
        if (value != null && value < 1) {
            throw OciException.invalidParameter(field + " must be at least 1");
        }
    }

    /** Zero is not set: the Terraform provider sends it on an update for every number a rule leaves out. */
    private static Integer optionalNumber(Map<String, Object> details, String field) {
        Integer value = LoadBalancerService.integer(details, field);
        return value == null || value == 0 ? null : value;
    }

    private static String text(Map<String, Object> details, String field) {
        Object value = details.get(field);
        return value == null ? null : value.toString();
    }

    private static Collection<?> list(Object value, String field) {
        if (value == null) {
            return List.of();
        }
        if (value instanceof Collection<?> items) {
            return items;
        }
        throw OciException.invalidParameter("Invalid " + field + ": expected a list");
    }

    private static void putIfSet(Map<String, Object> wire, String field, Object value) {
        if (value != null) {
            wire.put(field, value);
        }
    }

    private static Map<String, Object> wire(Object... entries) {
        Map<String, Object> wire = new LinkedHashMap<>();
        for (int i = 0; i < entries.length; i += 2) {
            wire.put((String) entries[i], entries[i + 1]);
        }
        return wire;
    }
}
