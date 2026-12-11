package io.floci.oci.core.auth;

import io.floci.oci.services.identity.CustomerSecretKeyService;
import io.floci.oci.services.identity.LegacyCustomerSecretKeys;
import io.floci.oci.testing.OciRequestSigner;
import io.floci.oci.testing.S3RequestSigner;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.config.EncoderConfig;
import io.restassured.config.RestAssuredConfig;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static io.floci.oci.core.auth.SignedRequests.TENANCY;
import static io.floci.oci.core.auth.SignedRequests.signed;
import static io.floci.oci.core.auth.SignedRequests.signedJson;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * SigV4 on the S3 Compatibility API under {@code signature-verification=strict} with
 * {@code require-signature=true}: a Customer Secret Key created through a signed Identity call signs S3
 * requests, and everything else is an S3 XML error. Shares its profile with
 * {@link SignatureVerificationStrictIntegrationTest}.
 */
@QuarkusTest
@TestProfile(SignatureVerificationStrictIntegrationTest.StrictProfile.class)
class S3CompatSignatureStrictIntegrationTest {

    static final String HOST = "floci-test.compat.objectstorage.us-ashburn-1.localhost.floci.io";
    private static final RestAssuredConfig AS_SIGNED = RestAssuredConfig.config()
            .encoderConfig(EncoderConfig.encoderConfig().appendDefaultContentCharsetToContentTypeIfUndefined(false));

    @Inject
    CustomerSecretKeyService customerSecretKeys;

    private OciRequestSigner bootstrap;
    private String userId;
    private String accessKey;
    private String secret;

    @BeforeEach
    void createCustomerSecretKey() {
        bootstrap = SignatureVerificationStrictIntegrationTest.trustedAs("ocid1.user.oc1..anyone");
        String createUser = "{\"compartmentId\":\"" + TENANCY + "\",\"name\":\"s3-strict-" + System.nanoTime()
                + "\",\"description\":\"s3\"}";
        userId = signedJson(bootstrap, "POST", "/20160918/users", createUser, createUser)
            .when().post("/20160918/users")
            .then().statusCode(200).extract().path("id");
        String createKey = "{\"displayName\":\"s3\"}";
        String keys = "/20160918/users/" + userId + "/customerSecretKeys";
        Response created = signedJson(bootstrap, "POST", keys, createKey, createKey)
            .when().post(keys)
            .then().statusCode(200).extract().response();
        accessKey = created.path("id");
        secret = created.path("key");
    }

    static RequestSpecification s3(S3RequestSigner signer, String method, String pathAndQuery, byte[] body) {
        RequestSpecification request = given().config(AS_SIGNED).urlEncodingEnabled(false).header("Host", HOST);
        for (Map.Entry<String, String> header : signer.headersFor(method, HOST, pathAndQuery, body).entrySet()) {
            request.header(header.getKey(), header.getValue());
        }
        if (body != null) {
            request.contentType("application/octet-stream").body(body);
        }
        return request;
    }

    private static String bucket() {
        return "s3sig-" + System.nanoTime();
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private S3RequestSigner owner() {
        return S3RequestSigner.signedAs(accessKey, secret);
    }

    @Test
    void theRightSecretSignsBucketAndObjectCalls() {
        String bucket = bucket();
        s3(owner(), "PUT", "/" + bucket, null).when().put("/" + bucket).then().statusCode(200);
        s3(owner(), "PUT", "/" + bucket + "/dir/a.txt", bytes("hello")).when().put("/" + bucket + "/dir/a.txt")
            .then().statusCode(200);
        s3(owner(), "GET", "/" + bucket + "/dir/a.txt", null).when().get("/" + bucket + "/dir/a.txt")
            .then().statusCode(200).body(equalTo("hello"));
        s3(owner().inRegion("us-ashburn-1"), "GET", "/" + bucket + "?list-type=2&prefix=dir%2F", null)
            .when().get("/" + bucket + "?list-type=2&prefix=dir%2F")
            .then().statusCode(200).body(containsString("<Key>dir/a.txt</Key>"));
    }

    @Test
    void theSignatureCoversTheRawPathAsSent() {
        String bucket = bucket();
        s3(owner(), "PUT", "/" + bucket, null).when().put("/" + bucket).then().statusCode(200);
        String encoded = "/" + bucket + "/a%20b%2Bc.txt";
        s3(owner(), "PUT", encoded, bytes("raw")).when().put(encoded).then().statusCode(200);
        s3(owner(), "GET", encoded, null).when().get(encoded).then().statusCode(200).body(equalTo("raw"));
    }

    @Test
    void theSecretIsNeverListedOrReturnedByUpdate() {
        String keys = "/20160918/users/" + userId + "/customerSecretKeys";
        String listed = signed(bootstrap, "GET", keys).when().get(keys).then().statusCode(200).extract().asString();
        assertFalse(listed.contains(secret));
        String rename = "{\"displayName\":\"renamed\"}";
        String updated = signedJson(bootstrap, "PUT", keys + "/" + accessKey, rename, rename)
            .when().put(keys + "/" + accessKey)
            .then().statusCode(200).extract().asString();
        assertFalse(updated.contains(secret));
    }

    @Test
    void aWrongSecretIsSignatureDoesNotMatch() {
        Response response = s3(S3RequestSigner.signedAs(accessKey, "wrong"), "GET", "/", null)
            .when().get("/")
            .then()
                .statusCode(403)
                .contentType(containsString("application/xml"))
                .body("Error.Code", equalTo("SignatureDoesNotMatch"))
                .body("Error.Message", equalTo("The request signature we calculated does not match the "
                        + "signature you provided. Check your key and signing method."))
                .body("Error.Resource", equalTo("/"))
                .extract().response();
        String requestId = response.header("x-amz-request-id");
        assertEquals("<?xml version=\"1.0\" encoding=\"UTF-8\"?><Error><Code>SignatureDoesNotMatch</Code>"
                + "<Message>The request signature we calculated does not match the signature you provided. "
                + "Check your key and signing method.</Message><Resource>/</Resource><RequestId>" + requestId
                + "</RequestId></Error>", response.asString());
    }

    @Test
    void anUnknownKeyIsInvalidAccessKeyId() {
        s3(S3RequestSigner.signedAs("0000000000000000000000000000000000000000", "x"), "GET", "/", null)
            .when().get("/")
            .then()
                .statusCode(403)
                .header("x-amz-request-id", notNullValue())
                .body("Error.Code", equalTo("InvalidAccessKeyId"));
    }

    @Test
    void aLegacyKeyIsInvalidAccessKeyIdAndSaysToCreateANewOne() {
        LegacyCustomerSecretKeys.forgetSecret(customerSecretKeys, userId, accessKey);

        s3(owner(), "GET", "/", null)
            .when().get("/")
            .then()
                .statusCode(403)
                .body("Error.Code", equalTo("InvalidAccessKeyId"))
                .body("Error.Message", containsString("Create a new Customer Secret Key"));
    }

    @Test
    void aSkewedClockIsRequestTimeTooSkewed() {
        s3(owner().signedAt(Instant.now().minus(Duration.ofMinutes(20))), "GET", "/", null)
            .when().get("/")
            .then().statusCode(403).body("Error.Code", equalTo("RequestTimeTooSkewed"));
    }

    @Test
    void presignedUrlsVerifyAndExpire() {
        String bucket = bucket();
        s3(owner(), "PUT", "/" + bucket, null).when().put("/" + bucket).then().statusCode(200);
        s3(owner(), "PUT", "/" + bucket + "/k", bytes("presigned")).when().put("/" + bucket + "/k")
            .then().statusCode(200);

        String valid = owner().presignedQuery("GET", HOST, "/" + bucket + "/k", 300);
        given().urlEncodingEnabled(false).header("Host", HOST).when().get(valid)
            .then().statusCode(200).body(equalTo("presigned"));

        String expired = owner().signedAt(Instant.now().minusSeconds(120)).presignedQuery("GET", HOST,
                "/" + bucket + "/k", 60);
        given().urlEncodingEnabled(false).header("Host", HOST).when().get(expired)
            .then().statusCode(403).body("Error.Code", equalTo("AccessDenied"));

        String forged = S3RequestSigner.signedAs(accessKey, "wrong").presignedQuery("GET", HOST, "/" + bucket + "/k", 300);
        given().urlEncodingEnabled(false).header("Host", HOST).when().get(forged)
            .then().statusCode(403).body("Error.Code", equalTo("SignatureDoesNotMatch"));
    }

    @Test
    void aTamperedBodyIsXAmzContentSHA256MismatchAndNothingIsStored() {
        String bucket = bucket();
        s3(owner(), "PUT", "/" + bucket, null).when().put("/" + bucket).then().statusCode(200);
        S3RequestSigner declaresOther = owner().withContentSha256(S3RequestSigner.sha256Hex(bytes("original")));

        s3(declaresOther, "PUT", "/" + bucket + "/k", bytes("tampered")).when().put("/" + bucket + "/k")
            .then()
                .statusCode(400)
                .header("x-amz-request-id", notNullValue())
                .body("Error.Code", equalTo("XAmzContentSHA256Mismatch"));
        s3(owner(), "GET", "/" + bucket + "/k", null).when().get("/" + bucket + "/k")
            .then().statusCode(404).body("Error.Code", equalTo("NoSuchKey"));
    }

    @Test
    void anUnsignedXAmzHeaderIsAccessDeniedAndCannotTurnAnUploadIntoACopy() {
        String bucket = bucket();
        s3(owner(), "PUT", "/" + bucket, null).when().put("/" + bucket).then().statusCode(200);
        s3(owner(), "PUT", "/" + bucket + "/secret", bytes("secret")).when().put("/" + bucket + "/secret")
            .then().statusCode(200);

        s3(owner(), "PUT", "/" + bucket + "/k", bytes("upload"))
                .header("x-amz-copy-source", "/" + bucket + "/secret")
            .when().put("/" + bucket + "/k")
            .then()
                .statusCode(403)
                .body("Error.Code", equalTo("AccessDenied"))
                .body("Error.Message", equalTo("There were headers present in the request which were not signed"))
                .body("Error.HeadersNotSigned", equalTo("x-amz-copy-source"));
        s3(owner(), "GET", "/" + bucket + "/k", null).when().get("/" + bucket + "/k")
            .then().statusCode(404).body("Error.Code", equalTo("NoSuchKey"));
    }

    @Test
    void aRepeatedPresignedParameterIsRefused() {
        String url = owner().presignedQuery("GET", HOST, "/", 60);
        given().urlEncodingEnabled(false).header("Host", HOST).when().get(url + "&X-Amz-Expires=604800")
            .then().statusCode(400).body("Error.Code", equalTo("AuthorizationQueryParametersError"));
    }

    @Test
    void anAuthorizationHeaderWithAPresignedQueryIsInvalidArgument() {
        String url = owner().presignedQuery("GET", HOST, "/", 60);
        Map<String, String> header = owner().headersFor("GET", HOST, "/", null);
        given().urlEncodingEnabled(false).header("Host", HOST).header("Authorization", header.get("Authorization"))
            .when().get(url)
            .then()
                .statusCode(400)
                .header("x-amz-request-id", notNullValue())
                .body("Error.Code", equalTo("InvalidArgument"))
                .body("Error.Message", startsWith("Only one auth mechanism allowed"))
                .body("Error.ArgumentName", equalTo("Authorization"));
    }

    @Test
    void anOciOrBlankAuthorizationHeaderWithAPresignedQueryIsInvalidArgumentToo() {
        String url = owner().presignedQuery("GET", HOST, "/", 60);
        signed(bootstrap, "GET", url).header("Host", HOST).urlEncodingEnabled(false)
            .when().get(url)
            .then()
                .statusCode(400)
                .header("x-amz-request-id", notNullValue())
                .body("Error.Code", equalTo("InvalidArgument"))
                .body("Error.ArgumentName", equalTo("Authorization"));
        given().urlEncodingEnabled(false).header("Host", HOST).header("Authorization", "")
            .when().get(url)
            .then().statusCode(400).body("Error.Code", equalTo("InvalidArgument"));
    }

    @Test
    void aPresignedUrlCannotDeclareASignedStreamingPayload() {
        String bucket = bucket();
        s3(owner(), "PUT", "/" + bucket, null).when().put("/" + bucket).then().statusCode(200);
        for (String streaming : List.of("STREAMING-AWS4-HMAC-SHA256-PAYLOAD",
                "STREAMING-AWS4-HMAC-SHA256-PAYLOAD-TRAILER")) {
            String url = owner().presignedQuery("PUT", HOST, "/" + bucket + "/k", 300, streaming);
            given().config(AS_SIGNED).urlEncodingEnabled(false).header("Host", HOST)
                    .contentType("application/octet-stream").body(bytes("0\r\n\r\n"))
                .when().put(url)
                .then()
                    .statusCode(400)
                    .body("Error.Code", equalTo("InvalidRequest"))
                    .body("Error.Message", startsWith("A presigned request cannot carry a signed streaming payload"));
        }
        s3(owner(), "GET", "/" + bucket + "/k", null).when().get("/" + bucket + "/k").then().statusCode(404);
    }

    @Test
    void xmlAndBodylessWritesAreHeldToTheirChunkSignatures() {
        String bucket = bucket();
        S3RequestSigner streaming = owner().withContentSha256("STREAMING-AWS4-HMAC-SHA256-PAYLOAD");

        String create = "/" + bucket;
        Map<String, String> createHeaders = streaming.headersFor("PUT", HOST, create, null,
                Map.of("content-encoding", "aws-chunked"));
        given().config(AS_SIGNED).urlEncodingEnabled(false).header("Host", HOST).headers(createHeaders)
                .header("Content-Encoding", "aws-chunked")
                .contentType("application/octet-stream").body(tamperedLastByte(owner().awsChunkedBody(createHeaders,
                        List.of(bytes("<CreateBucketConfiguration/>")))))
            .when().put(create)
            .then().statusCode(403).body("Error.Code", equalTo("SignatureDoesNotMatch"));
        s3(owner(), "HEAD", create, null).when().head(create).then().statusCode(404);

        s3(owner(), "PUT", create, null).when().put(create).then().statusCode(200);
        s3(owner(), "PUT", create + "/keep", bytes("kept")).when().put(create + "/keep").then().statusCode(200);
        String delete = create + "?delete=";
        Map<String, String> deleteHeaders = streaming.headersFor("POST", HOST, delete, null,
                Map.of("content-encoding", "aws-chunked"));
        byte[] deleteBody = owner().awsChunkedBody(deleteHeaders,
                List.of(bytes("<Delete><Object><Key>keep</Key></Object></Delete>")));
        given().config(AS_SIGNED).urlEncodingEnabled(false).header("Host", HOST).headers(deleteHeaders)
                .header("Content-Encoding", "aws-chunked")
                .contentType("application/xml").body(tamperedLastByte(deleteBody))
            .when().post(delete)
            .then().statusCode(403).body("Error.Code", equalTo("SignatureDoesNotMatch"));
        s3(owner(), "GET", create + "/keep", null).when().get(create + "/keep")
            .then().statusCode(200).body(equalTo("kept"));

        Map<String, String> verified = streaming.headersFor("POST", HOST, delete, null,
                Map.of("content-encoding", "aws-chunked"));
        given().config(AS_SIGNED).urlEncodingEnabled(false).header("Host", HOST).headers(verified)
                .header("Content-Encoding", "aws-chunked")
                .contentType("application/xml").body(owner().awsChunkedBody(verified,
                        List.of(bytes("<Delete><Object><Key>keep</Key></Object></Delete>"))))
            .when().post(delete)
            .then().statusCode(200).body(containsString("<Key>keep</Key>"));
        s3(owner(), "GET", create + "/keep", null).when().get(create + "/keep").then().statusCode(404);
    }

    /** {@code body} with the last data byte of its first chunk changed, so that chunk's signature fails. */
    private static byte[] tamperedLastByte(byte[] body) {
        byte[] tampered = body.clone();
        int dataEnd = new String(tampered, StandardCharsets.ISO_8859_1).indexOf("\r\n0;chunk-signature=");
        tampered[dataEnd - 1] ^= 1;
        return tampered;
    }

    @Test
    void aStreamingUploadIsHeldToItsChunkSignatures() {
        String bucket = bucket();
        s3(owner(), "PUT", "/" + bucket, null).when().put("/" + bucket).then().statusCode(200);
        List<byte[]> chunks = List.of(bytes("hello, "), bytes("chunked world"));
        S3RequestSigner streaming = owner().withContentSha256("STREAMING-AWS4-HMAC-SHA256-PAYLOAD");

        Map<String, String> good = streaming.headersFor("PUT", HOST, "/" + bucket + "/good", null,
                Map.of("content-encoding", "aws-chunked", "x-amz-decoded-content-length", "20"));
        given().config(AS_SIGNED).urlEncodingEnabled(false).header("Host", HOST).headers(good)
                .header("Content-Encoding", "aws-chunked").header("x-amz-decoded-content-length", "20")
                .contentType("application/octet-stream").body(owner().awsChunkedBody(good, chunks))
            .when().put("/" + bucket + "/good")
            .then().statusCode(200);
        s3(owner(), "GET", "/" + bucket + "/good", null).when().get("/" + bucket + "/good")
            .then().statusCode(200).body(equalTo("hello, chunked world"));

        Map<String, String> bad = streaming.headersFor("PUT", HOST, "/" + bucket + "/bad", null,
                Map.of("content-encoding", "aws-chunked", "x-amz-decoded-content-length", "20"));
        byte[] tampered = owner().awsChunkedBody(bad, chunks);
        int at = new String(tampered, StandardCharsets.ISO_8859_1).indexOf("chunked world");
        tampered[at] = 'C';
        given().config(AS_SIGNED).urlEncodingEnabled(false).header("Host", HOST).headers(bad)
                .header("Content-Encoding", "aws-chunked").header("x-amz-decoded-content-length", "20")
                .contentType("application/octet-stream").body(tampered)
            .when().put("/" + bucket + "/bad")
            .then()
                .statusCode(403)
                .header("x-amz-request-id", notNullValue())
                .body("Error.Code", equalTo("SignatureDoesNotMatch"))
                .body("Error.Resource", equalTo("/" + bucket + "/bad"));
        s3(owner(), "GET", "/" + bucket + "/bad", null).when().get("/" + bucket + "/bad")
            .then().statusCode(404).body("Error.Code", equalTo("NoSuchKey"));
    }

    @Test
    void aPresignedUploadIsHeldToTheDigestInItsQuery() {
        String bucket = bucket();
        s3(owner(), "PUT", "/" + bucket, null).when().put("/" + bucket).then().statusCode(200);
        String url = owner().presignedQuery("PUT", HOST, "/" + bucket + "/k", 300,
                S3RequestSigner.sha256Hex(bytes("original")));

        given().config(AS_SIGNED).urlEncodingEnabled(false).header("Host", HOST)
                .contentType("application/octet-stream").body(bytes("tampered"))
            .when().put(url)
            .then().statusCode(400).body("Error.Code", equalTo("XAmzContentSHA256Mismatch"));
        s3(owner(), "GET", "/" + bucket + "/k", null).when().get("/" + bucket + "/k")
            .then().statusCode(404);
        given().config(AS_SIGNED).urlEncodingEnabled(false).header("Host", HOST)
                .contentType("application/octet-stream").body(bytes("original"))
            .when().put(url)
            .then().statusCode(200);
    }

    @Test
    void writesThatIgnoreTheBodyStillCheckItsDigest() {
        String bucket = bucket();
        S3RequestSigner declaresOther = owner().withContentSha256(S3RequestSigner.sha256Hex(bytes("original")));

        s3(declaresOther, "PUT", "/" + bucket, bytes("<CreateBucketConfiguration/>")).when().put("/" + bucket)
            .then().statusCode(400).body("Error.Code", equalTo("XAmzContentSHA256Mismatch"));
        s3(owner(), "HEAD", "/" + bucket, null).when().head("/" + bucket).then().statusCode(404);

        s3(owner(), "PUT", "/" + bucket, null).when().put("/" + bucket).then().statusCode(200);
        s3(owner(), "PUT", "/" + bucket + "/src", bytes("source")).when().put("/" + bucket + "/src")
            .then().statusCode(200);
        s3(declaresOther, "POST", "/" + bucket + "/k?uploads=", bytes("tampered")).when().post("/" + bucket + "/k?uploads=")
            .then().statusCode(400).body("Error.Code", equalTo("XAmzContentSHA256Mismatch"));
        s3(owner(), "GET", "/" + bucket + "?uploads=", null).when().get("/" + bucket + "?uploads=")
            .then().statusCode(200).body(not(containsString("<Key>k</Key>")));

        Map<String, String> copy = declaresOther.headersFor("PUT", HOST, "/" + bucket + "/copy", bytes("tampered"),
                Map.of("x-amz-copy-source", "/" + bucket + "/src"));
        given().config(AS_SIGNED).urlEncodingEnabled(false).header("Host", HOST).headers(copy)
                .header("x-amz-copy-source", "/" + bucket + "/src")
                .contentType("application/octet-stream").body(bytes("tampered"))
            .when().put("/" + bucket + "/copy")
            .then().statusCode(400).body("Error.Code", equalTo("XAmzContentSHA256Mismatch"));
        s3(owner(), "GET", "/" + bucket + "/copy", null).when().get("/" + bucket + "/copy")
            .then().statusCode(404);
    }

    @Test
    void theInternalRootIsHeldToSigV4Too() {
        given().when().get("/_s3compat/floci-test")
            .then()
                .statusCode(403)
                .contentType(containsString("application/xml"))
                .body("Error.Code", equalTo("AccessDenied"));
        Map<String, String> forged = S3RequestSigner.signedAs(accessKey, "wrong")
                .headersFor("GET", "localhost", "/_s3compat/floci-test", null);
        given().urlEncodingEnabled(false).headers(forged).when().get("/_s3compat/floci-test")
            .then().statusCode(403).body("Error.Code", equalTo("SignatureDoesNotMatch"));
    }

    @Test
    void aPreflightForAPresignedUploadIsAnsweredWithoutVerifyingItsQuery() {
        String url = owner().presignedQuery("PUT", HOST, "/" + bucket() + "/k", 300);
        given().urlEncodingEnabled(false).header("Host", HOST)
                .header("Origin", "http://app.example").header("Access-Control-Request-Method", "PUT")
            .when().options(url)
            .then()
                .statusCode(204)
                .header("Access-Control-Allow-Origin", equalTo("http://app.example"));
    }

    @Test
    void aPreflightThatCarriesAnAuthorizationHeaderIsStillVerified() {
        s3(S3RequestSigner.signedAs("0000000000000000000000000000000000000000", "x"), "OPTIONS", "/", null)
                .header("Origin", "http://app.example").header("Access-Control-Request-Method", "GET")
            .when().options("/")
            .then().statusCode(403).body("Error.Code", equalTo("InvalidAccessKeyId"));
    }

    @Test
    void anUnsignedRequestIsAccessDenied() {
        given().header("Host", HOST).when().get("/")
            .then()
                .statusCode(403)
                .contentType(containsString("application/xml"))
                .header("x-amz-request-id", notNullValue())
                .body("Error.Code", equalTo("AccessDenied"))
                .body("Error.Message", equalTo("Access Denied"));
    }

    @Test
    void nativeRoutesKeepTheirOciSignatureRules() {
        String target = "/n/floci-test/b?compartmentId=" + TENANCY;
        given().when().get(target)
            .then().statusCode(401).body("code", equalTo("NotAuthenticated"));
        Map<String, String> sigV4 = owner().headersFor("GET", "localhost", target, null);
        given().urlEncodingEnabled(false).headers(sigV4).when().get(target)
            .then().statusCode(401).body("code", equalTo("NotAuthenticated"));
        signed(bootstrap, "GET", target).when().get(target).then().statusCode(200);
    }
}
