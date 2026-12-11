package io.floci.oci.services.objectstorage;

import io.floci.oci.core.auth.ChunkSigning;
import io.floci.oci.core.auth.SigV4Canonicalizer;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The two worked examples of the S3 developer guide: "Signature Calculations for the Authorization Header:
 * Transferring Payload in Multiple Chunks" (sigv4-streaming, Example: PUT Object) and "Signature
 * calculations for trailing headers" (sigv4-streaming-trailers). Both upload 66560 bytes of 'a' in a
 * 64 KB, a 1 KB and an empty chunk, signed with the guide's example key on 20130524.
 */
class AwsChunkedInputStreamTest {

    private static final String SCOPE = "20130524/us-east-1/s3/aws4_request";
    private static final String DATE = "20130524T000000Z";
    private static final byte[] KEY = SigV4Canonicalizer.signingKey("wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY",
            "20130524", "us-east-1");

    private static final String SEED = "4f232c4386841ef735655705268965c44a0e4690baa4adea153f7db9fa80a0a9";
    private static final String CHUNK_1 = "ad80c730a21e5b8d04586a2213dd63b9a0e99e0e2307b0ade35a65485a288648";
    private static final String CHUNK_2 = "0055627c9e194cb4542bae2aa5492e3c1575bbb81b612b7d234b86a503ef5497";
    private static final String CHUNK_3 = "b6c6ea8a5354eaf15b3cb7646744f4275b71ea724fed81ceb9323e279d449df9";

    private static final String TRAILER_SEED = "106e2a8a18243abcf37539882f36619c00e2dfc72633413f02d3b74544bfeb8e";
    private static final String TRAILER_CHUNK_1 = "b474d8862b1487a5145d686f57f013e54db672cee1c953b3010fb58501ef5aa2";
    private static final String TRAILER_CHUNK_2 = "1c1344b170168f8e65b41376b44b20fe354e373826ccbbe2c1d40a8cae51e5c7";
    private static final String TRAILER_CHUNK_3 = "2ca2aba2005185cf7159c6277faf83795951dd77a3a99e6e65d5c9f85863f992";
    private static final String TRAILER_SIGNATURE = "d81f82fc3505edab99d459891051a732e8730629a2e4a59689829ca17fe2e435";

    private static ChunkSigning signing(String seed, boolean trailer) {
        return new ChunkSigning(KEY, seed, DATE, SCOPE, trailer);
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.ISO_8859_1);
    }

    private static byte[] letters(int count) {
        byte[] data = new byte[count];
        Arrays.fill(data, (byte) 'a');
        return data;
    }

    private static void chunk(ByteArrayOutputStream out, byte[] data, String signature) {
        out.writeBytes((Integer.toHexString(data.length) + ";chunk-signature=" + signature + "\r\n")
                .getBytes(StandardCharsets.US_ASCII));
        out.writeBytes(data);
        out.writeBytes("\r\n".getBytes(StandardCharsets.US_ASCII));
    }

    /** The example body: three chunks and, for the trailer example, the trailer lines. */
    private static byte[] body(byte[] first, String[] signatures, String trailerSignature) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        chunk(out, first, signatures[0]);
        chunk(out, letters(1024), signatures[1]);
        out.writeBytes(("0;chunk-signature=" + signatures[2] + "\r\n").getBytes(StandardCharsets.US_ASCII));
        if (trailerSignature != null) {
            out.writeBytes(("x-amz-checksum-crc32c:sOO8/Q==\r\nx-amz-trailer-signature:" + trailerSignature
                    + "\r\n").getBytes(StandardCharsets.US_ASCII));
        }
        out.writeBytes("\r\n".getBytes(StandardCharsets.US_ASCII));
        return out.toByteArray();
    }

    private static byte[] decode(byte[] body, ChunkSigning signing) throws IOException {
        return new AwsChunkedInputStream(new ByteArrayInputStream(body), signing).readAllBytes();
    }

    @Test
    void theGuidesChunkSignaturesFollowFromItsSeed() {
        ChunkSigning signing = signing(SEED, false);
        String empty = SigV4Canonicalizer.sha256Hex(new byte[0]);
        assertEquals(CHUNK_1, signing.chunkSignature(SEED, SigV4Canonicalizer.sha256Hex(letters(65536))));
        assertEquals(CHUNK_2, signing.chunkSignature(CHUNK_1, SigV4Canonicalizer.sha256Hex(letters(1024))));
        assertEquals(CHUNK_3, signing.chunkSignature(CHUNK_2, empty));
    }

    @Test
    void theGuidesTrailerSignatureFollowsFromItsFinalChunk() {
        ChunkSigning signing = signing(TRAILER_SEED, true);
        assertEquals(TRAILER_SIGNATURE, signing.trailerSignature(TRAILER_CHUNK_3,
                SigV4Canonicalizer.sha256Hex("x-amz-checksum-crc32c:sOO8/Q==\n".getBytes(StandardCharsets.UTF_8))));
    }

    @Test
    void theGuidesUploadDecodesWithItsSignaturesChecked() throws IOException {
        byte[] body = body(letters(65536), new String[] {CHUNK_1, CHUNK_2, CHUNK_3}, null);
        assertArrayEquals(letters(66560), decode(body, signing(SEED, false)));
    }

    @Test
    void theGuidesTrailerUploadDecodesWithItsSignaturesChecked() throws IOException {
        byte[] body = body(letters(65536), new String[] {TRAILER_CHUNK_1, TRAILER_CHUNK_2, TRAILER_CHUNK_3},
                TRAILER_SIGNATURE);
        assertArrayEquals(letters(66560), decode(body, signing(TRAILER_SEED, true)));
    }

    @Test
    void aChangedByteInAChunkIsRefused() {
        byte[] first = letters(65536);
        first[100] = 'b';
        byte[] body = body(first, new String[] {CHUNK_1, CHUNK_2, CHUNK_3}, null);
        assertThrows(AwsChunkedInputStream.SignatureMismatch.class, () -> decode(body, signing(SEED, false)));
    }

    @Test
    void chunksOutOfOrderAreRefused() {
        byte[] body = body(letters(65536), new String[] {CHUNK_2, CHUNK_1, CHUNK_3}, null);
        assertThrows(AwsChunkedInputStream.SignatureMismatch.class, () -> decode(body, signing(SEED, false)));
    }

    @Test
    void aWrongFinalChunkSignatureIsRefused() {
        byte[] body = body(letters(65536), new String[] {CHUNK_1, CHUNK_2, CHUNK_1}, null);
        assertThrows(AwsChunkedInputStream.SignatureMismatch.class, () -> decode(body, signing(SEED, false)));
    }

    @Test
    void aMissingChunkSignatureIsRefused() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes("5\r\nhello\r\n0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
        assertThrows(AwsChunkedInputStream.SignatureMismatch.class,
                () -> decode(out.toByteArray(), signing(SEED, false)));
    }

    @Test
    void aWrongOrMissingTrailerSignatureIsRefused() {
        String[] chunks = {TRAILER_CHUNK_1, TRAILER_CHUNK_2, TRAILER_CHUNK_3};
        assertThrows(AwsChunkedInputStream.SignatureMismatch.class,
                () -> decode(body(letters(65536), chunks, CHUNK_1), signing(TRAILER_SEED, true)));
        byte[] unsignedTrailer = new String(body(letters(65536), chunks, TRAILER_SIGNATURE), StandardCharsets.ISO_8859_1)
                .replace("x-amz-trailer-signature:" + TRAILER_SIGNATURE + "\r\n", "")
                .getBytes(StandardCharsets.ISO_8859_1);
        assertThrows(AwsChunkedInputStream.SignatureMismatch.class,
                () -> decode(unsignedTrailer, signing(TRAILER_SEED, true)));
    }

    @Test
    void withoutSigningTheFramingIsOnlyStripped() throws IOException {
        byte[] body = body(letters(65536), new String[] {CHUNK_2, CHUNK_2, CHUNK_2}, "00");
        assertArrayEquals(letters(66560), decode(body, null));
    }

    @Test
    void aBodyWithoutItsClosingEmptyLineIsIncomplete() throws IOException {
        assertArrayEquals(bytes("hello"), decode(bytes("5\r\nhello\r\n0\r\n\r\n"), null));
        assertArrayEquals(bytes("hello"),
                decode(bytes("5\r\nhello\r\n0\r\nx-amz-checksum-crc32:AAAAAA==\r\n\r\n"), null));
        for (String unclosed : List.of("5\r\nhello\r\n0\r\n",
                "5\r\nhello\r\n0\r\nx-amz-checksum-crc32:AAAAAA==\r\n", "5\r\nhello\r\n")) {
            assertThrows(AwsChunkedInputStream.IncompleteBody.class, () -> decode(bytes(unclosed), null));
        }
    }

    @Test
    void theTrailerCapCountsTheBytesSentNotTheTrimmedLines() {
        String padded = "x-amz-meta-filler:" + "b".repeat(3000) + " ".repeat(1100) + "\r\n";
        assertThrows(AwsChunkedInputStream.IncompleteBody.class,
                () -> decode(bytes("5\r\nhello\r\n0\r\n" + padded.repeat(4) + "\r\n"), null));
    }

    @Test
    void aTrailerSectionPastItsCapIsRefusedSignedOrNot() {
        String filler = "x-amz-meta-filler:" + "b".repeat(4000) + "\r\n";
        byte[] oversized = new String(body(letters(65536), new String[] {TRAILER_CHUNK_1, TRAILER_CHUNK_2,
                TRAILER_CHUNK_3}, TRAILER_SIGNATURE), StandardCharsets.ISO_8859_1)
                .replace("x-amz-trailer-signature:", filler.repeat(5) + "x-amz-trailer-signature:")
                .getBytes(StandardCharsets.ISO_8859_1);
        assertThrows(AwsChunkedInputStream.IncompleteBody.class, () -> decode(oversized, null));
        assertThrows(AwsChunkedInputStream.IncompleteBody.class,
                () -> decode(oversized, signing(TRAILER_SEED, true)));
    }
}
