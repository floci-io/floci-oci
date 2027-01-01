package io.floci.oci.services.loadbalancer;

import io.floci.oci.core.common.OciException;
import io.floci.oci.services.loadbalancer.LoadBalancerDataPlane.Route;
import io.floci.oci.services.loadbalancer.LoadBalancerPathRouteSets.CompiledRoute;
import io.floci.oci.services.loadbalancer.LoadBalancerRoutingCondition.Request;
import io.floci.oci.services.loadbalancer.LoadBalancerRoutingPolicies.CompiledRule;
import io.floci.oci.services.loadbalancer.model.StoredBackend;
import io.floci.oci.services.loadbalancer.model.StoredBackendSet;
import io.vertx.core.MultiMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class LoadBalancerPathRouteSetsTest {

    private static CompiledRoute route(String path, String matchType, String backendSet) {
        return new CompiledRoute(path, matchType, backendSet);
    }

    @ParameterizedTest
    @CsvSource({
            "/a/b/c.png, exact",
            "/A/B/C.PNG, exact",
            "/a/b/c, longest",
            "/A/B/other, longest",
            "/a/x, shorter",
            "/z/x.png, prefix",
            "/y.png, suffix",
            "/Y.PNG, suffix"
    })
    void prioritiesAndCaseInsensitiveMatchingFollowDocumentedRules(String path, String expectedBackendSet) {
        List<CompiledRoute> routes = List.of(
                route("/z", "PREFIX_MATCH", "prefix"),
                route(".png", "SUFFIX_MATCH", "suffix"),
                route("/a", "FORCE_LONGEST_PREFIX_MATCH", "shorter"),
                route("/a/b", "FORCE_LONGEST_PREFIX_MATCH", "longest"),
                route("/a/b/c.png", "EXACT_MATCH", "exact"));

        assertEquals(Optional.of(expectedBackendSet),
                LoadBalancerPathRouteSets.match(routes, path).map(CompiledRoute::backendSetName));
        assertEquals(Optional.empty(), LoadBalancerPathRouteSets.match(routes, "/unmatched"));
    }

    @Test
    void prefixAndSuffixOrderDecidesWhenNoExactOrLongestPrefixMatches() {
        List<CompiledRoute> suffixFirst = List.of(
                route(".jpg", "SUFFIX_MATCH", "images"),
                route("/media", "PREFIX_MATCH", "media"));
        List<CompiledRoute> prefixFirst = List.of(
                route("/media", "PREFIX_MATCH", "media"),
                route(".jpg", "SUFFIX_MATCH", "images"));

        assertEquals("images", LoadBalancerPathRouteSets.match(suffixFirst, "/media/cat.jpg")
                .orElseThrow().backendSetName());
        assertEquals("media", LoadBalancerPathRouteSets.match(prefixFirst, "/media/cat.jpg")
                .orElseThrow().backendSetName());
    }

    @Test
    void asterisksAndExcessRulesAndBadMatchTypesAreRejected() {
        Map<String, Object> wildcard = Map.of("path", "/api/*",
                "pathMatchType", Map.of("matchType", "PREFIX_MATCH"), "backendSetName", "bs");
        OciException asterisk = assertThrows(OciException.class,
                () -> LoadBalancerPathRouteSets.pathRoutes(Map.of("pathRoutes", List.of(wildcard)), Set.of("bs"), ""));
        assertEquals(400, asterisk.getHttpStatus());
        assertEquals("InvalidParameter", asterisk.getCode());

        Map<String, Object> valid = Map.of("path", "/api",
                "pathMatchType", Map.of("matchType", "PREFIX_MATCH"), "backendSetName", "bs");
        OciException limit = assertThrows(OciException.class,
                () -> LoadBalancerPathRouteSets.pathRoutes(Map.of("pathRoutes", Collections.nCopies(21, valid)),
                        Set.of("bs"), ""));
        assertEquals(400, limit.getHttpStatus());
        assertEquals("LimitExceeded", limit.getCode());

        Map<String, Object> badType = Map.of("path", "/api",
                "pathMatchType", Map.of("matchType", "REGEX"), "backendSetName", "bs");
        OciException invalidType = assertThrows(OciException.class,
                () -> LoadBalancerPathRouteSets.pathRoutes(Map.of("pathRoutes", List.of(badType)), Set.of("bs"), ""));
        assertEquals(400, invalidType.getHttpStatus());
        assertEquals("InvalidParameter", invalidType.getCode());
    }

    private static StoredBackendSet storedSet(String name, String policy, boolean offline) {
        StoredBackend backend = new StoredBackend();
        backend.setIpAddress("127.0.0.1");
        backend.setPort(8080);
        backend.setOffline(offline);
        StoredBackendSet set = new StoredBackendSet();
        set.setName(name);
        set.setPolicy(policy);
        set.setHealthChecker(Map.of("protocol", "TCP"));
        set.getBackends().put(backend.name(), backend);
        return set;
    }

    @Test
    void routeEvaluatesPolicyBeforePathRouteSetAndChecksWebSocketContinuity() {
        Map<String, StoredBackendSet> sets = Map.of(
                "web", storedSet("web", "ROUND_ROBIN", false),
                "api", storedSet("api", "ROUND_ROBIN", false),
                "assets", storedSet("assets", "ROUND_ROBIN", false));
        LoadBalancerListenerRules emptyRules = new LoadBalancerListenerRules(List.of());
        Route initial = new Route("lb1", "http", 80, 60, "web", sets,
                List.of(new CompiledRule(LoadBalancerRoutingCondition.parse("http.request.url.path sw '/api'"), "api")),
                List.of(route("/api", "PREFIX_MATCH", "assets"), route("/assets", "PREFIX_MATCH", "assets")),
                false, null, false, emptyRules);

        Request apiReq = Request.of("/api/ws", null, MultiMap.caseInsensitiveMultiMap(), null);
        Request assetReq = Request.of("/assets/logo.png", null, MultiMap.caseInsensitiveMultiMap(), null);
        Request homeReq = Request.of("/home", null, MultiMap.caseInsensitiveMultiMap(), null);

        assertEquals("api", initial.chooseBackendSetName(apiReq));
        assertEquals("assets", initial.chooseBackendSetName(assetReq));
        assertEquals("web", initial.chooseBackendSetName(homeReq));

        Route unrelatedRuleAdded = new Route("lb1", "http", 80, 60, "web", sets,
                List.of(new CompiledRule(LoadBalancerRoutingCondition.parse("http.request.url.path sw '/api'"), "api"),
                        new CompiledRule(LoadBalancerRoutingCondition.parse("http.request.url.path sw '/other'"), "web")),
                List.of(route("/assets", "PREFIX_MATCH", "assets")),
                false, null, false, emptyRules);
        assertTrue(initial.keepsConnectionTo(unrelatedRuleAdded, apiReq, "api", "127.0.0.1:8080"));

        Route rerouted = new Route("lb1", "http", 80, 60, "web", sets,
                List.of(new CompiledRule(LoadBalancerRoutingCondition.parse("http.request.url.path sw '/api'"), "web")),
                List.of(), false, null, false, emptyRules);
        assertFalse(initial.keepsConnectionTo(rerouted, apiReq, "api", "127.0.0.1:8080"));

        Map<String, StoredBackendSet> changedApiPolicy = Map.of(
                "web", storedSet("web", "ROUND_ROBIN", false),
                "api", storedSet("api", "IP_HASH", false),
                "assets", storedSet("assets", "ROUND_ROBIN", false));
        Route changedSetSettings = new Route("lb1", "http", 80, 60, "web", changedApiPolicy,
                initial.routingRules(), initial.pathRoutes(), false, null, false, emptyRules);
        assertFalse(initial.keepsConnectionTo(changedSetSettings, apiReq, "api", "127.0.0.1:8080"));
        assertTrue(initial.keepsConnectionTo(changedSetSettings, assetReq, "assets", "127.0.0.1:8080"));
    }
}
