package io.floci.oci.services.networkloadbalancer;

import io.floci.oci.core.tls.TrustingTls;
import io.floci.oci.services.networkloadbalancer.model.StoredNlbHealthChecker;
import org.jboss.logging.Logger;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * One health check of a backend, by the HealthChecker of oci-go-sdk/networkloadbalancer. The answer is a
 * HealthCheckResult status.
 *
 * <ul>
 *   <li>HTTP and HTTPS: a GET of {@code urlPath} that has to answer {@code returnCode}, with a body
 *       {@code responseBodyRegex} matches. An HTTPS certificate is not checked.</li>
 *   <li>TCP: a connection, and with {@code requestData} and {@code responseData} the right answer on it.</li>
 *   <li>UDP: one datagram that gets the right answer.</li>
 *   <li>DNS: a query over UDP or TCP that gets one of the accepted response codes.</li>
 * </ul>
 */
final class NetworkLoadBalancerProbe {

    private static final Logger LOG = Logger.getLogger(NetworkLoadBalancerProbe.class);

    static final String OK = "OK";
    static final String INVALID_STATUS_CODE = "INVALID_STATUS_CODE";
    static final String TIMED_OUT = "TIMED_OUT";
    static final String HEALTH_PAYLOAD_MISMATCH = "HEALTH_PAYLOAD_MISMATCH";
    static final String CONNECT_FAILED = "CONNECT_FAILED";
    static final String UNKNOWN = "UNKNOWN";

    static final Map<String, Integer> DNS_RCODES = Map.of("NOERROR", 0, "SERVFAIL", 2, "NXDOMAIN", 3, "REFUSED", 5);
    static final Map<String, Integer> DNS_CLASSES = Map.of("IN", 1, "CH", 3);
    static final Map<String, Integer> DNS_TYPES = Map.of("A", 1, "TXT", 16, "AAAA", 28);

    /** How much of a response body responseBodyRegex is matched against. */
    private static final int MAX_BODY_BYTES = 64 * 1024;
    private static final int MAX_DATAGRAM_BYTES = 65_535;
    private static final int DNS_HEADER_BYTES = 12;

    private HttpClient httpClient;

    /** Where a backend is found at the time of its check. */
    @FunctionalInterface
    interface Target {
        InetSocketAddress resolve() throws IOException;
    }

    /** Runs the check in a virtual thread, whose sockets close when it is interrupted at the timeout. */
    String check(Target target, StoredNlbHealthChecker checker) throws InterruptedException {
        FutureTask<String> task = new FutureTask<>(() -> run(target.resolve(), checker));
        Thread.ofVirtual().name("nlb-health-check").start(task);
        try {
            return task.get(checker.timeoutInMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            return TIMED_OUT;
        } catch (ExecutionException e) {
            LOG.debugv("Health check failed: {0}", e.getCause());
            return e.getCause() instanceof SocketTimeoutException || e.getCause() instanceof HttpTimeoutException
                    ? TIMED_OUT
                    : e.getCause() instanceof IOException ? CONNECT_FAILED : UNKNOWN;
        } finally {
            task.cancel(true);
        }
    }

    synchronized void close() {
        if (httpClient != null) {
            httpClient.shutdownNow();
            httpClient = null;
        }
    }

    private String run(InetSocketAddress address, StoredNlbHealthChecker checker)
            throws IOException, InterruptedException {
        return switch (checker.protocol()) {
            case "HTTP", "HTTPS" -> http(address, checker);
            case "TCP" -> tcp(address, checker);
            case "UDP" -> Arrays.equals(Base64.getDecoder().decode(checker.responseData()),
                    exchange(address, Base64.getDecoder().decode(checker.requestData()))) ? OK : HEALTH_PAYLOAD_MISMATCH;
            case "DNS" -> dns(address, checker.dns());
            default -> UNKNOWN;
        };
    }

    private String http(InetSocketAddress address, StoredNlbHealthChecker checker)
            throws IOException, InterruptedException {
        String host = address.getAddress().getHostAddress();
        String path = checker.urlPath().startsWith("/") ? checker.urlPath() : "/" + checker.urlPath();
        URI uri;
        try {
            uri = URI.create(checker.protocol().toLowerCase(Locale.ROOT) + "://" + (host.contains(":") ? "[" + host + "]" : host)
                    + ":" + address.getPort() + path);
        } catch (IllegalArgumentException e) {
            LOG.warnv("Health check path {0} is not a valid URL path", path);
            return UNKNOWN;
        }
        HttpResponse<InputStream> response = httpClient().send(HttpRequest.newBuilder(uri).build(),
                HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream body = response.body()) {
            if (response.statusCode() != checker.returnCode()) {
                return INVALID_STATUS_CODE;
            }
            return checker.responseBodyRegex() == null || matches(checker.responseBodyRegex(),
                    new String(body.readNBytes(MAX_BODY_BYTES), StandardCharsets.UTF_8)) ? OK : HEALTH_PAYLOAD_MISMATCH;
        }
    }

    /** Ends with the check's thread: some patterns take practically forever on some bodies. */
    static boolean matches(String regex, String body) {
        try {
            return Pattern.compile(regex).matcher(new InterruptibleText(body)).find();
        } catch (PatternSyntaxException e) {
            LOG.debugv("Health checker responseBodyRegex {0} does not compile: {1}", regex, e.getMessage());
            return false;
        }
    }

    /** Makes a match stop when its thread is interrupted, which {@link Pattern} itself does not look at. */
    private record InterruptibleText(CharSequence text) implements CharSequence {
        @Override
        public char charAt(int index) {
            if (Thread.currentThread().isInterrupted()) {
                throw new CancellationException("The health check ended");
            }
            return text.charAt(index);
        }

        @Override
        public int length() {
            return text.length();
        }

        @Override
        public CharSequence subSequence(int start, int end) {
            return new InterruptibleText(text.subSequence(start, end));
        }
    }

    private static String tcp(InetSocketAddress address, StoredNlbHealthChecker checker) throws IOException {
        try (Socket socket = new Socket()) {
            socket.connect(address);
            if (checker.requestData() != null) {
                socket.getOutputStream().write(Base64.getDecoder().decode(checker.requestData()));
            }
            if (checker.responseData() == null) {
                return OK;
            }
            byte[] expected = Base64.getDecoder().decode(checker.responseData());
            return Arrays.equals(expected, socket.getInputStream().readNBytes(expected.length)) ? OK
                    : HEALTH_PAYLOAD_MISMATCH;
        }
    }

    private static byte[] exchange(InetSocketAddress address, byte[] request) throws IOException {
        try (DatagramSocket socket = new DatagramSocket()) {
            socket.connect(address);
            socket.send(new DatagramPacket(request, request.length));
            DatagramPacket answer = new DatagramPacket(new byte[MAX_DATAGRAM_BYTES], MAX_DATAGRAM_BYTES);
            socket.receive(answer);
            return Arrays.copyOf(answer.getData(), answer.getLength());
        }
    }

    private static String dns(InetSocketAddress address, StoredNlbHealthChecker.Dns dns) throws IOException {
        int id = ThreadLocalRandom.current().nextInt(1 << 16);
        byte[] query = dnsQuery(id, dns);
        byte[] answer;
        if ("TCP".equals(dns.transportProtocol())) {
            try (Socket socket = new Socket()) {
                socket.connect(address);
                socket.getOutputStream().write(ByteBuffer.allocate(Short.BYTES + query.length)
                        .putShort((short) query.length).put(query).array());
                DataInputStream in = new DataInputStream(socket.getInputStream());
                int length = in.readUnsignedShort();
                answer = in.readNBytes(length);
                if (answer.length < length) {
                    return HEALTH_PAYLOAD_MISMATCH;
                }
            }
        } else {
            answer = exchange(address, query);
        }
        boolean response = answer.length >= DNS_HEADER_BYTES && (ByteBuffer.wrap(answer).getShort() & 0xFFFF) == id
                && (answer[2] & 0x80) != 0;
        return response && dns.rcodes().stream().map(DNS_RCODES::get).anyMatch(rcode -> rcode == (answer[3] & 0x0F))
                ? OK : HEALTH_PAYLOAD_MISMATCH;
    }

    /** One question with recursion desired (RFC 1035, section 4.1). */
    private static byte[] dnsQuery(int id, StoredNlbHealthChecker.Dns dns) {
        ByteBuffer query = ByteBuffer.allocate(DNS_HEADER_BYTES + dns.domainName().length() + 2 + 2 * Short.BYTES);
        query.putShort((short) id).putShort((short) 0x0100).putShort((short) 1).putShort((short) 0).putInt(0);
        for (String label : dns.domainName().split("\\.")) {
            query.put((byte) label.length()).put(label.getBytes(StandardCharsets.US_ASCII));
        }
        query.put((byte) 0).putShort(DNS_TYPES.get(dns.queryType()).shortValue())
                .putShort(DNS_CLASSES.get(dns.queryClass()).shortValue());
        return Arrays.copyOf(query.array(), query.position());
    }

    private synchronized HttpClient httpClient() {
        if (httpClient == null) {
            httpClient = HttpClient.newBuilder()
                    .version(HttpClient.Version.HTTP_1_1)
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .sslContext(TrustingTls.context())
                    .executor(Executors.newVirtualThreadPerTaskExecutor())
                    .build();
        }
        return httpClient;
    }
}
