package io.floci.oci.services.apigateway;

import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ApiGatewayRateLimiterTest {

    private final AtomicLong clock = new AtomicLong();
    private final ApiGatewayRateLimiter limiter = new ApiGatewayRateLimiter(clock::get);

    @Test
    void aLimitRefillsWithTimeAndCountsEachKeyApart() {
        assertTrue(limiter.allow("a", 2));
        assertTrue(limiter.allow("a", 2));
        assertFalse(limiter.allow("a", 2));
        assertTrue(limiter.allow("b", 2));

        clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(500));
        assertTrue(limiter.allow("a", 2), "half a second refills one of two requests a second");
        assertFalse(limiter.allow("a", 2));

        clock.addAndGet(TimeUnit.HOURS.toNanos(1));
        assertTrue(limiter.allow("a", 2));
        assertTrue(limiter.allow("a", 2));
        assertFalse(limiter.allow("a", 2), "an idle limit saves no more than a second of requests");
    }

    @Test
    void manyClientsNeverResetTheAllowanceOfAnActiveOne() {
        assertTrue(limiter.allow("active", 1));
        for (int i = 0; i < 11_000; i++) {
            limiter.allow("client " + i, 1);
        }
        assertFalse(limiter.allow("active", 1));
    }

    @Test
    void anIpv6ClientIsCountedByItsPrefix() {
        assertEquals(ApiGatewayRateLimiter.client("2001:db8:1:2:3:4:5:6"),
                ApiGatewayRateLimiter.client("2001:db8:1:2::9"));
        assertNotEquals(ApiGatewayRateLimiter.client("2001:db8:1:2::9"),
                ApiGatewayRateLimiter.client("2001:db8:1:3::9"));
        assertEquals("10.0.0.1", ApiGatewayRateLimiter.client("10.0.0.1"));
    }
}
