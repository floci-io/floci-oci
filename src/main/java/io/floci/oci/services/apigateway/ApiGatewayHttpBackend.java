package io.floci.oci.services.apigateway;

import jakarta.enterprise.context.ApplicationScoped;
import org.jboss.logging.Logger;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedTrustManager;
import java.io.IOException;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Calls an HTTP_BACKEND (oci-go-sdk/apigateway HttpBackend) for the data plane: the request's
 * method, headers and body go to the backend URL, and the backend's status, headers and body come
 * back. Hop-by-hop headers (RFC 7230 section 6.1), the fixed list and every header the Connection
 * header names, are dropped both ways. {@code isSslVerifyDisabled}
 * accepts any certificate. A backend that cannot be reached is 502 Bad Gateway and one that does not
 * answer in time is 504 Gateway Timeout (inferred).
 *
 * <p>The timeouts default to 60 seconds to connect and 10 seconds each to send and to read, the
 * defaults the API Gateway console documents (inferred: no local/oracle source states them).
 */
@ApplicationScoped
public class ApiGatewayHttpBackend {

    private static final Logger LOG = Logger.getLogger(ApiGatewayHttpBackend.class);

    static final Set<String> HOP_BY_HOP = Set.of("connection", "keep-alive", "proxy-authenticate",
            "proxy-authorization", "te", "trailer", "trailers", "transfer-encoding", "upgrade", "content-length",
            "host");
    /** Headers java.net.http refuses to set. */
    private static final Set<String> RESTRICTED = Set.of("connection", "content-length", "expect", "host", "upgrade");

    private static final double DEFAULT_CONNECT_SECONDS = 60;
    private static final double DEFAULT_SEND_SECONDS = 10;
    private static final double DEFAULT_READ_SECONDS = 10;

    /** The backend's answer, or the gateway's own error status with an empty header map. */
    record Outcome(int status, Map<String, List<String>> headers, byte[] body) {
    }

    private final Map<String, HttpClient> clients = new ConcurrentHashMap<>();

    /**
     * Sends the request to {@code url}.
     *
     * @param backend the HttpBackend, for its timeouts and {@code isSslVerifyDisabled}
     */
    Outcome invoke(String url, String method, Map<String, List<String>> headers, byte[] body,
                   Map<String, Object> backend) {
        Duration connect = seconds(backend.get("connectTimeoutInSeconds"), DEFAULT_CONNECT_SECONDS);
        Duration send = seconds(backend.get("sendTimeoutInSeconds"), DEFAULT_SEND_SECONDS);
        Duration read = seconds(backend.get("readTimeoutInSeconds"), DEFAULT_READ_SECONDS);
        boolean insecure = Boolean.TRUE.equals(backend.get("isSslVerifyDisabled"));
        HttpRequest.Builder request;
        try {
            request = HttpRequest.newBuilder(URI.create(url)).timeout(send.plus(read));
        } catch (IllegalArgumentException e) {
            LOG.warnv("API Gateway HTTP backend URL {0} is not valid: {1}", url, e.getMessage());
            return error(502);
        }
        for (Map.Entry<String, List<String>> header : endToEnd(headers).entrySet()) {
            if (RESTRICTED.contains(header.getKey().toLowerCase(Locale.ROOT))) {
                continue;
            }
            for (String value : header.getValue()) {
                try {
                    request.header(header.getKey(), value);
                } catch (IllegalArgumentException e) {
                    LOG.debugv("Not forwarding header {0} to the HTTP backend: {1}", header.getKey(), e.getMessage());
                }
            }
        }
        request.method(method, body.length == 0 ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofByteArray(body));
        try {
            HttpResponse<byte[]> response = client(connect, insecure)
                    .send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
            return new Outcome(response.statusCode(), endToEnd(response.headers().map()), response.body());
        } catch (HttpTimeoutException e) {
            LOG.warnv("API Gateway HTTP backend {0} timed out: {1}", url, e.getMessage());
            return error(504);
        } catch (IOException e) {
            LOG.warnv("API Gateway HTTP backend {0} is unreachable: {1}", url, e.getMessage());
            return error(502);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return error(502);
        }
    }

    /**
     * The end-to-end headers of a message: without the fixed hop-by-hop headers, the headers the
     * Connection header's comma-separated tokens name (RFC 7230 section 6.1, matched without regard
     * to case, across every Connection header), and HTTP/2 pseudo-headers.
     */
    static Map<String, List<String>> endToEnd(Map<String, List<String>> headers) {
        Set<String> dropped = new HashSet<>(HOP_BY_HOP);
        headers.forEach((name, values) -> {
            if ("connection".equalsIgnoreCase(name)) {
                for (String value : values) {
                    for (String token : value.split(",")) {
                        String trimmed = token.trim().toLowerCase(Locale.ROOT);
                        if (!trimmed.isEmpty()) {
                            dropped.add(trimmed);
                        }
                    }
                }
            }
        });
        Map<String, List<String>> kept = new LinkedHashMap<>();
        headers.forEach((name, values) -> {
            if (!dropped.contains(name.toLowerCase(Locale.ROOT)) && !name.startsWith(":")) {
                kept.put(name, values);
            }
        });
        return kept;
    }

    private static Outcome error(int status) {
        return new Outcome(status, Map.of(), new byte[0]);
    }

    /** A client per connect timeout and TLS mode, shared with the token authentication's key fetches. */
    HttpClient client(Duration connect, boolean insecure) {
        return clients.computeIfAbsent(connect.toMillis() + (insecure ? ":insecure" : ":verified"), key -> {
            HttpClient.Builder builder = HttpClient.newBuilder()
                    .version(HttpClient.Version.HTTP_1_1)
                    .connectTimeout(connect)
                    .followRedirects(HttpClient.Redirect.NEVER);
            if (insecure) {
                builder.sslContext(trustingEverything());
            }
            return builder.build();
        });
    }

    private static Duration seconds(Object value, double fallback) {
        double seconds = value instanceof Number number && number.doubleValue() > 0 ? number.doubleValue() : fallback;
        return Duration.ofMillis(Math.round(seconds * 1000));
    }

    /**
     * A TLS context that accepts any certificate for any host: an X509ExtendedTrustManager does the
     * endpoint identification itself, so one that checks nothing skips the hostname check too.
     */
    private static SSLContext trustingEverything() {
        try {
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, new TrustManager[] {new TrustingTrustManager()}, new SecureRandom());
            return context;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Cannot build a TLS context for isSslVerifyDisabled", e);
        }
    }

    private static final class TrustingTrustManager extends X509ExtendedTrustManager {

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket) {
            // isSslVerifyDisabled: every certificate is accepted.
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket) {
            // isSslVerifyDisabled: every certificate is accepted.
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine) {
            // isSslVerifyDisabled: every certificate is accepted.
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine) {
            // isSslVerifyDisabled: every certificate is accepted.
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) {
            // isSslVerifyDisabled: every certificate is accepted.
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) {
            // isSslVerifyDisabled: every certificate is accepted.
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    }
}
