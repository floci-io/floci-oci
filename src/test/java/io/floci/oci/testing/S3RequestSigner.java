package io.floci.oci.testing;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * Signs an Amazon S3 Compatibility API request with SigV4 the way an AWS SDK does, written apart from
 * the code under test so a test checks the verifier against real signatures, not against itself.
 * Ported from floci-aws {@code testutil/S3RequestSigner}, without session tokens.
 *
 * <p>{@link #headersFor} gives the headers of a header-signed request: the signature covers the
 * method, the raw path, the canonical query, {@code host}, {@code x-amz-content-sha256} and
 * {@code x-amz-date}, the content hash being the SHA-256 of the body. {@link #presignedQuery} signs a
 * presigned URL instead. The {@code with*} methods return a copy that deliberately deviates, for the
 * rejection cases.
 */
public final class S3RequestSigner {

    private static final String ALGORITHM = "AWS4-HMAC-SHA256";
    private static final String SERVICE = "s3";
    private static final DateTimeFormatter AMZ_DATE =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);

    private final String accessKeyId;
    private final String secretKey;
    private final String region;
    private final Instant signedAt;
    private final String contentSha256Override;

    private S3RequestSigner(String accessKeyId, String secretKey, String region, Instant signedAt,
                            String contentSha256Override) {
        this.accessKeyId = accessKeyId;
        this.secretKey = secretKey;
        this.region = region;
        this.signedAt = signedAt;
        this.contentSha256Override = contentSha256Override;
    }

    /** Signs with {@code us-east-1} in the scope, as OCI lets S3 clients do. */
    public static S3RequestSigner signedAs(String accessKeyId, String secretKey) {
        return new S3RequestSigner(accessKeyId, secretKey, "us-east-1", null, null);
    }

    /** Signs as of a fixed instant instead of now; used to trip the clock-skew window. */
    public S3RequestSigner signedAt(Instant instant) {
        return new S3RequestSigner(accessKeyId, secretKey, region, instant, contentSha256Override);
    }

    /** Declares and signs {@code contentSha256} whatever body is sent, so the signature verifies but the body does not. */
    public S3RequestSigner withContentSha256(String contentSha256) {
        return new S3RequestSigner(accessKeyId, secretKey, region, signedAt, contentSha256);
    }

    public S3RequestSigner inRegion(String region) {
        return new S3RequestSigner(accessKeyId, secretKey, region, signedAt, contentSha256Override);
    }

    /**
     * The headers of a request signed over {@code host} (sent as the {@code Host} header),
     * {@code x-amz-content-sha256} and {@code x-amz-date}: {@code Authorization}, {@code x-amz-date}
     * and {@code x-amz-content-sha256}.
     */
    public Map<String, String> headersFor(String method, String host, String pathAndQuery, byte[] body) {
        return headersFor(method, host, pathAndQuery, body, Map.of());
    }

    /**
     * As {@link #headersFor(String, String, String, byte[])}, also signing {@code extra} (lowercase names),
     * which the caller sends as they are.
     */
    public Map<String, String> headersFor(String method, String host, String pathAndQuery, byte[] body,
                                          Map<String, String> extra) {
        URI uri = URI.create(pathAndQuery);
        Instant at = signedAt != null ? signedAt : Instant.now();
        String amzDate = AMZ_DATE.format(at);
        String scopeDate = amzDate.substring(0, 8);
        String contentSha256 = contentSha256Override != null ? contentSha256Override
                : sha256Hex(body == null ? new byte[0] : body);
        Map<String, String> signed = new TreeMap<>(extra);
        signed.put("host", host);
        signed.put("x-amz-content-sha256", contentSha256);
        signed.put("x-amz-date", amzDate);
        String signedHeaders = String.join(";", signed.keySet());
        String canonicalHeaders = signed.entrySet().stream()
                .map(header -> header.getKey() + ":" + header.getValue().trim() + "\n")
                .collect(Collectors.joining());
        String canonicalRequest = method + "\n"
                + rawPath(uri) + "\n"
                + canonicalQueryString(uri.getRawQuery()) + "\n"
                + canonicalHeaders + "\n"
                + signedHeaders + "\n"
                + contentSha256;
        String credentialScope = scopeDate + "/" + region + "/" + SERVICE + "/aws4_request";
        String signature = sign(scopeDate, amzDate, credentialScope, canonicalRequest);

        Map<String, String> result = new LinkedHashMap<>();
        result.put("x-amz-date", amzDate);
        result.put("x-amz-content-sha256", contentSha256);
        result.put("Authorization", ALGORITHM + " Credential=" + accessKeyId + "/" + credentialScope
                + ", SignedHeaders=" + signedHeaders + ", Signature=" + signature);
        return result;
    }

    /**
     * The path and query of a presigned URL for {@code method} on {@code pathAndQuery}, written the way
     * an AWS SDK presigner writes it: the {@code X-Amz-*} parameters, {@code host} as the only signed
     * header, an unsigned payload, and the signature last. Send it with URL encoding off.
     */
    public String presignedQuery(String method, String host, String pathAndQuery, int expiresSeconds) {
        return presignedQuery(method, host, pathAndQuery, expiresSeconds, null);
    }

    /**
     * As {@link #presignedQuery(String, String, String, int)}, binding the body to {@code contentSha256}
     * through an {@code X-Amz-Content-Sha256} parameter when it is not null.
     */
    public String presignedQuery(String method, String host, String pathAndQuery, int expiresSeconds,
                                 String contentSha256) {
        URI uri = URI.create(pathAndQuery);
        Instant at = signedAt != null ? signedAt : Instant.now();
        String amzDate = AMZ_DATE.format(at);
        String scopeDate = amzDate.substring(0, 8);
        String credentialScope = scopeDate + "/" + region + "/" + SERVICE + "/aws4_request";

        Map<String, String> params = new LinkedHashMap<>();
        params.put("X-Amz-Algorithm", ALGORITHM);
        params.put("X-Amz-Credential", accessKeyId + "/" + credentialScope);
        params.put("X-Amz-Date", amzDate);
        params.put("X-Amz-Expires", Integer.toString(expiresSeconds));
        params.put("X-Amz-SignedHeaders", "host");
        if (contentSha256 != null) {
            params.put("X-Amz-Content-Sha256", contentSha256);
        }
        String query = params.entrySet().stream()
                .map(param -> uriEncode(param.getKey()) + "=" + uriEncode(param.getValue()))
                .collect(Collectors.joining("&"));
        if (uri.getRawQuery() != null && !uri.getRawQuery().isEmpty()) {
            query = uri.getRawQuery() + "&" + query;
        }
        String canonicalRequest = method + "\n"
                + rawPath(uri) + "\n"
                + canonicalQueryString(query) + "\n"
                + "host:" + host + "\n"
                + "\n"
                + "host\n"
                + (contentSha256 != null ? contentSha256 : "UNSIGNED-PAYLOAD");
        String signature = sign(scopeDate, amzDate, credentialScope, canonicalRequest);
        return rawPath(uri) + "?" + query + "&X-Amz-Signature=" + signature;
    }

    /**
     * The {@code aws-chunked} body of a {@code STREAMING-AWS4-HMAC-SHA256-PAYLOAD} upload whose headers came
     * from {@link #headersFor} with that content hash: each chunk signed on the previous signature, starting
     * from the seed in {@code headers}' {@code Authorization}, then the signed empty final chunk.
     */
    public byte[] awsChunkedBody(Map<String, String> headers, List<byte[]> chunks) {
        String authorization = headers.get("Authorization");
        String previous = authorization.substring(authorization.indexOf("Signature=") + "Signature=".length());
        String amzDate = headers.get("x-amz-date");
        String scopeDate = amzDate.substring(0, 8);
        String credentialScope = scopeDate + "/" + region + "/" + SERVICE + "/aws4_request";
        String emptyHash = sha256Hex(new byte[0]);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        List<byte[]> all = new ArrayList<>(chunks);
        all.add(new byte[0]);
        for (byte[] chunk : all) {
            String stringToSign = "AWS4-HMAC-SHA256-PAYLOAD\n" + amzDate + "\n" + credentialScope + "\n" + previous
                    + "\n" + emptyHash + "\n" + sha256Hex(chunk);
            previous = HexFormat.of().formatHex(hmacSha256(signingKey(scopeDate), stringToSign));
            out.writeBytes((Integer.toHexString(chunk.length) + ";chunk-signature=" + previous + "\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            out.writeBytes(chunk);
            out.writeBytes("\r\n".getBytes(StandardCharsets.US_ASCII));
        }
        return out.toByteArray();
    }

    private String sign(String scopeDate, String amzDate, String credentialScope, String canonicalRequest) {
        String stringToSign = ALGORITHM + "\n"
                + amzDate + "\n"
                + credentialScope + "\n"
                + sha256Hex(canonicalRequest.getBytes(StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(hmacSha256(signingKey(scopeDate), stringToSign));
    }

    private byte[] signingKey(String scopeDate) {
        byte[] kDate = hmacSha256(("AWS4" + secretKey).getBytes(StandardCharsets.UTF_8), scopeDate);
        byte[] kRegion = hmacSha256(kDate, region);
        byte[] kService = hmacSha256(kRegion, SERVICE);
        return hmacSha256(kService, "aws4_request");
    }

    private static String rawPath(URI uri) {
        return uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
    }

    static String canonicalQueryString(String rawQuery) {
        if (rawQuery == null || rawQuery.isEmpty()) {
            return "";
        }
        List<String[]> pairs = new ArrayList<>();
        for (String pair : rawQuery.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int equals = pair.indexOf('=');
            String name = decode(equals >= 0 ? pair.substring(0, equals) : pair);
            String value = decode(equals >= 0 ? pair.substring(equals + 1) : "");
            pairs.add(new String[]{uriEncode(name), uriEncode(value)});
        }
        pairs.sort(Comparator.comparing((String[] p) -> p[0]).thenComparing(p -> p[1]));
        return pairs.stream().map(p -> p[0] + "=" + p[1]).collect(Collectors.joining("&"));
    }

    /** Percent-decodes one query component, keeping a literal {@code +} a plus as SigV4 does. */
    private static String decode(String component) {
        return URLDecoder.decode(component.replace("+", "%2B"), StandardCharsets.UTF_8);
    }

    static String uriEncode(String value) {
        StringBuilder encoded = new StringBuilder();
        for (byte b : value.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xFF;
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '-' || c == '_' || c == '.' || c == '~') {
                encoded.append((char) c);
            } else {
                encoded.append('%').append(String.format("%02X", c));
            }
        }
        return encoded.toString();
    }

    public static String sha256Hex(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] hmacSha256(byte[] key, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
