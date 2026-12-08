package io.floci.oci.core.auth;

import io.floci.oci.config.EmulatorConfig.SignatureVerificationMode;
import io.floci.oci.core.auth.AccessKeyResolver.ResolvedAccessKey;
import io.floci.oci.testing.S3RequestSigner;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The examples of "Signature Calculations for the Authorization Header" and "Authenticating Requests:
 * Using Query Parameters" in the Amazon S3 API reference (sig-v4-header-based-auth, sigv4-query-string-auth,
 * sigv4-streaming), all with the documentation credentials {@code AKIAIOSFODNN7EXAMPLE} at
 * {@code 20130524T000000Z} in {@code us-east-1}. A 256-bit signature cannot match by accident, so each
 * one that matches proves both the canonicalization and the transcribed value.
 */
class SigV4CanonicalizerTest {

    private static final String ACCESS_KEY = "AKIAIOSFODNN7EXAMPLE";
    private static final String SECRET = "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY";
    private static final String AMZ_DATE = "20130524T000000Z";
    private static final String DATE = "20130524";
    private static final String REGION = "us-east-1";
    private static final String HOST = "examplebucket.s3.amazonaws.com";
    private static final String EMPTY_SHA256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";
    private static final Instant SIGNED_AT = Instant.parse("2013-05-24T00:00:00Z");

    private static String sign(String canonicalRequest) {
        String stringToSign = SigV4Canonicalizer.stringToSign(AMZ_DATE,
                SigV4Canonicalizer.credentialScope(DATE, REGION), canonicalRequest);
        return SigV4Canonicalizer.signature(SECRET, DATE, REGION, stringToSign);
    }

    private static Map<String, String> headers(String... pairs) {
        Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (int i = 0; i < pairs.length; i += 2) {
            headers.put(pairs[i], pairs[i + 1]);
        }
        return headers;
    }

    @Test
    void getObjectWithRange() {
        Map<String, String> headers = headers("host", HOST, "range", "bytes=0-9",
                "x-amz-content-sha256", EMPTY_SHA256, "x-amz-date", AMZ_DATE);
        String canonical = SigV4Canonicalizer.canonicalRequest("GET", "/test.txt", "",
                "host;range;x-amz-content-sha256;x-amz-date", headers::get, EMPTY_SHA256);

        assertEquals("""
                GET
                /test.txt

                host:examplebucket.s3.amazonaws.com
                range:bytes=0-9
                x-amz-content-sha256:e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855
                x-amz-date:20130524T000000Z

                host;range;x-amz-content-sha256;x-amz-date
                e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855""", canonical);
        assertEquals("f0e8bdb87c964420e857bd35b5d6ed310bd44f0170aba48dd91039c6036bdb41", sign(canonical));
    }

    @Test
    void putObject() {
        String payloadHash = SigV4Canonicalizer.sha256Hex("Welcome to Amazon S3.".getBytes(StandardCharsets.UTF_8));
        assertEquals("44ce7dd67c959e0d3524ffac1771dfbba87d2b6b4b4e99e42034a8b803f8b072", payloadHash);
        Map<String, String> headers = headers("date", "Fri, 24 May 2013 00:00:00 GMT", "host", HOST,
                "x-amz-content-sha256", payloadHash, "x-amz-date", AMZ_DATE,
                "x-amz-storage-class", "REDUCED_REDUNDANCY");
        String canonical = SigV4Canonicalizer.canonicalRequest("PUT", "/test%24file.text", "",
                "date;host;x-amz-content-sha256;x-amz-date;x-amz-storage-class", headers::get, payloadHash);

        assertEquals("98ad721746da40c64f1a55b78f14c238d841ea1380cd77a1b5971af0ece108bd", sign(canonical));
    }

    @Test
    void getBucketLifecycle() {
        Map<String, String> headers = headers("host", HOST, "x-amz-content-sha256", EMPTY_SHA256,
                "x-amz-date", AMZ_DATE);
        String query = SigV4Canonicalizer.canonicalQuery("lifecycle", false);
        assertEquals("lifecycle=", query);
        String canonical = SigV4Canonicalizer.canonicalRequest("GET", "/", query,
                "host;x-amz-content-sha256;x-amz-date", headers::get, EMPTY_SHA256);

        assertEquals("fea454ca298b7da1c68078a5d1bdbfbbe0d65c699e0f91ac7a200a0136783543", sign(canonical));
    }

    @Test
    void listObjects() {
        Map<String, String> headers = headers("host", HOST, "x-amz-content-sha256", EMPTY_SHA256,
                "x-amz-date", AMZ_DATE);
        String query = SigV4Canonicalizer.canonicalQuery("prefix=J&max-keys=2", false);
        assertEquals("max-keys=2&prefix=J", query);
        String canonical = SigV4Canonicalizer.canonicalRequest("GET", "/", query,
                "host;x-amz-content-sha256;x-amz-date", headers::get, EMPTY_SHA256);

        assertEquals("34b48302e7b5fa45bde8084f4b7868a86f0a534bc59db6670ed5711ef69dc6f7", sign(canonical));
    }

    @Test
    void presignedGetObject() {
        String rawQuery = "X-Amz-Algorithm=AWS4-HMAC-SHA256"
                + "&X-Amz-Credential=AKIAIOSFODNN7EXAMPLE%2F20130524%2Fus-east-1%2Fs3%2Faws4_request"
                + "&X-Amz-Date=20130524T000000Z&X-Amz-Expires=86400&X-Amz-SignedHeaders=host"
                + "&X-Amz-Signature=aeeed9bbccd4d02ee5c0109b86d86835f995330da4c265957d157751f604d404";
        Map<String, String> headers = headers("host", HOST);
        String canonical = SigV4Canonicalizer.canonicalRequest("GET", "/test.txt",
                SigV4Canonicalizer.canonicalQuery(rawQuery, true), "host", headers::get,
                SigV4Canonicalizer.UNSIGNED_PAYLOAD);

        assertEquals("aeeed9bbccd4d02ee5c0109b86d86835f995330da4c265957d157751f604d404", sign(canonical));
    }

    @Test
    void streamingUploadSeedSignature() {
        Map<String, String> headers = headers("content-encoding", "aws-chunked", "content-length", "66824",
                "host", "s3.amazonaws.com", "x-amz-content-sha256", "STREAMING-AWS4-HMAC-SHA256-PAYLOAD",
                "x-amz-date", AMZ_DATE, "x-amz-decoded-content-length", "66560",
                "x-amz-storage-class", "REDUCED_REDUNDANCY");
        String canonical = SigV4Canonicalizer.canonicalRequest("PUT", "/examplebucket/chunkObject.txt", "",
                "content-encoding;content-length;host;x-amz-content-sha256;x-amz-date;"
                        + "x-amz-decoded-content-length;x-amz-storage-class",
                headers::get, "STREAMING-AWS4-HMAC-SHA256-PAYLOAD");

        assertEquals("4f232c4386841ef735655705268965c44a0e4690baa4adea153f7db9fa80a0a9", sign(canonical));
    }

    @Test
    void theAwsGetObjectExampleVerifiesEndToEnd() {
        SigV4Authenticator authenticator = new SigV4Authenticator(SignatureVerificationMode.STRICT,
                key -> ACCESS_KEY.equals(key)
                        ? Optional.of(new ResolvedAccessKey(AuthContext.unknown("tenancy", "user"), SECRET))
                        : Optional.empty(),
                Clock.fixed(SIGNED_AT, ZoneOffset.UTC));
        Map<String, String> headers = headers("Host", HOST, "Range", "bytes=0-9",
                "x-amz-content-sha256", EMPTY_SHA256, "x-amz-date", AMZ_DATE,
                "Authorization", "AWS4-HMAC-SHA256 Credential=AKIAIOSFODNN7EXAMPLE/20130524/us-east-1/s3/aws4_request,"
                        + "SignedHeaders=host;range;x-amz-content-sha256;x-amz-date,"
                        + "Signature=f0e8bdb87c964420e857bd35b5d6ed310bd44f0170aba48dd91039c6036bdb41");

        SigV4Authenticator.Outcome outcome = authenticator.authenticate(
                new SigV4Authenticator.S3Request("GET", "/test.txt", null, headers::get, name -> null));

        assertFalse(outcome.isRejected(), () -> String.valueOf(outcome.rejection()));
        assertTrue(outcome.caller().verified());
    }

    @Test
    void canonicalQueryReencodesAndSorts() {
        assertEquals("a=1&a=2&b=x%20y&c=%2B&empty=", SigV4Canonicalizer.canonicalQuery("b=x%20y&a=2&empty&c=+&a=1",
                false));
        assertEquals("k=v", SigV4Canonicalizer.canonicalQuery("k=v&X-Amz-Signature=abc", true));
        assertEquals("X-Amz-Signature=abc&k=v", SigV4Canonicalizer.canonicalQuery("k=v&X-Amz-Signature=abc", false));
    }

    @Test
    void headerValuesAreTrimmedAndSpacesCollapsed() {
        assertEquals("a b c", SigV4Canonicalizer.canonicalHeaderValue("  a   b c "));
        assertEquals("", SigV4Canonicalizer.canonicalHeaderValue(null));
    }

    @Test
    void sha256HexRecognizesDigestsOnly() {
        assertTrue(SigV4Canonicalizer.isSha256Hex(EMPTY_SHA256));
        assertTrue(SigV4Canonicalizer.isSha256Hex(EMPTY_SHA256.toUpperCase(Locale.ROOT)));
        assertFalse(SigV4Canonicalizer.isSha256Hex("UNSIGNED-PAYLOAD"));
        assertFalse(SigV4Canonicalizer.isSha256Hex("STREAMING-AWS4-HMAC-SHA256-PAYLOAD"));
        assertFalse(SigV4Canonicalizer.isSha256Hex(null));
    }

    @Test
    void theTestSignerAndTheVerifierAgree() {
        S3RequestSigner signer = S3RequestSigner.signedAs("ak", "secret/with+chars").signedAt(SIGNED_AT);
        byte[] body = "payload".getBytes(StandardCharsets.UTF_8);
        String host = "ns.compat.objectstorage.us-ashburn-1.oraclecloud.com";
        Map<String, String> sent = new LinkedHashMap<>(signer.headersFor("PUT", host,
                "/bucket/dir/a%20b.txt?partNumber=1&uploadId=u%2B1", body));
        sent.put("Host", host);
        Map<String, String> headers = headers();
        headers.putAll(sent);
        SigV4Authenticator authenticator = new SigV4Authenticator(SignatureVerificationMode.STRICT,
                key -> Optional.of(new ResolvedAccessKey(AuthContext.unknown("t", "u"), "secret/with+chars")),
                Clock.fixed(SIGNED_AT, ZoneOffset.UTC));

        SigV4Authenticator.Outcome outcome = authenticator.authenticate(new SigV4Authenticator.S3Request("PUT",
                "/bucket/dir/a%20b.txt", "partNumber=1&uploadId=u%2B1", headers::get, name -> null));

        assertFalse(outcome.isRejected(), () -> String.valueOf(outcome.rejection()));
        URI presigned = URI.create(signer.presignedQuery("GET", host, "/bucket/k", 60));
        assertTrue(presigned.getRawQuery().endsWith(
                "X-Amz-Signature=" + presignedSignature(host, presigned)));
    }

    /** The signature the verifier computes for the presigned URL, for comparison with the signer's. */
    private static String presignedSignature(String host, URI presigned) {
        Map<String, String> headers = headers("host", host);
        String canonical = SigV4Canonicalizer.canonicalRequest("GET", presigned.getRawPath(),
                SigV4Canonicalizer.canonicalQuery(presigned.getRawQuery(), true), "host", headers::get,
                SigV4Canonicalizer.UNSIGNED_PAYLOAD);
        String stringToSign = SigV4Canonicalizer.stringToSign(AMZ_DATE,
                SigV4Canonicalizer.credentialScope(DATE, REGION), canonical);
        return SigV4Canonicalizer.signature("secret/with+chars", DATE, REGION, stringToSign);
    }
}
