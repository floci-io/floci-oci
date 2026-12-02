package io.floci.oci.services.apigateway;

import com.sun.net.httpserver.HttpServer;
import io.floci.oci.core.common.JacksonConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ApiGatewayJwksTest {

    /** A clock the test moves forward by hand. */
    private static final class MovableClock extends Clock {
        private Instant now = Instant.parse("2026-12-01T00:00:00Z");

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    private final AtomicInteger fetches = new AtomicInteger();
    private final MovableClock clock = new MovableClock();
    private HttpServer server;
    private String uri;
    private ApiGatewayJwks jwks;

    @BeforeEach
    void start() throws IOException {
        byte[] document = JacksonConfig.jsonMapper().writeValueAsBytes(
                Map.of("keys", List.of(TestJwts.jwk(TestJwts.rsa(), "k1"))));
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/jwks", exchange -> {
            fetches.incrementAndGet();
            exchange.sendResponseHeaders(200, document.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(document);
            }
        });
        server.start();
        uri = "http://127.0.0.1:" + server.getAddress().getPort() + "/jwks";
        jwks = new ApiGatewayJwks(new ApiGatewayHttpBackend(), clock);
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void keysFetchedWithoutTlsVerificationNeverServeAVerifyingPolicy() throws Exception {
        jwks.keys(uri, true, 24, null);
        jwks.keys(uri, false, 24, null);
        assertEquals(2, fetches.get(), "one fetch per TLS mode");
        jwks.keys(uri, false, 24, null);
        jwks.keys(uri, true, 24, null);
        assertEquals(2, fetches.get(), "each mode is served from its own cache entry");
    }

    @Test
    void eachPolicyAppliesItsOwnCacheDuration() throws Exception {
        assertEquals(List.of("k1"), jwks.keys(uri, false, 24, null).stream()
                .map(JwtValidator.VerificationKey::kid).toList());
        clock.advance(Duration.ofHours(2));
        jwks.keys(uri, false, 24, null);
        assertEquals(1, fetches.get(), "two hours is within a 24-hour policy");
        jwks.keys(uri, false, 1, null);
        assertEquals(2, fetches.get(), "two hours is past a 1-hour policy");
    }
}
