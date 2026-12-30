package io.floci.oci.services.loadbalancer;

import io.floci.oci.services.loadbalancer.model.StoredBackend;
import io.floci.oci.services.loadbalancer.model.StoredBackendSet;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * The cookies that keep a client on one backend (oci-go-sdk
 * loadbalancer/session_persistence_configuration_details.go and
 * lb_cookie_session_persistence_configuration_details.go, and
 * https://docs.oracle.com/en-us/iaas/Content/Balance/Reference/sessionpersistence.htm):
 *
 * <ul>
 *   <li>application cookie: a backend's {@code Set-Cookie} with the configured name ({@code *} is
 *       any name) starts the session, and the client losing that cookie ends it;</li>
 *   <li>load balancer cookie: the load balancer sets the cookie itself, with the configured
 *       attributes.</li>
 * </ul>
 *
 * <p>In both cases the load balancer's own cookie names the backend. Its value is two keyed
 * hashes: one of the backend, and one that signs the first. A client can therefore neither read an
 * address out of it nor make one up, while a session whose backend was removed can still be told
 * from a cookie this load balancer never issued. The key lives as long as the process.
 */
final class LoadBalancerSessionCookies {

    /** The name the SDK gives the load balancer's cookie when the configuration sets none. */
    static final String DEFAULT_COOKIE_NAME = "X-Oracle-BMC-LBS-Route";
    /** The name for a backend set whose application cookie has the default name already. */
    static final String OTHER_COOKIE_NAME = DEFAULT_COOKIE_NAME + "-Session";
    static final String ANY_COOKIE = "*";
    private static final int HASH_BYTES = 16;
    private static final int HASH_CHARS = HASH_BYTES * 2;

    private final SecretKeySpec key;

    LoadBalancerSessionCookies() {
        byte[] secret = new byte[32];
        new SecureRandom().nextBytes(secret);
        key = new SecretKeySpec(secret, "HmacSHA256");
    }

    /**
     * What a backend set configures.
     *
     * @param applicationCookie the backend cookie that starts a session, or null with a load
     *                          balancer cookie
     * @param routeCookie       the cookie the load balancer sets
     */
    record Config(String applicationCookie, String routeCookie, boolean disableFallback, String domain, String path,
                  Long maxAgeSeconds, boolean secure, boolean httpOnly) {

        static Optional<Config> of(StoredBackendSet set) {
            Map<String, Object> application = set.getSessionPersistenceConfiguration();
            if (application != null) {
                String applicationCookie = String.valueOf(application.get("cookieName"));
                return Optional.of(new Config(applicationCookie,
                        DEFAULT_COOKIE_NAME.equals(applicationCookie) ? OTHER_COOKIE_NAME : DEFAULT_COOKIE_NAME,
                        Boolean.TRUE.equals(application.get("disableFallback")), null, "/", null, false, false));
            }
            Map<String, Object> own = set.getLbCookieSessionPersistenceConfiguration();
            if (own == null) {
                return Optional.empty();
            }
            Long maxAge = own.get("maxAgeInSeconds") instanceof Number number ? number.longValue() : null;
            return Optional.of(new Config(null, text(own, "cookieName", DEFAULT_COOKIE_NAME),
                    Boolean.TRUE.equals(own.get("disableFallback")), text(own, "domain", null),
                    text(own, "path", "/"), maxAge, Boolean.TRUE.equals(own.get("isSecure")),
                    Boolean.TRUE.equals(own.get("isHttpOnly"))));
        }

        private static String text(Map<String, Object> values, String name, String fallback) {
            Object value = values.get(name);
            return value == null || value.toString().isBlank() ? fallback : value.toString();
        }

        private boolean startsSession(String cookieName) {
            return ANY_COOKIE.equals(applicationCookie)
                    ? !routeCookie.equals(cookieName) : cookieName.equals(applicationCookie);
        }
    }

    /**
     * A session the client presented a genuine cookie for.
     *
     * @param backend the backend it belongs to, empty when the set no longer has it
     */
    record Session(Optional<StoredBackend> backend, boolean disableFallback) {
    }

    private record Cookie(String name, String value) {
    }

    /** The session the {@code Cookie} headers belong to; a cookie that is not genuine is ignored. */
    Optional<Session> session(String loadBalancerId, StoredBackendSet set, List<String> cookieHeaders) {
        Optional<Config> configured = Config.of(set);
        if (configured.isEmpty() || cookieHeaders.isEmpty()) {
            return Optional.empty();
        }
        Config config = configured.get();
        List<Cookie> cookies = cookies(cookieHeaders);
        if (config.applicationCookie() != null
                && cookies.stream().noneMatch(cookie -> config.startsSession(cookie.name()))) {
            return Optional.empty();
        }
        Mac mac = mac();
        for (Cookie cookie : cookies) {
            String value = cookie.value();
            if (!config.routeCookie().equals(cookie.name()) || value.length() != HASH_CHARS * 2) {
                continue;
            }
            String backendHash = value.substring(0, HASH_CHARS);
            if (!same(signature(mac, loadBalancerId, set, config, backendHash), value.substring(HASH_CHARS))) {
                continue;
            }
            Optional<StoredBackend> backend = set.getBackends().values().stream()
                    .filter(candidate -> same(backendHash(mac, loadBalancerId, set, config, candidate), backendHash))
                    .findFirst();
            return Optional.of(new Session(backend, config.disableFallback()));
        }
        return Optional.empty();
    }

    /**
     * The {@code Set-Cookie} value the load balancer adds to a response of {@code backend}, if any:
     * always with a load balancer cookie, and with an application cookie only when the backend set
     * that cookie in this response.
     */
    Optional<String> setCookie(String loadBalancerId, StoredBackendSet set, StoredBackend backend,
                               List<String> backendSetCookies, Instant now) {
        Optional<Config> configured = Config.of(set);
        if (configured.isEmpty()
                || configured.get().applicationCookie() != null
                && !startsSession(configured.get(), backendSetCookies, now)) {
            return Optional.empty();
        }
        Config config = configured.get();
        Mac mac = mac();
        String backendHash = backendHash(mac, loadBalancerId, set, config, backend);
        StringBuilder cookie = new StringBuilder(config.routeCookie()).append('=').append(backendHash)
                .append(signature(mac, loadBalancerId, set, config, backendHash))
                .append("; Path=").append(config.path());
        if (config.domain() != null) {
            cookie.append("; Domain=").append(config.domain());
        }
        if (config.maxAgeSeconds() != null) {
            cookie.append("; Max-Age=").append(config.maxAgeSeconds());
        }
        if (config.secure()) {
            cookie.append("; Secure");
        }
        if (config.httpOnly()) {
            cookie.append("; HttpOnly");
        }
        return Optional.of(cookie.toString());
    }

    /** Whether the response leaves the client with a cookie that starts a session, not only deletes one. */
    private static boolean startsSession(Config config, List<String> setCookies, Instant now) {
        Map<String, Boolean> kept = new HashMap<>();
        for (String setCookie : setCookies) {
            String[] parts = setCookie.split(";");
            int equals = parts.length == 0 ? -1 : parts[0].indexOf('=');
            if (equals > 0) {
                String name = parts[0].substring(0, equals).trim();
                if (config.startsSession(name)) {
                    kept.put(name, !expired(parts, now));
                }
            }
        }
        return kept.containsValue(true);
    }

    /** RFC 6265 section 5.3: {@code Max-Age} wins over {@code Expires}; one that does not parse is ignored. */
    private static boolean expired(String[] setCookieParts, Instant now) {
        Boolean byMaxAge = null;
        Boolean byExpires = null;
        for (String part : Arrays.asList(setCookieParts).subList(1, setCookieParts.length)) {
            int equals = part.indexOf('=');
            if (equals < 0) {
                continue;
            }
            String name = part.substring(0, equals).trim().toLowerCase(Locale.ROOT);
            String value = part.substring(equals + 1).trim();
            if ("max-age".equals(name) && value.matches("-?\\d+")) {
                byMaxAge = value.startsWith("-") || value.chars().allMatch(digit -> digit == '0');
            } else if ("expires".equals(name)) {
                Optional<Instant> expires = httpDate(value);
                if (expires.isPresent()) {
                    byExpires = !expires.get().isAfter(now);
                }
            }
        }
        return byMaxAge != null ? byMaxAge : Boolean.TRUE.equals(byExpires);
    }

    /** An HTTP date, also in the older form with dashes ({@code Thu, 01-Jan-1970 00:00:00 GMT}). */
    private static Optional<Instant> httpDate(String value) {
        String date = value.substring(value.indexOf(',') + 1).trim().replace('-', ' ');
        try {
            return Optional.of(Instant.from(DateTimeFormatter.RFC_1123_DATE_TIME.parse(date)));
        } catch (DateTimeException ignored) {
            // RFC 6265 section 5.2.1: a date that does not parse is as good as no Expires attribute.
            return Optional.empty();
        }
    }

    private static List<Cookie> cookies(List<String> headers) {
        List<Cookie> cookies = new ArrayList<>();
        for (String header : headers) {
            for (String pair : header.split(";")) {
                int equals = pair.indexOf('=');
                if (equals > 0) {
                    cookies.add(new Cookie(pair.substring(0, equals).trim(), pair.substring(equals + 1).trim()));
                }
            }
        }
        return cookies;
    }

    // ── Hashes ─────────────────────────────────────────────────────────────────

    private static String backendHash(Mac mac, String loadBalancerId, StoredBackendSet set, Config config,
                                      StoredBackend backend) {
        return hash(mac, "backend", loadBalancerId, set, config, backend.name());
    }

    private static String signature(Mac mac, String loadBalancerId, StoredBackendSet set, Config config,
                                    String backendHash) {
        return hash(mac, "signature", loadBalancerId, set, config, backendHash);
    }

    /** Covers the cookie's configuration, so a cookie issued under another one is not valid any more. */
    private static String hash(Mac mac, String purpose, String loadBalancerId, StoredBackendSet set, Config config,
                               String subject) {
        for (String field : Arrays.asList(purpose, loadBalancerId, set.getName(), config.applicationCookie(),
                config.routeCookie(), config.domain(), config.path(), subject)) {
            byte[] bytes = field == null ? new byte[0] : field.getBytes(StandardCharsets.UTF_8);
            mac.update((bytes.length + ":").getBytes(StandardCharsets.UTF_8));
            mac.update(bytes);
        }
        return HexFormat.of().formatHex(mac.doFinal(), 0, HASH_BYTES);
    }

    private static boolean same(String expected, String presented) {
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                presented.getBytes(StandardCharsets.UTF_8));
    }

    private Mac mac() {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            return mac;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 is not available", e);
        }
    }
}
