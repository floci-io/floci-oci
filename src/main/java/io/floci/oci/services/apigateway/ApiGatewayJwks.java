package io.floci.oci.services.apigateway;

import io.floci.oci.core.common.JacksonConfig;
import io.floci.oci.core.common.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.GeneralSecurityException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Fetches and caches the public keys a REMOTE_JWKS key set or validation policy names
 * (oci-go-sdk/apigateway RemoteJsonWebKeySet, TokenAuthenticationRemoteJwksValidationPolicy), for
 * {@code maxCacheDurationInHours} of the asking policy (1 to 24; 1 when unset, inferred). The cache
 * is keyed by URI and TLS mode, so keys fetched with {@code isSslVerifyDisabled} never serve a policy
 * that verifies certificates. A token whose {@code kid} the
 * cached set lacks refetches the set, at most once a minute (inferred), so a rotated key is picked up.
 * A set that cannot be fetched is {@link Unavailable}: the docs answer every request with 500.
 */
@ApplicationScoped
public class ApiGatewayJwks implements Resettable {

    private static final Logger LOG = Logger.getLogger(ApiGatewayJwks.class);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final Duration REFETCH_GAP = Duration.ofMinutes(1);

    /** The key set cannot be fetched or read. */
    static final class Unavailable extends Exception {
        Unavailable(String message) {
            super(message);
        }
    }

    private record Cached(List<JwtValidator.VerificationKey> keys, Instant fetched) {
    }

    private final ApiGatewayHttpBackend http;
    private final Clock clock;
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();
    private final Map<String, String> discovered = new ConcurrentHashMap<>();

    @Inject
    public ApiGatewayJwks(ApiGatewayHttpBackend http) {
        this(http, Clock.systemUTC());
    }

    ApiGatewayJwks(ApiGatewayHttpBackend http, Clock clock) {
        this.http = http;
        this.clock = clock;
    }

    /**
     * The keys at {@code uri}, from the cache while it is fresh.
     *
     * @param missingKid a {@code kid} the caller could not find in the last answer, or null
     */
    List<JwtValidator.VerificationKey> keys(String uri, boolean insecure, Object maxCacheHours, String missingKid)
            throws Unavailable {
        Instant now = clock.instant();
        String cacheKey = cacheKey(uri, insecure);
        Cached cached = cache.get(cacheKey);
        boolean stale = cached == null
                || now.isAfter(cached.fetched().plus(Duration.ofHours(hours(maxCacheHours))));
        boolean rotated = cached != null && missingKid != null
                && cached.keys().stream().noneMatch(key -> missingKid.equals(key.kid()))
                && now.isAfter(cached.fetched().plus(REFETCH_GAP));
        if (!stale && !rotated) {
            return cached.keys();
        }
        try {
            List<JwtValidator.VerificationKey> keys = JwtValidator.fromJwks(get(uri, insecure));
            cache.put(cacheKey, new Cached(keys, now));
            return keys;
        } catch (GeneralSecurityException e) {
            throw new Unavailable("the JWKS at " + uri + " cannot be read: " + e.getMessage());
        }
    }

    /**
     * The {@code jwks_uri} of the OpenID Connect discovery document at {@code discoveryUri}, which
     * floci-oci verifies REMOTE_DISCOVERY tokens against in place of the introspection endpoint.
     */
    String jwksUri(String discoveryUri, boolean insecure) throws Unavailable {
        String cacheKey = cacheKey(discoveryUri, insecure);
        String known = discovered.get(cacheKey);
        if (known != null) {
            return known;
        }
        Map<String, Object> document;
        try {
            document = MAPPER.readValue(get(discoveryUri, insecure), new TypeReference<>() {});
        } catch (JacksonException e) {
            throw new Unavailable("the discovery document at " + discoveryUri + " is not JSON");
        }
        if (!(document.get("jwks_uri") instanceof String jwksUri) || jwksUri.isBlank()) {
            throw new Unavailable("the discovery document at " + discoveryUri + " has no jwks_uri");
        }
        discovered.put(cacheKey, jwksUri);
        return jwksUri;
    }

    @Override
    public void clear() {
        cache.clear();
        discovered.clear();
    }

    private byte[] get(String uri, boolean insecure) throws Unavailable {
        HttpRequest request;
        try {
            request = HttpRequest.newBuilder(URI.create(uri)).timeout(TIMEOUT).GET().build();
        } catch (IllegalArgumentException e) {
            throw new Unavailable("the URI " + uri + " is not valid");
        }
        try {
            HttpResponse<byte[]> response = http.client(TIMEOUT, insecure)
                    .send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() != 200) {
                throw new Unavailable(uri + " answered " + response.statusCode());
            }
            return response.body();
        } catch (IOException e) {
            LOG.debugv("API Gateway cannot fetch {0}: {1}", uri, e.getMessage());
            throw new Unavailable(uri + " is unreachable: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Unavailable("interrupted while fetching " + uri);
        }
    }

    private static String cacheKey(String uri, boolean insecure) {
        return (insecure ? "insecure|" : "verified|") + uri;
    }

    private static long hours(Object value) {
        long hours = value instanceof Number number ? number.longValue() : 1;
        return Math.max(1, Math.min(24, hours));
    }
}
