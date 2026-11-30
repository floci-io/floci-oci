package io.floci.oci.services.nosql.driver;

import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The NSON value format the Oracle NoSQL drivers speak in serial version 4 (nosql-java-sdk
 * {@code oracle.nosql.driver.Nson}, nosql-go-sdk {@code nosqldb/internal/proto/binary}). Each value
 * is a one-byte type tag and a body. Maps and arrays carry a 4-byte big-endian byte length (which
 * counts the 4-byte element count after it) and a 4-byte element count. Integers and longs are the
 * "sorted" packed encoding of {@code oracle.nosql.driver.util.PackedInteger}; strings and binaries
 * are a packed length (-1 for null) and the bytes.
 *
 * <p>Decoded values are plain Java: {@link LinkedHashMap}, {@link ArrayList}, {@link Integer},
 * {@link Long}, {@link Double}, {@link BigDecimal}, {@link Boolean}, {@link String}, {@code byte[]},
 * {@link Timestamp} and null (for both NSON null and JSON null). The encoder takes the same types
 * plus {@link #JSON_NULL}.
 */
public final class Nson {

    static final int TYPE_ARRAY = 0;
    static final int TYPE_BINARY = 1;
    static final int TYPE_BOOLEAN = 2;
    static final int TYPE_DOUBLE = 3;
    static final int TYPE_INTEGER = 4;
    static final int TYPE_LONG = 5;
    static final int TYPE_MAP = 6;
    static final int TYPE_STRING = 7;
    static final int TYPE_TIMESTAMP = 8;
    static final int TYPE_NUMBER = 9;
    static final int TYPE_JSON_NULL = 10;
    static final int TYPE_NULL = 11;
    static final int TYPE_EMPTY = 12;

    /** A TIMESTAMP value: an ISO 8601 string on the wire. */
    public record Timestamp(String iso) {
    }

    /** Encodes as the JSON null type, which the drivers read as {@code JsonNullValue}. */
    public static final Object JSON_NULL = new Object() {
        @Override
        public String toString() {
            return "JSON_NULL";
        }
    };

    private Nson() {
    }

    // ── Decoding ─────────────────────────────────────────────────────────────────

    /**
     * How deeply maps and arrays may nest in a decoded value, counting the request map itself. The
     * drivers set no bound, so this one only keeps a hostile body from exhausting the stack.
     */
    static final int MAX_DEPTH = 64;

    /** Reads NSON values from a byte array; malformed input is an {@link IllegalArgumentException}. */
    public static final class Reader {

        private final ByteBuffer buffer;
        private int depth;

        public Reader(byte[] bytes, int offset) {
            this.buffer = ByteBuffer.wrap(bytes);
            this.buffer.position(offset);
        }

        public short readShort() {
            ensure(2);
            return buffer.getShort();
        }

        public Object readValue() {
            int type = readByte();
            return switch (type) {
                case TYPE_ARRAY -> readArray();
                case TYPE_BINARY -> readBinary();
                case TYPE_BOOLEAN -> readByte() != 0;
                case TYPE_DOUBLE -> {
                    ensure(8);
                    yield buffer.getDouble();
                }
                case TYPE_INTEGER -> (int) readPackedLong(5);
                case TYPE_LONG -> readPackedLong(9);
                case TYPE_MAP -> readMap();
                case TYPE_STRING -> readString();
                case TYPE_TIMESTAMP -> new Timestamp(readString());
                case TYPE_NUMBER -> {
                    String text = readString();
                    try {
                        yield new BigDecimal(text);
                    } catch (NumberFormatException | NullPointerException e) {
                        throw new IllegalArgumentException("Invalid NSON number: " + text, e);
                    }
                }
                case TYPE_JSON_NULL, TYPE_NULL, TYPE_EMPTY -> null;
                default -> throw new IllegalArgumentException("Unknown NSON type code " + type);
            };
        }

        private Map<String, Object> readMap() {
            enter();
            int length = readInt();
            int end = checkedEnd(length);
            int count = readInt();
            Map<String, Object> map = new LinkedHashMap<>();
            for (int i = 0; i < count; i++) {
                String key = readString();
                if (key == null) {
                    throw new IllegalArgumentException("NSON map key must not be null");
                }
                map.put(key, readValue());
            }
            if (buffer.position() != end) {
                throw new IllegalArgumentException("NSON map length " + length + " does not match its content");
            }
            depth--;
            return map;
        }

        private List<Object> readArray() {
            enter();
            int length = readInt();
            int end = checkedEnd(length);
            int count = readInt();
            List<Object> list = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                list.add(readValue());
            }
            if (buffer.position() != end) {
                throw new IllegalArgumentException("NSON array length " + length + " does not match its content");
            }
            depth--;
            return list;
        }

        private void enter() {
            if (++depth > MAX_DEPTH) {
                throw new IllegalArgumentException("NSON maps and arrays nest deeper than " + MAX_DEPTH + " levels");
            }
        }

        private int checkedEnd(int length) {
            if (length < 4 || length > buffer.remaining()) {
                throw new IllegalArgumentException("Invalid NSON container length " + length);
            }
            return buffer.position() + length;
        }

        private byte[] readBinary() {
            int length = (int) readPackedLong(5);
            if (length < -1) {
                throw new IllegalArgumentException("Invalid NSON binary length " + length);
            }
            if (length == -1) {
                return null;
            }
            ensure(length);
            byte[] bytes = new byte[length];
            buffer.get(bytes);
            return bytes;
        }

        private String readString() {
            byte[] bytes = readBinary();
            return bytes == null ? null : new String(bytes, StandardCharsets.UTF_8);
        }

        private int readInt() {
            ensure(4);
            return buffer.getInt();
        }

        private int readByte() {
            ensure(1);
            return buffer.get();
        }

        /** {@code PackedInteger.readSortedLong}; ints use the same layout with at most 4 value bytes. */
        private long readPackedLong(int maxLength) {
            int b1 = readByte() & 0xff;
            int byteLen;
            boolean negative;
            if (b1 < 0x08) {
                byteLen = 0x08 - b1;
                negative = true;
            } else if (b1 > 0xf7) {
                byteLen = b1 - 0xf7;
                negative = false;
            } else {
                return b1 - 127;
            }
            if (byteLen + 1 > maxLength) {
                throw new IllegalArgumentException("Invalid NSON packed integer length " + byteLen);
            }
            ensure(byteLen);
            long value = negative ? -1L : 0L;
            for (int i = 0; i < byteLen; i++) {
                value = (value << 8) | (buffer.get() & 0xff);
            }
            return negative ? value - 119 : value + 121;
        }

        private void ensure(int bytes) {
            if (bytes < 0 || buffer.remaining() < bytes) {
                throw new IllegalArgumentException("Truncated NSON value");
            }
        }
    }

    // ── Encoding ─────────────────────────────────────────────────────────────────

    public static byte[] encode(Object value) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        write(out, value);
        return out.toByteArray();
    }

    private static void write(ByteArrayOutputStream out, Object value) {
        switch (value) {
            case null -> out.write(TYPE_NULL);
            case Map<?, ?> map -> {
                ByteArrayOutputStream body = new ByteArrayOutputStream();
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    writeString(body, String.valueOf(entry.getKey()));
                    write(body, entry.getValue());
                }
                writeContainer(out, TYPE_MAP, map.size(), body);
            }
            case List<?> list -> {
                ByteArrayOutputStream body = new ByteArrayOutputStream();
                for (Object item : list) {
                    write(body, item);
                }
                writeContainer(out, TYPE_ARRAY, list.size(), body);
            }
            case Integer i -> {
                out.write(TYPE_INTEGER);
                writePackedLong(out, i);
            }
            case Short s -> {
                out.write(TYPE_INTEGER);
                writePackedLong(out, s);
            }
            case Long l -> {
                out.write(TYPE_LONG);
                writePackedLong(out, l);
            }
            case Double d -> writeDouble(out, d);
            case Float f -> writeDouble(out, f.doubleValue());
            case BigDecimal decimal -> {
                out.write(TYPE_NUMBER);
                writeString(out, decimal.toString());
            }
            case Number n -> {
                out.write(TYPE_NUMBER);
                writeString(out, new BigDecimal(n.toString()).toString());
            }
            case Boolean b -> {
                out.write(TYPE_BOOLEAN);
                out.write(b ? 1 : 0);
            }
            case String s -> {
                out.write(TYPE_STRING);
                writeString(out, s);
            }
            case byte[] bytes -> {
                out.write(TYPE_BINARY);
                writeBytes(out, bytes);
            }
            case Timestamp timestamp -> {
                out.write(TYPE_TIMESTAMP);
                writeString(out, timestamp.iso());
            }
            default -> {
                if (value == JSON_NULL) {
                    out.write(TYPE_JSON_NULL);
                } else {
                    throw new IllegalArgumentException("Cannot encode " + value.getClass().getName() + " as NSON");
                }
            }
        }
    }

    private static void writeContainer(ByteArrayOutputStream out, int type, int count, ByteArrayOutputStream body) {
        out.write(type);
        writeInt(out, body.size() + 4);
        writeInt(out, count);
        out.writeBytes(body.toByteArray());
    }

    private static void writeDouble(ByteArrayOutputStream out, double value) {
        out.write(TYPE_DOUBLE);
        out.writeBytes(ByteBuffer.allocate(Double.BYTES).putDouble(value).array());
    }

    private static void writeInt(ByteArrayOutputStream out, int value) {
        out.writeBytes(ByteBuffer.allocate(Integer.BYTES).putInt(value).array());
    }

    private static void writeString(ByteArrayOutputStream out, String value) {
        writeBytes(out, value == null ? null : value.getBytes(StandardCharsets.UTF_8));
    }

    private static void writeBytes(ByteArrayOutputStream out, byte[] bytes) {
        if (bytes == null) {
            writePackedLong(out, -1);
            return;
        }
        writePackedLong(out, bytes.length);
        out.writeBytes(bytes);
    }

    /** {@code PackedInteger.writeSortedLong}, which for an int value writes what writeSortedInt does. */
    static void writePackedLong(ByteArrayOutputStream out, long value) {
        if (value >= -119 && value <= 120) {
            out.write((int) (value + 127));
            return;
        }
        boolean negative = value < -119;
        long adjusted = negative ? value + 119 : value - 121;
        int byteLen = 1;
        for (int len = 8; len > 1; len--) {
            long rest = adjusted >> ((len - 1) * 8);
            if (negative ? rest != -1L : rest != 0L) {
                byteLen = len;
                break;
            }
        }
        out.write(negative ? 0x08 - byteLen : 0xf7 + byteLen);
        for (int i = byteLen - 1; i >= 0; i--) {
            out.write((int) (adjusted >> (i * 8)) & 0xff);
        }
    }
}
