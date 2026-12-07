package io.floci.oci.core.auth;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.function.UnaryOperator;

/**
 * The AWS Signature Version 4 canonical request, string to sign and signing key for the Amazon S3
 * Compatibility API, which OCI documents as SigV4 only (Object/Tasks/s3compatibleapi.htm). S3 rules:
 * the canonical URI is the raw path as sent, never normalized or encoded a second time; the query is
 * decoded, re-encoded with the SigV4 unreserved set and sorted; the payload hash is the
 * {@code x-amz-content-sha256} value the client signed. Ported from floci-aws
 * ({@code SigV4Canonicalization}, {@code SigV4RequestValidator}, {@code S3PresignedCanonicalRequest}).
 */
public final class SigV4Canonicalizer {

    public static final String ALGORITHM = "AWS4-HMAC-SHA256";
    public static final String SERVICE = "s3";
    public static final String TERMINATOR = "aws4_request";
    public static final String UNSIGNED_PAYLOAD = "UNSIGNED-PAYLOAD";
    public static final String SIGNATURE_PARAMETER = "X-Amz-Signature";

    private SigV4Canonicalizer() {
    }

    /**
     * The canonical request.
     *
     * @param rawPath        the path exactly as the client sent it; an empty path is {@code /}
     * @param canonicalQuery from {@link #canonicalQuery(String, boolean)}
     * @param signedHeaders  the lowercase, {@code ;}-separated {@code SignedHeaders} list
     * @param headerValue    a header's value by lowercase name, or null when it is absent
     */
    public static String canonicalRequest(String method, String rawPath, String canonicalQuery,
                                          String signedHeaders, UnaryOperator<String> headerValue,
                                          String payloadHash) {
        StringBuilder headers = new StringBuilder();
        for (String name : signedHeaders.split(";")) {
            headers.append(name).append(':').append(canonicalHeaderValue(headerValue.apply(name))).append('\n');
        }
        String path = rawPath == null || rawPath.isEmpty() ? "/" : rawPath;
        return method + "\n" + path + "\n" + canonicalQuery + "\n" + headers + "\n" + signedHeaders + "\n"
                + payloadHash;
    }

    /** {@code AWS4-HMAC-SHA256}, the request time, the scope and the hex SHA-256 of the canonical request. */
    public static String stringToSign(String amzDate, String credentialScope, String canonicalRequest) {
        return ALGORITHM + "\n" + amzDate + "\n" + credentialScope + "\n"
                + sha256Hex(canonicalRequest.getBytes(StandardCharsets.UTF_8));
    }

    /** {@code <date>/<region>/s3/aws4_request}. */
    public static String credentialScope(String date, String region) {
        return date + "/" + region + "/" + SERVICE + "/" + TERMINATOR;
    }

    /** The hex HMAC-SHA256 of {@code stringToSign} under the key derived from {@code secret}. */
    public static String signature(String secret, String date, String region, String stringToSign) {
        return HexFormat.of().formatHex(hmacSha256(signingKey(secret, date, region), stringToSign));
    }

    /** {@code kSigning}: HMAC chain over the date, region, {@code s3} and {@code aws4_request}. */
    public static byte[] signingKey(String secret, String date, String region) {
        byte[] kDate = hmacSha256(("AWS4" + secret).getBytes(StandardCharsets.UTF_8), date);
        byte[] kRegion = hmacSha256(kDate, region);
        byte[] kService = hmacSha256(kRegion, SERVICE);
        return hmacSha256(kService, TERMINATOR);
    }

    /** Whether two signatures are equal, compared in constant time. */
    public static boolean sameSignature(String expected, String provided) {
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII),
                provided.getBytes(StandardCharsets.US_ASCII));
    }

    /**
     * The canonical query string: every pair decoded, re-encoded and sorted by name, then value. A
     * presigned request leaves its own {@code X-Amz-Signature} out ({@code dropSignature}). A literal
     * {@code +} stays a plus, as SigV4 signers encode a space as {@code %20}.
     */
    public static String canonicalQuery(String rawQuery, boolean dropSignature) {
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
            if (dropSignature && SIGNATURE_PARAMETER.equals(name)) {
                continue;
            }
            pairs.add(new String[]{uriEncode(name), uriEncode(value)});
        }
        pairs.sort(Comparator.<String[], String>comparing(pair -> pair[0]).thenComparing(pair -> pair[1]));
        StringBuilder canonical = new StringBuilder();
        for (String[] pair : pairs) {
            if (!canonical.isEmpty()) {
                canonical.append('&');
            }
            canonical.append(pair[0]).append('=').append(pair[1]);
        }
        return canonical.toString();
    }

    /** A signed header value: trimmed, with runs of spaces collapsed to one. */
    public static String canonicalHeaderValue(String value) {
        return value == null ? "" : value.trim().replaceAll(" +", " ");
    }

    /** SigV4 URI encoding: every byte outside {@code A-Z a-z 0-9 - _ . ~} as upper-case {@code %XX}. */
    public static String uriEncode(String value) {
        StringBuilder encoded = new StringBuilder(value.length());
        for (byte raw : value.getBytes(StandardCharsets.UTF_8)) {
            int b = raw & 0xFF;
            if ((b >= 'A' && b <= 'Z') || (b >= 'a' && b <= 'z') || (b >= '0' && b <= '9')
                    || b == '-' || b == '_' || b == '.' || b == '~') {
                encoded.append((char) b);
            } else {
                encoded.append('%')
                        .append(Character.toUpperCase(Character.forDigit((b >> 4) & 0xF, 16)))
                        .append(Character.toUpperCase(Character.forDigit(b & 0xF, 16)));
            }
        }
        return encoded.toString();
    }

    /** Whether {@code value} is a SHA-256 hex digest rather than a sentinel such as {@code UNSIGNED-PAYLOAD}. */
    public static boolean isSha256Hex(String value) {
        if (value == null || value.length() != 64) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            if (Character.digit(value.charAt(i), 16) < 0) {
                return false;
            }
        }
        return true;
    }

    /** Whether {@code signedHeaders} names {@code header}. */
    public static boolean signs(String signedHeaders, String header) {
        for (String name : signedHeaders.split(";")) {
            if (header.equals(name)) {
                return true;
            }
        }
        return false;
    }

    public static String sha256Hex(byte[] data) {
        return HexFormat.of().formatHex(sha256().digest(data));
    }

    public static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    static byte[] hmacSha256(byte[] key, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 is not available", e);
        }
    }

    private static String decode(String value) {
        return URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8);
    }
}
