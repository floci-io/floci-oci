package io.floci.oci.core.auth;

import java.util.HexFormat;

/**
 * What the chunk and trailer signatures of a verified {@code STREAMING-AWS4-HMAC-SHA256-PAYLOAD[-TRAILER]}
 * upload are checked with: the request's signing key, its seed signature, timestamp and credential scope
 * (S3 developer guide, sigv4-streaming and sigv4-streaming-trailers). Each chunk signs
 * {@code AWS4-HMAC-SHA256-PAYLOAD}, the timestamp, the scope, the previous signature (the seed for the first
 * chunk), {@code sha256("")} and the chunk's SHA-256; the trailer signs {@code AWS4-HMAC-SHA256-TRAILER},
 * the timestamp, the scope, the final chunk's signature and the SHA-256 of the trailer lines.
 *
 * <p>Held for one request only. {@link #toString()} never shows the key or a signature.
 */
public final class ChunkSigning {

    public static final String STREAMING_PAYLOAD = "STREAMING-AWS4-HMAC-SHA256-PAYLOAD";
    public static final String STREAMING_PAYLOAD_TRAILER = "STREAMING-AWS4-HMAC-SHA256-PAYLOAD-TRAILER";
    private static final String CHUNK_ALGORITHM = "AWS4-HMAC-SHA256-PAYLOAD";
    private static final String TRAILER_ALGORITHM = "AWS4-HMAC-SHA256-TRAILER";
    private static final String EMPTY_SHA256 = SigV4Canonicalizer.sha256Hex(new byte[0]);

    private final byte[] signingKey;
    private final String seedSignature;
    private final String amzDate;
    private final String scope;
    private final boolean trailer;

    public ChunkSigning(byte[] signingKey, String seedSignature, String amzDate, String scope, boolean trailer) {
        this.signingKey = signingKey.clone();
        this.seedSignature = seedSignature;
        this.amzDate = amzDate;
        this.scope = scope;
        this.trailer = trailer;
    }

    /** Whether {@code payloadHash} is one of the signed streaming payload values. */
    public static boolean isSignedStreaming(String payloadHash) {
        return STREAMING_PAYLOAD.equals(payloadHash) || STREAMING_PAYLOAD_TRAILER.equals(payloadHash);
    }

    public String seedSignature() {
        return seedSignature;
    }

    /** Whether the upload ends with signed trailer lines. */
    public boolean trailer() {
        return trailer;
    }

    /** The signature of a chunk whose data hashes to {@code chunkSha256Hex}, chained on {@code previous}. */
    public String chunkSignature(String previous, String chunkSha256Hex) {
        return sign(CHUNK_ALGORITHM + "\n" + amzDate + "\n" + scope + "\n" + previous + "\n" + EMPTY_SHA256 + "\n"
                + chunkSha256Hex);
    }

    /** The signature of trailer lines hashing to {@code trailerSha256Hex}, chained on the final chunk's. */
    public String trailerSignature(String previous, String trailerSha256Hex) {
        return sign(TRAILER_ALGORITHM + "\n" + amzDate + "\n" + scope + "\n" + previous + "\n" + trailerSha256Hex);
    }

    private String sign(String stringToSign) {
        return HexFormat.of().formatHex(SigV4Canonicalizer.hmacSha256(signingKey, stringToSign));
    }

    @Override
    public String toString() {
        return "ChunkSigning[scope=" + scope + ", trailer=" + trailer + "]";
    }
}
