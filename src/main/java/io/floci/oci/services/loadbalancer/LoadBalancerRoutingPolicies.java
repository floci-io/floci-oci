package io.floci.oci.services.loadbalancer;

import io.floci.oci.core.common.OciException;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Routing policies, checked and normalized into their wire shape (oci-go-sdk/loadbalancer
 * {@code RoutingPolicy}, {@code RoutingRule} and {@code ForwardToBackendSet}), and compiled once
 * per route so conditions are never parsed per request.
 */
final class LoadBalancerRoutingPolicies {

    static final String VERSION_V1 = "V1";
    static final String FORWARD_TO_BACKENDSET = "FORWARD_TO_BACKENDSET";

    private LoadBalancerRoutingPolicies() {
    }

    /** A rule whose condition has already been parsed for the data plane. */
    record CompiledRule(LoadBalancerRoutingCondition condition, String backendSetName) {
    }

    /** Parses and validates CreateRoutingPolicyDetails, UpdateRoutingPolicyDetails or RoutingPolicyDetails. */
    static Map<String, Object> policy(String name, Map<String, Object> details, boolean versionRequired,
                                      Set<String> backendSets, String prefix) {
        String version = LoadBalancerService.string(details, "conditionLanguageVersion");
        if (version == null) {
            if (versionRequired) {
                throw OciException.missingParameter("Missing required parameter: " + prefix
                        + "conditionLanguageVersion");
            }
            version = VERSION_V1;
        } else if (!VERSION_V1.equals(version)) {
            throw OciException.invalidParameter("Invalid " + prefix + "conditionLanguageVersion: " + version
                    + "; expected " + VERSION_V1);
        }
        Object rawRules = details.get("rules");
        if (rawRules == null) {
            throw OciException.missingParameter("Missing required parameter: " + prefix + "rules");
        }
        if (!(rawRules instanceof Collection<?> items)) {
            throw OciException.invalidParameter("Invalid " + prefix + "rules: expected a list");
        }
        List<Map<String, Object>> rules = new ArrayList<>();
        Set<String> ruleNames = new HashSet<>();
        for (Object item : items) {
            Map<String, Object> rule = rule(LoadBalancerService.asMap(item, prefix + "rules"), backendSets,
                    prefix + "rules.");
            String ruleName = (String) rule.get("name");
            if (!ruleNames.add(ruleName)) {
                throw OciException.invalidParameter("Duplicate routing rule name: " + ruleName);
            }
            rules.add(rule);
        }
        Map<String, Object> wire = new LinkedHashMap<>();
        wire.put("name", name);
        wire.put("conditionLanguageVersion", version);
        wire.put("rules", rules);
        return wire;
    }

    private static Map<String, Object> rule(Map<String, Object> details, Set<String> backendSets, String prefix) {
        String name = LoadBalancerService.string(details, "name");
        if (name == null) {
            throw OciException.missingParameter("Missing required parameter: " + prefix + "name");
        }
        String condition = LoadBalancerService.string(details, "condition");
        if (condition == null) {
            throw OciException.missingParameter("Missing required parameter: " + prefix + "condition");
        }
        LoadBalancerRoutingCondition.parse(condition);
        Object rawActions = details.get("actions");
        if (rawActions == null) {
            throw OciException.missingParameter("Missing required parameter: " + prefix + "actions");
        }
        if (!(rawActions instanceof Collection<?> items)) {
            throw OciException.invalidParameter("Invalid " + prefix + "actions: expected a list");
        }
        List<Map<String, Object>> actions = new ArrayList<>();
        for (Object item : items) {
            actions.add(action(LoadBalancerService.asMap(item, prefix + "actions"), backendSets,
                    prefix + "actions."));
        }
        if (actions.isEmpty()) {
            throw OciException.missingParameter("Missing required parameter: " + prefix + "actions");
        }
        if (actions.size() > 1) {
            throw OciException.invalidParameter("Routing rule " + name + " can have only one action");
        }
        Map<String, Object> wire = new LinkedHashMap<>();
        wire.put("name", name);
        wire.put("condition", condition);
        wire.put("actions", actions);
        return wire;
    }

    private static Map<String, Object> action(Map<String, Object> details, Set<String> backendSets, String prefix) {
        String name = LoadBalancerService.string(details, "name");
        if (name == null) {
            throw OciException.missingParameter("Missing required parameter: " + prefix + "name");
        }
        if (!FORWARD_TO_BACKENDSET.equals(name)) {
            throw OciException.invalidParameter("Invalid " + prefix + "name: " + name + "; expected "
                    + FORWARD_TO_BACKENDSET);
        }
        String backendSetName = LoadBalancerService.string(details, "backendSetName");
        if (backendSetName == null) {
            throw OciException.missingParameter("Missing required parameter: " + prefix + "backendSetName");
        }
        if (!backendSets.contains(backendSetName)) {
            throw OciException.invalidParameter("Routing rule action: backend set " + backendSetName
                    + " does not exist in this load balancer");
        }
        Map<String, Object> wire = new LinkedHashMap<>();
        wire.put("name", FORWARD_TO_BACKENDSET);
        wire.put("backendSetName", backendSetName);
        return wire;
    }

    /** Compiles every rule of a stored routing policy once for a listener route. */
    @SuppressWarnings("unchecked")
    static List<CompiledRule> compile(Map<String, Object> policy) {
        if (policy == null) {
            return List.of();
        }
        List<Map<String, Object>> rules = (List<Map<String, Object>>) policy.get("rules");
        if (rules == null || rules.isEmpty()) {
            return List.of();
        }
        List<CompiledRule> compiled = new ArrayList<>(rules.size());
        for (Map<String, Object> rule : rules) {
            LoadBalancerRoutingCondition condition = LoadBalancerRoutingCondition.parse((String) rule.get("condition"));
            List<Map<String, Object>> actions = (List<Map<String, Object>>) rule.get("actions");
            String backendSetName = (String) actions.getFirst().get("backendSetName");
            compiled.add(new CompiledRule(condition, backendSetName));
        }
        return List.copyOf(compiled);
    }

    /** Every backend set referenced by the actions of {@code policy}. */
    @SuppressWarnings("unchecked")
    static Set<String> backendSetNames(Map<String, Object> policy) {
        if (policy == null) {
            return Set.of();
        }
        List<Map<String, Object>> rules = (List<Map<String, Object>>) policy.get("rules");
        if (rules == null || rules.isEmpty()) {
            return Set.of();
        }
        Set<String> names = new LinkedHashSet<>();
        for (Map<String, Object> rule : rules) {
            List<Map<String, Object>> actions = (List<Map<String, Object>>) rule.get("actions");
            if (actions != null) {
                for (Map<String, Object> action : actions) {
                    Object backendSetName = action.get("backendSetName");
                    if (backendSetName instanceof String name) {
                        names.add(name);
                    }
                }
            }
        }
        return names;
    }
}
