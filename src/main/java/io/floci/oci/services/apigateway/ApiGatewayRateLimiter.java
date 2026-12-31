package io.floci.oci.services.apigateway;

import io.floci.core.lifecycle.Resettable;
import io.vertx.core.http.HttpServerRequest;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * The {@code rateLimiting} request policy of a deployment: {@code rateInRequestsPerSecond} requests a second in all, or
 * for each client address, an IPv6 one by its /64 prefix. A request over the limit is answered 429 with a
 * {@code Retry-After}.
 *
 * <p>Each limit is a token bucket that holds one second of requests (inferred).
 *
 * @see <a href="https://docs.oracle.com/en-us/iaas/Content/APIGateway/Tasks/apigatewaylimitingbackendaccess.htm">
 *      Limiting the Number of Requests to API Gateway Back Ends</a>
 */
@ApplicationScoped
class ApiGatewayRateLimiter implements Resettable {

    private static final int CLEANUP_SIZE = 10_000;
    private static final long SECOND = TimeUnit.SECONDS.toNanos(1);

    /** What is left of a limit at a moment; it refills at {@code rate} requests a second. */
    private record Bucket(double left, int rate, long at) {

        Bucket refilled(int newRate, long now) {
            return new Bucket(Math.min(newRate, left + (double) (now - at) / SECOND * newRate), newRate, now);
        }

        boolean full(long now) {
            return now - at >= SECOND;
        }
    }

    private final Map<String, Bucket> buckets = new ConcurrentHashMap<>();
    private final LongSupplier nanoTime;
    private final AtomicLong lastCleanup;

    @Inject
    ApiGatewayRateLimiter() {
        this(System::nanoTime);
    }

    ApiGatewayRateLimiter(LongSupplier nanoTime) {
        this.nanoTime = nanoTime;
        this.lastCleanup = new AtomicLong(nanoTime.getAsLong());
    }

    /** The answer to a request over the deployment's limit, or empty after counting one within it. */
    Optional<Response.ResponseBuilder> refuse(String deploymentId, DeploymentSpec.RateLimit limit,
                                              HttpServerRequest request) {
        if (limit == null) {
            return Optional.empty();
        }
        String client = request.remoteAddress() == null ? "" : request.remoteAddress().hostAddress();
        if (allow(limit.perClient() ? deploymentId + " " + client(client) : deploymentId, limit.perSecond())) {
            return Optional.empty();
        }
        return Optional.of(ApiGatewayDataPlaneResource.errorBuilder(429, "Too Many Requests")
                .header(HttpHeaders.RETRY_AFTER, 1));
    }

    boolean allow(String key, int perSecond) {
        dropFullBuckets();
        boolean[] allowed = new boolean[1];
        buckets.compute(key, (k, bucket) -> {
            long now = nanoTime.getAsLong();
            Bucket current = bucket == null ? new Bucket(perSecond, perSecond, now) : bucket.refilled(perSecond, now);
            allowed[0] = current.left() >= 1;
            return allowed[0] ? new Bucket(current.left() - 1, perSecond, now) : current;
        });
        return allowed[0];
    }

    /** A full bucket is the same as none, so an idle client is forgotten; at most one scan a second. */
    private void dropFullBuckets() {
        long now = nanoTime.getAsLong();
        long last = lastCleanup.get();
        if (buckets.size() >= CLEANUP_SIZE && now - last >= SECOND && lastCleanup.compareAndSet(last, now)) {
            buckets.values().removeIf(bucket -> bucket.full(now));
        }
    }

    /** The address a client is counted by: its IPv4 address, or the /64 prefix of its IPv6 address. */
    static String client(String address) {
        if (address == null || !address.contains(":")) {
            return address;
        }
        try {
            return InetAddress.getByName(address) instanceof Inet6Address v6
                    ? HexFormat.of().formatHex(v6.getAddress(), 0, 8) : address;
        } catch (UnknownHostException e) {
            return address;
        }
    }

    @Override
    public void clear() {
        buckets.clear();
    }
}
