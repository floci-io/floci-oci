package io.floci.oci.services.loadbalancer;

import io.floci.oci.services.loadbalancer.LoadBalancerSessionCookies.Session;
import io.floci.oci.services.loadbalancer.model.StoredBackend;
import io.floci.oci.services.loadbalancer.model.StoredBackendSet;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class LoadBalancerSessionCookiesTest {

    private static final String LB = "ocid1.loadbalancer.oc1.iad.sticky";
    private static final String ROUTE = LoadBalancerSessionCookies.DEFAULT_COOKIE_NAME;
    private static final Instant NOW = Instant.parse("2026-12-28T10:00:00Z");

    private final LoadBalancerSessionCookies cookies = new LoadBalancerSessionCookies();

    private static StoredBackendSet set(String... addresses) {
        StoredBackendSet set = new StoredBackendSet();
        set.setName("web");
        for (String address : addresses) {
            StoredBackend backend = new StoredBackend();
            backend.setIpAddress(address);
            backend.setPort(8080);
            set.getBackends().put(backend.name(), backend);
        }
        return set;
    }

    private static StoredBackendSet lbCookie(StoredBackendSet set, Map<String, Object> configuration) {
        set.setLbCookieSessionPersistenceConfiguration(new HashMap<>(configuration));
        return set;
    }

    private static StoredBackendSet applicationCookie(StoredBackendSet set, String cookieName) {
        set.setSessionPersistenceConfiguration(new HashMap<>(Map.of("cookieName", cookieName)));
        return set;
    }

    private static StoredBackend backend(StoredBackendSet set, String address) {
        return set.getBackends().get(address + ":8080");
    }

    private Optional<String> setCookie(StoredBackendSet set, String address, String... backendCookies) {
        return cookies.setCookie(LB, set, backend(set, address), List.of(backendCookies), NOW);
    }

    private static String pair(String setCookie) {
        return setCookie.split(";")[0];
    }

    private String sessionBackend(StoredBackendSet set, String... cookieHeaders) {
        return cookies.session(LB, set, List.of(cookieHeaders)).flatMap(Session::backend)
                .map(StoredBackend::getIpAddress).orElse(null);
    }

    @Test
    void lbCookieCarriesTheConfiguredAttributes() {
        StoredBackendSet plain = lbCookie(set("10.0.0.1"), Map.of());
        String cookie = setCookie(plain, "10.0.0.1").orElseThrow();
        assertTrue(cookie.matches(ROUTE + "=[0-9a-f]{64}; Path=/"), cookie);

        StoredBackendSet full = lbCookie(set("10.0.0.1"), Map.of("cookieName", "X-Oracle-OCI-s", "domain",
                "example.com", "path", "/app", "maxAgeInSeconds", 3600, "isSecure", true, "isHttpOnly", true));
        cookie = setCookie(full, "10.0.0.1").orElseThrow();
        assertTrue(cookie.matches("X-Oracle-OCI-s=[0-9a-f]{64}; Path=/app; Domain=example\\.com; Max-Age=3600; "
                + "Secure; HttpOnly"), cookie);
    }

    @Test
    void lbCookieLeadsBackToItsBackend() {
        StoredBackendSet set = lbCookie(set("10.0.0.1", "10.0.0.2"), Map.of());
        String cookie = pair(setCookie(set, "10.0.0.2").orElseThrow());
        assertEquals("10.0.0.2", sessionBackend(set, "a=b; " + cookie));
        assertEquals("10.0.0.2", sessionBackend(set, "a=b", ROUTE + "=stale; " + cookie), "split Cookie headers");
    }

    @Test
    void aRemovedBackendLeavesTheSessionWithoutOne() {
        String cookie = pair(setCookie(lbCookie(set("10.0.0.1", "10.0.0.2"), Map.of()), "10.0.0.2").orElseThrow());
        StoredBackendSet smaller = lbCookie(set("10.0.0.1"), Map.of("disableFallback", true));
        Session session = cookies.session(LB, smaller, List.of(cookie)).orElseThrow();
        assertTrue(session.backend().isEmpty());
        assertTrue(session.disableFallback());
    }

    @Test
    void aCookieNotIssuedForThisConfigurationIsIgnored() {
        StoredBackendSet set = lbCookie(set("10.0.0.1"), Map.of("disableFallback", true));
        String cookie = pair(setCookie(set, "10.0.0.1").orElseThrow());
        char last = cookie.charAt(cookie.length() - 1);
        for (String presented : List.of(ROUTE + "=10.0.0.1:8080", ROUTE + "=", ROUTE + "=" + "0".repeat(64),
                cookie.substring(0, cookie.length() - 1) + (last == '0' ? '1' : '0'), "other=" + cookie)) {
            assertTrue(cookies.session(LB, set, List.of(presented)).isEmpty(), presented);
        }
        assertTrue(cookies.session("other-lb", set, List.of(cookie)).isEmpty());
        assertTrue(cookies.session(LB, lbCookie(set("10.0.0.1"), Map.of("path", "/app")), List.of(cookie)).isEmpty());
        assertTrue(cookies.session(LB, set("10.0.0.1"), List.of(cookie)).isEmpty(), "configuration cleared");
        assertTrue(new LoadBalancerSessionCookies().session(LB, set, List.of(cookie)).isEmpty(), "another key");
    }

    @Test
    void anApplicationCookieStartsTheSessionOnlyWhenTheBackendSetsIt() {
        StoredBackendSet set = applicationCookie(set("10.0.0.1", "10.0.0.2"), "JSESSIONID");
        assertTrue(setCookie(set, "10.0.0.1").isEmpty());
        assertTrue(setCookie(set, "10.0.0.1", "theme=dark").isEmpty());
        String cookie = pair(setCookie(set, "10.0.0.1", "theme=dark", "JSESSIONID=1; Path=/").orElseThrow());
        assertTrue(cookie.startsWith(ROUTE + "="));

        assertEquals("10.0.0.1", sessionBackend(set, "JSESSIONID=1; " + cookie));
        assertNull(sessionBackend(set, cookie), "the backend deleted its cookie: the session is over");
    }

    @Test
    void deletingTheApplicationCookieStartsNoSession() {
        StoredBackendSet set = applicationCookie(set("10.0.0.1"), "JSESSIONID");
        assertTrue(setCookie(set, "10.0.0.1", "JSESSIONID=; Max-Age=0").isEmpty());
        assertTrue(setCookie(set, "10.0.0.1", "JSESSIONID=; Expires=Thu, 01 Jan 1970 00:00:00 GMT").isEmpty());
        assertTrue(setCookie(set, "10.0.0.1", "JSESSIONID=; expires=Thu, 01-Jan-1970 00:00:00 GMT").isEmpty());
        assertTrue(setCookie(set, "10.0.0.1", "JSESSIONID=1; Expires=Fri, 01 Jan 2100 00:00:00 GMT").isPresent());
        assertTrue(setCookie(set, "10.0.0.1",
                "JSESSIONID=1; Max-Age=60; Expires=Thu, 01 Jan 1970 00:00:00 GMT").isPresent(), "Max-Age wins");
        assertTrue(setCookie(set, "10.0.0.1", "JSESSIONID=1; Expires=soon").isPresent());
    }

    @Test
    void theWildcardMatchesAnyBackendCookie() {
        StoredBackendSet set = applicationCookie(set("10.0.0.1"), "*");
        String cookie = pair(setCookie(set, "10.0.0.1", "gone=; Max-Age=0", "any=1").orElseThrow());
        assertEquals("10.0.0.1", sessionBackend(set, "any=1; " + cookie));
        assertNull(sessionBackend(set, cookie), "every backend cookie is gone");
        assertTrue(setCookie(set, "10.0.0.1", "gone=; Max-Age=0").isEmpty());
    }

    @Test
    void anApplicationCookieNamedLikeTheRouteCookieGetsARouteCookieOfAnotherName() {
        StoredBackendSet set = applicationCookie(set("10.0.0.1", "10.0.0.2"), ROUTE);
        String route = pair(setCookie(set, "10.0.0.2", ROUTE + "=abc").orElseThrow());

        assertTrue(route.startsWith(LoadBalancerSessionCookies.OTHER_COOKIE_NAME + "="), route);
        assertEquals("10.0.0.2", sessionBackend(set, ROUTE + "=abc; " + route));
        assertNull(sessionBackend(set, route));
    }
}
