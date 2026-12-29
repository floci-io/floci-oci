package io.floci.oci.core.common.dns;

import io.floci.core.dns.DnsQuery;
import io.floci.core.dns.DnsRecord;
import io.floci.core.dns.DnsResolver;
import io.floci.core.dns.EmulatorNamesResolver;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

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

    // ── ownAnswer ─────────────────────────────────────────────────────────────

    @Test
    void ownAnswer_hasCorrectTransactionId() {
        byte[] query = buildQuery("my-bucket.localhost.floci.io", (short) 0x1234);
        byte[] response = ownAnswer(query, "172.19.0.2");
        short txId = ByteBuffer.wrap(response).getShort(0);
        assertEquals((short) 0x1234, txId);
    }

    @Test
    void ownAnswer_flagsIndicateResponse() {
        byte[] query = buildQuery("bucket.localhost.floci.io", (short) 1);
        byte[] response = ownAnswer(query, "10.0.0.1");
        short flags = ByteBuffer.wrap(response).getShort(2);
        assertTrue((flags & 0x8000) != 0, "QR bit must be set");
    }

    @Test
    void ownAnswer_answerCountIsOne() {
        byte[] query = buildQuery("bucket.localhost.floci.io", (short) 2);
        byte[] response = ownAnswer(query, "10.0.0.1");
        short ancount = ByteBuffer.wrap(response).getShort(6);
        assertEquals(1, ancount);
    }

    @Test
    void ownAnswer_ipAddressIsCorrect() {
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
