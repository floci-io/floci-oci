package io.floci.oci.services.objectstorage;

import io.floci.oci.core.auth.ChunkSigning;
import io.floci.oci.core.auth.SigV4Authenticator;
import io.floci.oci.core.auth.SigV4Canonicalizer;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.stream.Collectors;

/**
 * Decodes an {@code aws-chunked} body as it is read, for the S3 Compatibility API, which accepts
 * {@code STREAMING-AWS4-HMAC-SHA256-PAYLOAD}, {@code STREAMING-AWS4-HMAC-SHA256-PAYLOAD-TRAILER} and
 * {@code STREAMING-UNSIGNED-PAYLOAD-TRAILER} uploads (Object/Tasks/s3compatibleapi). Each chunk
 * header ({@code hex-size[;chunk-signature=...]}) is consumed and only chunk data comes out, up to
 * the final empty chunk, its trailer lines and the closing empty line. Adapted from floci-aws.
 *
 * <p>With a {@link ChunkSigning} (a verified signed streaming upload) every chunk, the final empty one
 * included, must carry the signature chained from the seed, checked when its data has been read, and a
 * {@code -TRAILER} upload must end with an {@code x-amz-trailer-signature} line over its trailer lines.
 * A failure is {@link SignatureMismatch}; the caller reads the whole body before storing it, so nothing of
 * a refused upload is kept. Trailing checksum values themselves are not checked. A body that ends early or
 * breaks the framing, a trailer section past its cap included, is {@link IncompleteBody}, S3's
 * {@code 400 IncompleteBody}.
 */
final class AwsChunkedInputStream extends InputStream {

    /** A chunk header or trailer line is a size, a signature and a few separators. */
    private static final int MAX_LINE_LENGTH = 8192;
    /** The whole trailer section: a few checksum lines and the trailer signature. */
    private static final int MAX_TRAILER_LENGTH = 16384;
    private static final String CHUNK_SIGNATURE = "chunk-signature=";
    private static final String TRAILER_SIGNATURE = "x-amz-trailer-signature:";

    /** A chunk or trailer signature that is missing or does not verify. */
    static final class SignatureMismatch extends IOException {
        SignatureMismatch() {
            super(SigV4Authenticator.SIGNATURE_DOES_NOT_MATCH);
        }
    }

    /** A body that ends early or breaks the aws-chunked framing. */
    static final class IncompleteBody extends IOException {
        IncompleteBody() {
            super("You did not provide the number of bytes specified by the Content-Length HTTP header.");
        }
    }

    private final InputStream in;
    private final ChunkSigning signing;
    private final MessageDigest chunkDigest = SigV4Canonicalizer.sha256();
    private long remainingInChunk;
    private boolean finished;
    private String previousSignature;
    private String chunkSignature;
    private int lastLineBytes;

    AwsChunkedInputStream(InputStream in) {
        this(in, null);
    }

    /** A decoder that checks chunk and trailer signatures with {@code signing}, when it is not null. */
    AwsChunkedInputStream(InputStream in, ChunkSigning signing) {
        this.in = new BufferedInputStream(in);
        this.signing = signing;
        this.previousSignature = signing == null ? null : signing.seedSignature();
    }

    static boolean isAwsChunked(String contentEncoding, String contentSha256) {
        return (contentEncoding != null && contentEncoding.toLowerCase().contains("aws-chunked"))
                || (contentSha256 != null && contentSha256.startsWith("STREAMING-"));
    }

    /** The encodings left once {@code aws-chunked} is taken out of a {@code Content-Encoding}, or null for none. */
    static String withoutAwsChunked(String contentEncoding) {
        if (contentEncoding == null) {
            return null;
        }
        String encodings = Arrays.stream(contentEncoding.split(","))
                .map(String::trim)
                .filter(encoding -> !encoding.equalsIgnoreCase("aws-chunked"))
                .collect(Collectors.joining(","));
        return encodings.isEmpty() ? null : encodings;
    }

    @Override
    public int read() throws IOException {
        byte[] single = new byte[1];
        int read = read(single, 0, 1);
        return read < 0 ? -1 : single[0] & 0xFF;
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
        if (length == 0) {
            return 0;
        }
        if (remainingInChunk == 0 && !nextChunk()) {
            return -1;
        }
        int read = in.read(buffer, offset, (int) Math.min(length, remainingInChunk));
        if (read < 0) {
            throw incompleteBody();
        }
        if (signing != null) {
            chunkDigest.update(buffer, offset, read);
        }
        remainingInChunk -= read;
        if (remainingInChunk == 0) {
            readLineBreak();
            verifyChunk();
        }
        return read;
    }

    @Override
    public void close() throws IOException {
        in.close();
    }

    private boolean nextChunk() throws IOException {
        if (finished) {
            return false;
        }
        String header = readLine();
        int semicolon = header.indexOf(';');
        String hexSize = (semicolon >= 0 ? header.substring(0, semicolon) : header).trim();
        long size;
        try {
            size = Long.parseLong(hexSize, 16);
        } catch (NumberFormatException e) {
            throw incompleteBody();
        }
        if (size < 0) {
            throw incompleteBody();
        }
        chunkSignature = semicolon >= 0 ? chunkSignatureOf(header.substring(semicolon + 1)) : null;
        if (size > 0) {
            remainingInChunk = size;
            return true;
        }
        verifyChunk();
        readTrailers();
        finished = true;
        return false;
    }

    /** The {@code chunk-signature} value among a chunk header's extensions, or null. */
    private static String chunkSignatureOf(String extensions) {
        for (String extension : extensions.split(";")) {
            String trimmed = extension.trim();
            if (trimmed.startsWith(CHUNK_SIGNATURE)) {
                return trimmed.substring(CHUNK_SIGNATURE.length()).trim();
            }
        }
        return null;
    }

    private void verifyChunk() throws SignatureMismatch {
        if (signing == null) {
            return;
        }
        String expected = signing.chunkSignature(previousSignature, HexFormat.of().formatHex(chunkDigest.digest()));
        if (chunkSignature == null || !SigV4Canonicalizer.sameSignature(expected, chunkSignature)) {
            throw new SignatureMismatch();
        }
        previousSignature = chunkSignature;
        chunkSignature = null;
    }

    /**
     * The trailer lines ({@code x-amz-checksum-*}) up to the empty line that ends the body. A signed
     * {@code -TRAILER} upload signs each {@code name:value} line followed by {@code \n}, and its
     * {@code x-amz-trailer-signature} line carries that signature, chained on the final chunk's. Lines are
     * hashed as they are read, only when a trailer signature is expected, and the section is capped.
     */
    private void readTrailers() throws IOException {
        boolean signed = signing != null && signing.trailer();
        MessageDigest trailerDigest = signed ? SigV4Canonicalizer.sha256() : null;
        String trailerSignature = null;
        int trailerLength = 0;
        for (String line = readLine(); !line.isEmpty(); line = readLine()) {
            trailerLength += lastLineBytes;
            if (trailerLength > MAX_TRAILER_LENGTH) {
                throw incompleteBody();
            }
            if (line.regionMatches(true, 0, TRAILER_SIGNATURE, 0, TRAILER_SIGNATURE.length())) {
                trailerSignature = line.substring(TRAILER_SIGNATURE.length()).trim();
            } else if (signed) {
                int colon = line.indexOf(':');
                String canonical = colon < 0 ? line
                        : line.substring(0, colon).trim() + ":" + line.substring(colon + 1).trim();
                trailerDigest.update((canonical + "\n").getBytes(StandardCharsets.UTF_8));
            }
        }
        if (!signed) {
            return;
        }
        String expected = signing.trailerSignature(previousSignature,
                HexFormat.of().formatHex(trailerDigest.digest()));
        if (trailerSignature == null || !SigV4Canonicalizer.sameSignature(expected, trailerSignature)) {
            throw new SignatureMismatch();
        }
    }

    private void readLineBreak() throws IOException {
        int next = in.read();
        if (next == '\r') {
            next = in.read();
        }
        if (next != '\n') {
            throw incompleteBody();
        }
    }

    /**
     * The next line, trimmed and without its line break; the body may not end inside one, nor before the
     * empty line that closes it. {@link #lastLineBytes} keeps the bytes it took, line break included.
     */
    private String readLine() throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        for (int next = in.read(); next != '\n'; next = in.read()) {
            if (next < 0 || line.size() >= MAX_LINE_LENGTH) {
                throw incompleteBody();
            }
            line.write(next);
        }
        lastLineBytes = line.size() + 1;
        return line.toString(StandardCharsets.ISO_8859_1).trim();
    }

    private static IncompleteBody incompleteBody() {
        return new IncompleteBody();
    }
}
