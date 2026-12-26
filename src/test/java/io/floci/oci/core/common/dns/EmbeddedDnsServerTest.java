package io.floci.oci.core.common.dns;

import io.floci.core.dns.DnsForwarder;
import io.floci.core.dns.DnsPackets;
import io.floci.core.dns.DnsQuery;
import io.floci.core.dns.DnsRecord;
import io.floci.core.dns.DnsResolver;
import io.floci.core.dns.DnsUpstreams;
import io.floci.core.dns.EmulatorNamesResolver;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class EmbeddedDnsServerTest {

    private EmulatorNamesResolver dns;

    @BeforeEach
    void setUp() {
        dns = new EmulatorNamesResolver(List.of("localhost.floci.io"));
    }

    // ── matchesSuffix — configured suffix ────────────────────────────────────

    @Test
    void matchesSuffix_exactMatch() {
        assertTrue(dns.matches("localhost.floci.io"));
    }

    @Test
    void matchesSuffix_singleSubdomain() {
        assertTrue(dns.matches("my-bucket.localhost.floci.io"));
    }

    @Test
    void matchesSuffix_deeplyNested() {
        assertTrue(dns.matches("deeply.nested.bucket.localhost.floci.io"));
    }

    @Test
    void matchesSuffix_caseInsensitive() {
        assertTrue(dns.matches("My-Bucket.Localhost.Floci.IO"));
    }

    @Test
    void matchesSuffix_noMatch() {
        assertFalse(dns.matches("my-bucket.s3.amazonaws.com"));
    }

    @Test
    void matchesSuffix_partialSuffixNoMatch() {
        assertFalse(dns.matches("floci.io"));
    }

    // bare *.floci.io (without localhost.) must NOT match — only *.localhost.floci.io is registered
    @Test
    void matchesSuffix_bareFlociIoSubdomainNoMatch() {
        assertFalse(dns.matches("my-bucket.floci.io"));
    }

    @Test
    void matchesSuffix_bareS3FlociIoNoMatch() {
        assertFalse(dns.matches("s3.floci.io"));
    }

    // LocalStack's domain is a floci-aws compatibility feature; floci-oci does not answer it
    @Test
    void matchesSuffix_localstackCloudNoMatch() {
        assertFalse(dns.matches("my-bucket.localstack.cloud"));
        assertFalse(dns.matches("localhost.localstack.cloud"));
        assertFalse(dns.matches("s3.localhost.localstack.cloud"));
        assertFalse(dns.matches("my-bucket.s3.us-east-1.localhost.localstack.cloud"));
    }

    @Test
    void matchesSuffix_nullAndEmpty() {
        assertFalse(dns.matches(null));
        assertFalse(dns.matches(""));
    }

    // ── matchesSuffix — built-in emulator domains ─────────────────────────────

    @Test
    void matchesSuffix_localhostFlociIo_exact() {
        assertTrue(dns.matches("localhost.floci.io"));
    }

    @Test
    void matchesSuffix_localhostFlociIo_subdomain() {
        assertTrue(dns.matches("my-bucket.localhost.floci.io"));
    }

    @Test
    void matchesSuffix_s3LocalhostFlociIo() {
        assertTrue(dns.matches("s3.localhost.floci.io"));
    }

    @Test
    void matchesSuffix_bucketS3LocalhostFlociIo() {
        assertTrue(dns.matches("my-bucket.s3.localhost.floci.io"));
    }

    // ── readName ──────────────────────────────────────────────────────────────

    @Test
    void readName_simple() {
        // my-bucket.localhost.floci.io encoded as DNS labels
        byte[] encoded = encodeName("my-bucket.localhost.floci.io");
        ByteBuffer buf = ByteBuffer.wrap(encoded);
        assertEquals("my-bucket.localhost.floci.io", DnsPackets.readName(buf, encoded));
    }

    @Test
    void readName_singleLabel() {
        byte[] encoded = encodeName("floci");
        ByteBuffer buf = ByteBuffer.wrap(encoded);
        assertEquals("floci", DnsPackets.readName(buf, encoded));
    }

    @Test
    void readName_withCompressionPointer() {
        // Build a buffer where the name at offset 12 is "floci.io" and
        // a pointer at offset 0 points to it.
        byte[] data = new byte[20];
        // pointer at offset 0 → offset 4
        data[0] = (byte) 0xC0;
        data[1] = 0x04;
        // "floci.io" at offset 4
        byte[] name = encodeName("floci.io");
        System.arraycopy(name, 0, data, 4, name.length);

        ByteBuffer buf = ByteBuffer.wrap(data);
        assertEquals("floci.io", DnsPackets.readName(buf, data));
    }

    // ── buildAResponse ────────────────────────────────────────────────────────

    @Test
    void buildAResponse_hasCorrectTransactionId() {
        byte[] query = buildQuery("my-bucket.localhost.floci.io", (short) 0x1234);
        byte[] response = ownAnswer(query, "172.19.0.2");
        short txId = ByteBuffer.wrap(response).getShort(0);
        assertEquals((short) 0x1234, txId);
    }

    @Test
    void buildAResponse_flagsIndicateResponse() {
        byte[] query = buildQuery("bucket.localhost.floci.io", (short) 1);
        byte[] response = ownAnswer(query, "10.0.0.1");
        short flags = ByteBuffer.wrap(response).getShort(2);
        assertTrue((flags & 0x8000) != 0, "QR bit must be set");
    }

    @Test
    void buildAResponse_answerCountIsOne() {
        byte[] query = buildQuery("bucket.localhost.floci.io", (short) 2);
        byte[] response = ownAnswer(query, "10.0.0.1");
        short ancount = ByteBuffer.wrap(response).getShort(6);
        assertEquals(1, ancount);
    }

    @Test
    void buildAResponse_ipAddressIsCorrect() {
        byte[] query = buildQuery("bucket.localhost.floci.io", (short) 3);
        byte[] response = ownAnswer(query, "172.19.0.42");
        // IP starts at offset: 12 (header) + questionLength + 2+2+2+4+2 = questionLength + 24
        int questionLength = query.length - 12;
        ByteBuffer resp = ByteBuffer.wrap(response);
        resp.position(12 + questionLength + 10); // skip header + question + name-ptr(2) + type(2) + class(2) + ttl(4)
        short rdlen = resp.getShort();
        assertEquals(4, rdlen);
        assertEquals((byte) 172, resp.get());
        assertEquals((byte) 19, resp.get());
        assertEquals((byte) 0, resp.get());
        assertEquals((byte) 42, resp.get());
    }

    // ── composeUpstreams — forwarder upstream ordering ────────────────────────

    @Test
    void composeUpstreams_resolvConfFirstThenFallbacks() {
        List<String> upstreams = DnsUpstreams.compose(
                List.of("192.168.65.7"), List.of("8.8.8.8", "8.8.4.4"));
        assertEquals(List.of("192.168.65.7", "8.8.8.8", "8.8.4.4"), upstreams);
    }

    @Test
    void composeUpstreams_usesDockerResolverBaselineWhenResolvConfEmpty() {
        List<String> upstreams = DnsUpstreams.compose(
                List.of(), List.of("8.8.8.8"));
        // Docker's embedded resolver is the baseline, then the configured fallback.
        assertEquals(List.of("127.0.0.11", "8.8.8.8"), upstreams);
    }

    @Test
    void composeUpstreams_skipsLoopbackAndBlankEntries() {
        List<String> upstreams = DnsUpstreams.compose(
                List.of("127.0.0.1", "  ", "10.0.0.2"), List.of("", "8.8.8.8"));
        assertEquals(List.of("10.0.0.2", "8.8.8.8"), upstreams);
    }

    @Test
    void composeUpstreams_dedupesAcrossResolvConfAndFallbacks() {
        List<String> upstreams = DnsUpstreams.compose(
                List.of("8.8.8.8"), List.of("8.8.8.8", "8.8.4.4"));
        assertEquals(List.of("8.8.8.8", "8.8.4.4"), upstreams);
    }

    @Test
    void composeUpstreams_toleratesNullFallbacks() {
        List<String> upstreams = DnsUpstreams.compose(List.of("10.0.0.2"), null);
        assertEquals(List.of("10.0.0.2"), upstreams);
    }

    // ── forwarding — response buffer size (issue #1110 regression) ────────────

    @Test
    void forwardToUpstreams_returnsResponseLargerThan512BytesIntact() throws Exception {
        // Regression guard: a 512-byte receive buffer silently truncated EDNS0 responses from
        // CDN-backed public hosts, corrupting the answer forwarded back to the Lambda container.
        byte[] query = buildQuery("business-api.tiktok.com", (short) 0x1234);
        byte[] bigResponse = Arrays.copyOf(query, 1500);
        bigResponse[2] |= (byte) 0x80; // QR
        for (int i = query.length; i < bigResponse.length; i++) {
            bigResponse[i] = (byte) (i & 0xFF);
        }

        try (DatagramSocket responder = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"))) {
            startResponder(responder, bigResponse);
            byte[] response = DnsForwarder.forwardToUpstreams(
                    query, List.of("127.0.0.1"), responder.getLocalPort());

            assertEquals(bigResponse.length, response.length,
                    "response larger than 512 bytes must be forwarded without truncation");
            assertArrayEquals(bigResponse, response);
        }
    }

    /** Replies to the first datagram received with a fixed payload, on a daemon thread. */
    private void startResponder(DatagramSocket responder, byte[] responsePayload) {
        Thread t = new Thread(() -> {
            try {
                DatagramPacket req = new DatagramPacket(new byte[4096], 4096);
                responder.receive(req);
                responder.send(new DatagramPacket(
                        responsePayload, responsePayload.length, req.getAddress(), req.getPort()));
            } catch (Exception ignored) {
                // socket closed when the test completes
            }
        });
        t.setDaemon(true);
        t.start();
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    private static byte[] ownAnswer(byte[] packet, String myIp) {
        EmbeddedDnsServer server = new EmbeddedDnsServer(List.of("localhost.floci.io"), List.of());
        return answer(server, packet, myIp);
    }

    private static byte[] answer(EmbeddedDnsServer server, byte[] packet, String myIp) {
        DnsQuery query = DnsQuery.parse(packet).orElseThrow();
        DnsResolver.Answer answer = assertInstanceOf(DnsResolver.Answer.class,
                server.resolve(query, new DnsResolver.Client("172.19.0.9", myIp)));
        return answer.response().encode(query);
    }

    @Test
    void anIpv6QueryForAnOwnNameHasNoRecordsAndIsNotForwarded() {
        byte[] query = DnsTestQuery.query("my-bucket.localhost.floci.io", 28, 1);
        ByteBuffer response = ByteBuffer.wrap(ownAnswer(query, "172.19.0.2"));

        assertEquals(0, response.getShort(2) & 0x000F, "NOERROR");
        assertEquals(0, response.getShort(6));
    }

    @Test
    void aZoneMayPublishAnIpv6AddressUnderAnOwnName() {
        DnsRecordSource zone = (name, type) -> Optional.of(DnsAnswer.of(List.of(
                new DnsAnswer.Record(name, 15, new DnsRecord.Address(type, type == 28 ? "2001:db8::5" : "192.0.2.9")))));
        EmbeddedDnsServer server = new EmbeddedDnsServer(List.of("localhost.floci.io"), List.of(zone));

        byte[] ipv6 = answer(server, DnsTestQuery.query("app.localhost.floci.io", 28, 1), "172.19.0.2");
        assertEquals(1, ByteBuffer.wrap(ipv6).getShort(6));
        byte[] ipv4 = answer(server, DnsTestQuery.query("app.localhost.floci.io", 1, 1), "172.19.0.2");
        assertArrayEquals(new byte[]{(byte) 172, 19, 0, 2}, Arrays.copyOfRange(ipv4, ipv4.length - 4, ipv4.length));
    }

    @Test
    void aRecordWithoutAWireFormDoesNotTakeTheOthersWithIt() {
        DnsRecordSource zone = (name, type) -> Optional.of(DnsAnswer.of(List.of(
                new DnsAnswer.Record(name, 15, new DnsRecord.Cname("a..b")),
                new DnsAnswer.Record(name, 15, new DnsRecord.Address(1, "192.0.2.9")))));
        EmbeddedDnsServer server = new EmbeddedDnsServer(List.of(), List.of(zone));

        byte[] response = answer(server, DnsTestQuery.query("app.example", 1, 1), "172.19.0.2");
        assertEquals(1, ByteBuffer.wrap(response).getShort(6));
    }

    private byte[] encodeName(String name) {
        String[] labels = name.split("\\.");
        int len = 1; // trailing zero
        for (String l : labels) len += 1 + l.length();
        byte[] buf = new byte[len];
        int pos = 0;
        for (String label : labels) {
            buf[pos++] = (byte) label.length();
            for (char c : label.toCharArray()) buf[pos++] = (byte) c;
        }
        buf[pos] = 0;
        return buf;
    }

    private byte[] buildQuery(String name, short txId) {
        byte[] encodedName = encodeName(name);
        // header(12) + name + type(2) + class(2)
        ByteBuffer buf = ByteBuffer.allocate(12 + encodedName.length + 4);
        buf.putShort(txId);
        buf.putShort((short) 0x0100); // standard query, RD=1
        buf.putShort((short) 1);       // qdcount
        buf.putShort((short) 0);
        buf.putShort((short) 0);
        buf.putShort((short) 0);
        buf.put(encodedName);
        buf.putShort((short) 1); // type A
        buf.putShort((short) 1); // class IN
        return buf.array();
    }
}
