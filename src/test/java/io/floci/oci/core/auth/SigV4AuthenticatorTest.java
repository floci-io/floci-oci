package io.floci.oci.core.auth;

import io.floci.oci.config.EmulatorConfig.SignatureVerificationMode;
import io.floci.oci.core.auth.AccessKeyResolver.ResolvedAccessKey;
import io.floci.oci.testing.S3RequestSigner;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.*;

class SigV4AuthenticatorTest {

    private static final Instant NOW = Instant.parse("2026-12-06T12:00:00Z");
    private static final String HOST = "floci-test.compat.objectstorage.us-ashburn-1.localhost.floci.io";
    private static final String KEY = "0123456789abcdef0123456789abcdef01234567";
    private static final String LEGACY = "legacy0000000000000000000000000000000000";
    private static final String SECRET = "c2VjcmV0LXNlY3JldC1zZWNyZXQtc2VjcmV0LXNl";
    private static final AuthContext OWNER = AuthContext.unknown("ocid1.tenancy.oc1..t", "ocid1.user.oc1..u");
    private static final byte[] BODY = "hello".getBytes(StandardCharsets.UTF_8);

    private static SigV4Authenticator authenticator(SignatureVerificationMode mode) {
        return new SigV4Authenticator(mode, accessKey -> switch (accessKey) {
            case KEY -> Optional.of(new ResolvedAccessKey(OWNER, SECRET));
            case LEGACY -> Optional.of(new ResolvedAccessKey(OWNER, null));
            default -> Optional.empty();
        }, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private static S3RequestSigner signer(String accessKey, String secret) {
        return S3RequestSigner.signedAs(accessKey, secret).signedAt(NOW);
    }

    private static SigV4Authenticator.S3Request headerSigned(S3RequestSigner signer, String path, byte[] body) {
        Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        headers.putAll(signer.headersFor("PUT", HOST, path, body));
        headers.put("Host", HOST);
        URI uri = URI.create(path);
        return new SigV4Authenticator.S3Request("PUT", uri.getRawPath(), uri.getRawQuery(), headers::get,
                name -> null, headers.keySet());
    }

    private static SigV4Authenticator.S3Request presigned(String pathAndQuery) {
        URI uri = URI.create(pathAndQuery);
        Map<String, String> query = new TreeMap<>();
        for (String pair : uri.getRawQuery().split("&")) {
            String[] parts = pair.split("=", 2);
            query.put(parts[0], URLDecoder.decode(parts[1], StandardCharsets.UTF_8));
        }
        Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        headers.put("Host", HOST);
        return new SigV4Authenticator.S3Request("GET", uri.getRawPath(), uri.getRawQuery(), headers::get, query::get,
                headers.keySet());
    }

    private static SigV4Authenticator.S3Request withHeader(SigV4Authenticator.S3Request request, String name,
                                                            String value) {
        Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (String present : request.headerNames()) {
            headers.put(present, request.header().apply(present));
        }
        headers.put(name, value);
        return new SigV4Authenticator.S3Request(request.method(), request.rawPath(), request.rawQuery(), headers::get,
                request.queryParameter(), headers.keySet());
    }

    private static void assertRejected(SigV4Authenticator.Outcome outcome, int status, String code) {
        assertTrue(outcome.isRejected(), "expected " + code);
        assertEquals(status, outcome.rejection().status());
        assertEquals(code, outcome.rejection().code());
    }

    @Test
    void off_acceptsAnySignatureForItsOwner() {
        SigV4Authenticator.Outcome outcome = authenticator(SignatureVerificationMode.OFF)
                .authenticate(headerSigned(signer(KEY, "wrong"), "/b/k", BODY));

        assertFalse(outcome.isRejected());
        assertEquals(OWNER, outcome.caller());
        assertFalse(outcome.caller().verified());
    }

    @Test
    void noCredentials_isAnonymousInEveryMode() {
        for (SignatureVerificationMode mode : SignatureVerificationMode.values()) {
            SigV4Authenticator.Outcome outcome = authenticator(mode).authenticate(
                    new SigV4Authenticator.S3Request("GET", "/b", null, name -> null, name -> null));
            assertTrue(outcome.anonymous(), mode.name());
            assertFalse(outcome.isRejected(), mode.name());
        }
    }

    @Test
    void credentialsThatNameNoKey_areAnonymousWhenTheModeDoesNotVerify() {
        Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        headers.put("Authorization", "x");
        Map<String, String> query = Map.of("X-Amz-Algorithm", "foo");
        for (SignatureVerificationMode mode : new SignatureVerificationMode[]{SignatureVerificationMode.OFF,
                SignatureVerificationMode.KNOWN_KEYS}) {
            assertTrue(authenticator(mode).authenticate(new SigV4Authenticator.S3Request("GET", "/b", null,
                    headers::get, name -> null, headers.keySet())).anonymous(), mode.name());
            assertTrue(authenticator(mode).authenticate(new SigV4Authenticator.S3Request("GET", "/b",
                    "X-Amz-Algorithm=foo", name -> null, query::get, Set.of())).anonymous(), mode.name());
        }
        assertRejected(authenticator(SignatureVerificationMode.STRICT).authenticate(new SigV4Authenticator.S3Request(
                "GET", "/b", null, headers::get, name -> null, headers.keySet())), 400, "AuthorizationHeaderMalformed");
    }

    @Test
    void strict_refusesAnXAmzHeaderLeftOutOfTheSignature() {
        SigV4Authenticator authenticator = authenticator(SignatureVerificationMode.STRICT);
        SigV4Authenticator.S3Request signed = headerSigned(signer(KEY, SECRET), "/b/k", BODY);

        SigV4Authenticator.Outcome copy = authenticator.authenticate(
                withHeader(signed, "x-amz-copy-source", "/other/secret.txt"));
        assertRejected(copy, 403, "AccessDenied");
        assertEquals("There were headers present in the request which were not signed", copy.rejection().message());
        assertEquals(Map.of("HeadersNotSigned", "x-amz-copy-source"), copy.rejection().extra());
        assertEquals(Map.of("HeadersNotSigned", "x-amz-copy-source, x-amz-meta-a"), authenticator.authenticate(
                withHeader(withHeader(signed, "x-amz-meta-a", "b"), "x-amz-copy-source", "/o/s")).rejection().extra());

        assertRejected(authenticator.authenticate(withHeader(presigned(signer(KEY, SECRET)
                .presignedQuery("GET", HOST, "/b/k", 300)), "x-amz-meta-a", "b")), 403, "AccessDenied");
        assertFalse(authenticator.authenticate(withHeader(signed, "x-amzn-trace-id", "Root=1")).isRejected());
        assertFalse(authenticator.authenticate(withHeader(signed, "Content-Type", "text/plain")).isRejected());
    }

    @Test
    void anAuthorizationHeaderWithAPresignedQueryIsInvalidArgumentUnlessOff() {
        String url = signer(KEY, SECRET).presignedQuery("GET", HOST, "/b/k", 60);
        SigV4Authenticator.S3Request both = withHeader(presigned(url), "Authorization",
                "AWS4-HMAC-SHA256 Credential=" + KEY + "/20261206/us-east-1/s3/aws4_request, "
                        + "SignedHeaders=host, Signature=00");

        for (SignatureVerificationMode mode : List.of(SignatureVerificationMode.KNOWN_KEYS,
                SignatureVerificationMode.STRICT)) {
            SigV4Authenticator.Outcome outcome = authenticator(mode).authenticate(both);
            assertRejected(outcome, 400, "InvalidArgument");
            assertEquals("Only one auth mechanism allowed; only the X-Amz-Algorithm query parameter, Signature "
                    + "query string parameter or the Authorization header should be specified",
                    outcome.rejection().message());
            assertEquals(Map.of("ArgumentName", "Authorization"), outcome.rejection().extra());
        }
        assertFalse(authenticator(SignatureVerificationMode.OFF).authenticate(both).isRejected());
    }

    @Test
    void aBlankAuthorizationHeaderWithAPresignedQueryIsInvalidArgumentToo() {
        String url = signer(KEY, SECRET).presignedQuery("GET", HOST, "/b/k", 60);
        SigV4Authenticator.S3Request both = withHeader(presigned(url), "Authorization", "");
        assertRejected(authenticator(SignatureVerificationMode.STRICT).authenticate(both), 400, "InvalidArgument");
        assertTrue(authenticator(SignatureVerificationMode.OFF).mixedAuthRejection(both).isEmpty());
        assertTrue(authenticator(SignatureVerificationMode.STRICT).mixedAuthRejection(presigned(url)).isEmpty());
    }

    @Test
    void strict_refusesAPresignedSignedStreamingPayload() {
        for (String streaming : List.of(ChunkSigning.STREAMING_PAYLOAD, ChunkSigning.STREAMING_PAYLOAD_TRAILER)) {
            String url = signer(KEY, SECRET).presignedQuery("GET", HOST, "/b/k", 60, streaming);
            assertRejected(authenticator(SignatureVerificationMode.STRICT).authenticate(presigned(url)), 400,
                    "InvalidRequest");
        }
        String unsigned = signer(KEY, SECRET).presignedQuery("GET", HOST, "/b/k", 60, "UNSIGNED-PAYLOAD");
        assertFalse(authenticator(SignatureVerificationMode.STRICT).authenticate(presigned(unsigned)).isRejected());
    }

    /** The seed of AWS's chunked upload example (S3 developer guide, sigv4-streaming, Example: PUT Object). */
    @Test
    void aVerifiedStreamingUploadCarriesItsChunkSigning() {
        String awsKey = "AKIAIOSFODNN7EXAMPLE";
        SigV4Authenticator authenticator = new SigV4Authenticator(SignatureVerificationMode.STRICT,
                accessKey -> awsKey.equals(accessKey)
                        ? Optional.of(new ResolvedAccessKey(OWNER, "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY"))
                        : Optional.empty(),
                Clock.fixed(Instant.parse("2013-05-24T00:00:00Z"), ZoneOffset.UTC));
        Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        headers.put("Host", "s3.amazonaws.com");
        headers.put("x-amz-date", "20130524T000000Z");
        headers.put("x-amz-storage-class", "REDUCED_REDUNDANCY");
        headers.put("x-amz-content-sha256", "STREAMING-AWS4-HMAC-SHA256-PAYLOAD");
        headers.put("Content-Encoding", "aws-chunked");
        headers.put("x-amz-decoded-content-length", "66560");
        headers.put("Content-Length", "66824");
        headers.put("Authorization", "AWS4-HMAC-SHA256 Credential=AKIAIOSFODNN7EXAMPLE/20130524/us-east-1/s3/"
                + "aws4_request,SignedHeaders=content-encoding;content-length;host;x-amz-content-sha256;x-amz-date;"
                + "x-amz-decoded-content-length;x-amz-storage-class,"
                + "Signature=4f232c4386841ef735655705268965c44a0e4690baa4adea153f7db9fa80a0a9");

        SigV4Authenticator.Outcome outcome = authenticator.authenticate(new SigV4Authenticator.S3Request("PUT",
                "/examplebucket/chunkObject.txt", null, headers::get, name -> null, headers.keySet()));

        assertFalse(outcome.isRejected());
        ChunkSigning signing = outcome.chunkSigningIfAny().orElseThrow();
        assertEquals("4f232c4386841ef735655705268965c44a0e4690baa4adea153f7db9fa80a0a9", signing.seedSignature());
        assertFalse(signing.trailer());
        assertEquals("ad80c730a21e5b8d04586a2213dd63b9a0e99e0e2307b0ade35a65485a288648", signing.chunkSignature(
                signing.seedSignature(), "bf718b6f653bebc184e1479f1935b8da974d701b893afcf49e701f3e2f9f9c5a"));
    }

    @Test
    void onlyAHeaderSignedStreamingUploadCarriesChunkSigning() {
        SigV4Authenticator authenticator = authenticator(SignatureVerificationMode.STRICT);
        assertTrue(authenticator.authenticate(headerSigned(signer(KEY, SECRET), "/b/k", BODY))
                .chunkSigningIfAny().isEmpty());
        assertTrue(authenticator(SignatureVerificationMode.OFF).authenticate(headerSigned(signer(KEY, SECRET),
                "/b/k", BODY)).chunkSigningIfAny().isEmpty());
    }

    @Test
    void strict_refusesARepeatedPresignedParameter() {
        String url = signer(KEY, SECRET).presignedQuery("GET", HOST, "/b/k", 60);

        assertRejected(authenticator(SignatureVerificationMode.STRICT).authenticate(presigned(url + "&X-Amz-Expires=604800")),
                400, "AuthorizationQueryParametersError");
        assertRejected(authenticator(SignatureVerificationMode.STRICT).authenticate(presigned(
                url.replace("X-Amz-Expires=60", "X-Amz-Expires=604800&X-Amz-Expires=60"))),
                400, "AuthorizationQueryParametersError");
    }

    @Test
    void knownKeys_verifiesAKeyWithASecret() {
        SigV4Authenticator authenticator = authenticator(SignatureVerificationMode.KNOWN_KEYS);

        SigV4Authenticator.Outcome good = authenticator.authenticate(headerSigned(signer(KEY, SECRET), "/b/k", BODY));
        assertFalse(good.isRejected());
        assertTrue(good.caller().verified());
        assertEquals(OWNER.tenancyId(), good.caller().tenancyId());

        assertRejected(authenticator.authenticate(headerSigned(signer(KEY, "wrong"), "/b/k", BODY)),
                403, "SignatureDoesNotMatch");
    }

    @Test
    void knownKeys_letsUnknownAndLegacyKeysThroughUnverified() {
        SigV4Authenticator authenticator = authenticator(SignatureVerificationMode.KNOWN_KEYS);

        SigV4Authenticator.Outcome unknown = authenticator.authenticate(
                headerSigned(signer("nobody", "x"), "/b/k", BODY));
        assertFalse(unknown.isRejected());
        assertNull(unknown.caller());

        SigV4Authenticator.Outcome legacy = authenticator.authenticate(headerSigned(signer(LEGACY, "x"), "/b/k", BODY));
        assertFalse(legacy.isRejected());
        assertEquals(OWNER, legacy.caller());
    }

    @Test
    void strict_rejectsUnknownAndLegacyKeys() {
        SigV4Authenticator authenticator = authenticator(SignatureVerificationMode.STRICT);

        assertRejected(authenticator.authenticate(headerSigned(signer("nobody", "x"), "/b/k", BODY)),
                403, "InvalidAccessKeyId");
        SigV4Authenticator.Outcome legacy = authenticator.authenticate(headerSigned(signer(LEGACY, "x"), "/b/k", BODY));
        assertRejected(legacy, 403, "InvalidAccessKeyId");
        assertTrue(legacy.rejection().message().contains("Create a new Customer Secret Key"));
    }

    @Test
    void strict_verifiesTheQueryAndAnyScopeRegion() {
        SigV4Authenticator authenticator = authenticator(SignatureVerificationMode.STRICT);

        assertFalse(authenticator.authenticate(headerSigned(signer(KEY, SECRET).inRegion("us-ashburn-1"),
                "/b/k?uploadId=a%2Bb&partNumber=2", BODY)).isRejected());

        SigV4Authenticator.S3Request signed = headerSigned(signer(KEY, SECRET), "/b/k?partNumber=2", BODY);
        SigV4Authenticator.S3Request tampered = new SigV4Authenticator.S3Request(signed.method(), signed.rawPath(),
                "partNumber=3", signed.header(), signed.queryParameter());
        assertRejected(authenticator.authenticate(tampered), 403, "SignatureDoesNotMatch");
    }

    @Test
    void strict_rejectsASkewedClock() {
        SigV4Authenticator authenticator = authenticator(SignatureVerificationMode.STRICT);

        assertFalse(authenticator.authenticate(headerSigned(signer(KEY, SECRET).signedAt(NOW.minus(Duration.ofMinutes(14))),
                "/b/k", BODY)).isRejected());
        assertRejected(authenticator.authenticate(headerSigned(
                signer(KEY, SECRET).signedAt(NOW.minus(Duration.ofMinutes(16))), "/b/k", BODY)),
                403, "RequestTimeTooSkewed");
        assertRejected(authenticator.authenticate(headerSigned(
                signer(KEY, SECRET).signedAt(NOW.plus(Duration.ofMinutes(16))), "/b/k", BODY)),
                403, "RequestTimeTooSkewed");
    }

    @Test
    void strict_rejectsMalformedHeaders() {
        SigV4Authenticator authenticator = authenticator(SignatureVerificationMode.STRICT);
        Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        headers.put("Host", HOST);
        headers.put("x-amz-date", "20261206T120000Z");
        headers.put("x-amz-content-sha256", "UNSIGNED-PAYLOAD");

        headers.put("Authorization", "AWS " + KEY + ":c2ln");
        assertRejected(authenticator.authenticate(request(headers)), 400, "AuthorizationHeaderMalformed");

        headers.put("Authorization", "AWS4-HMAC-SHA256 Credential=" + KEY + "/20261206/us-east-1/s3/aws4_request");
        assertRejected(authenticator.authenticate(request(headers)), 400, "AuthorizationHeaderMalformed");

        headers.put("Authorization", "AWS4-HMAC-SHA256 Credential=" + KEY + "/20261206/us-east-1/iam/aws4_request, "
                + "SignedHeaders=host, Signature=00");
        assertRejected(authenticator.authenticate(request(headers)), 400, "AuthorizationHeaderMalformed");

        headers.put("Authorization", "AWS4-HMAC-SHA256 Credential=" + KEY + "/20261206/us-east-1/s3/aws4_request, "
                + "SignedHeaders=host;x-amz-date, Signature=00");
        headers.remove("x-amz-content-sha256");
        assertRejected(authenticator.authenticate(request(headers)), 400, "InvalidRequest");

        headers.remove("x-amz-date");
        assertRejected(authenticator.authenticate(request(headers)), 403, "AccessDenied");
    }

    private static SigV4Authenticator.S3Request request(Map<String, String> headers) {
        return new SigV4Authenticator.S3Request("GET", "/b", null, headers::get, name -> null);
    }

    @Test
    void strict_requiresHostToBeSigned() {
        SigV4Authenticator.S3Request signed = headerSigned(signer(KEY, SECRET), "/b/k", BODY);
        String authorization = signed.header().apply("Authorization")
                .replace("SignedHeaders=host;", "SignedHeaders=");

        SigV4Authenticator.Outcome outcome = authenticator(SignatureVerificationMode.STRICT).authenticate(
                new SigV4Authenticator.S3Request("PUT", "/b/k", null,
                        name -> "Authorization".equalsIgnoreCase(name) ? authorization : signed.header().apply(name),
                        name -> null));

        assertRejected(outcome, 403, "SignatureDoesNotMatch");
    }

    @Test
    void presigned_validExpiredAndOutOfRange() {
        SigV4Authenticator authenticator = authenticator(SignatureVerificationMode.STRICT);

        SigV4Authenticator.Outcome valid = authenticator.authenticate(
                presigned(signer(KEY, SECRET).presignedQuery("GET", HOST, "/b/k", 300)));
        assertFalse(valid.isRejected(), () -> String.valueOf(valid.rejection()));
        assertTrue(valid.caller().verified());

        assertRejected(authenticator.authenticate(presigned(signer(KEY, SECRET)
                .signedAt(NOW.minusSeconds(301)).presignedQuery("GET", HOST, "/b/k", 300))), 403, "AccessDenied");
        assertRejected(authenticator.authenticate(presigned(signer(KEY, SECRET)
                .presignedQuery("GET", HOST, "/b/k", 604801))), 400, "AuthorizationQueryParametersError");
        assertRejected(authenticator.authenticate(presigned(signer(KEY, SECRET)
                .presignedQuery("GET", HOST, "/b/k", 0))), 400, "AuthorizationQueryParametersError");
        assertRejected(authenticator.authenticate(presigned(signer(KEY, "wrong")
                .presignedQuery("GET", HOST, "/b/k", 300))), 403, "SignatureDoesNotMatch");
    }

    @Test
    void messagesNeverRepeatTheSignature() {
        S3RequestSigner wrong = signer(KEY, "wrong");
        SigV4Authenticator.S3Request request = headerSigned(wrong, "/b/k", BODY);
        String authorization = request.header().apply("Authorization");
        String signature = authorization.substring(authorization.indexOf("Signature=") + "Signature=".length());

        SigV4Authenticator.Outcome outcome = authenticator(SignatureVerificationMode.STRICT).authenticate(request);

        assertFalse(outcome.rejection().message().contains(signature));
        assertFalse(outcome.rejection().message().contains(SECRET));
    }
}
