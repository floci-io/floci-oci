package io.floci.oci.services.objectstorage;

import io.floci.oci.core.auth.SigV4Canonicalizer;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Locale;

/**
 * Hashes a request body as it is read and, at end of stream, fails with {@link Mismatch} when the
 * SHA-256 is not the hex {@code x-amz-content-sha256} the client signed. Nothing is buffered, so a
 * large PutObject streams as before.
 */
final class PayloadSha256InputStream extends FilterInputStream {

    /** The body does not match its signed {@code x-amz-content-sha256}: S3's 400 XAmzContentSHA256Mismatch. */
    static final class Mismatch extends IOException {
        Mismatch() {
            super("The provided 'x-amz-content-sha256' header does not match what was computed.");
        }
    }

    private final MessageDigest digest = SigV4Canonicalizer.sha256();
    private final String expected;
    private boolean checked;

    PayloadSha256InputStream(InputStream in, String expectedHex) {
        super(in);
        this.expected = expectedHex.trim().toLowerCase(Locale.ROOT);
    }

    @Override
    public int read() throws IOException {
        int b = super.read();
        if (b < 0) {
            check();
        } else {
            digest.update((byte) b);
        }
        return b;
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
        int read = super.read(buffer, offset, length);
        if (read < 0) {
            check();
        } else {
            digest.update(buffer, offset, read);
        }
        return read;
    }

    @Override
    public long skip(long n) throws IOException {
        byte[] discard = new byte[(int) Math.min(n, 8192)];
        long skipped = 0;
        while (skipped < n) {
            int read = read(discard, 0, (int) Math.min(discard.length, n - skipped));
            if (read < 0) {
                break;
            }
            skipped += read;
        }
        return skipped;
    }

    @Override
    public boolean markSupported() {
        return false;
    }

    private void check() throws Mismatch {
        if (checked) {
            return;
        }
        checked = true;
        String actual = HexFormat.of().formatHex(digest.digest());
        if (!MessageDigest.isEqual(actual.getBytes(StandardCharsets.US_ASCII),
                expected.getBytes(StandardCharsets.US_ASCII))) {
            throw new Mismatch();
        }
    }
}
