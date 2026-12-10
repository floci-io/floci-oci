package io.floci.oci.services.compute;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/**
 * Reads {@code metadata.user_data} the way cloud-init's user data processor does: base64 (as
 * LaunchInstanceDetails documents), optionally gzip compressed, and either one body or a MIME
 * multipart message whose parts are typed by their {@code Content-Type} or, when that is missing or
 * {@code text/plain}, by their first line. Part types, the gzip handling and the first-line table
 * follow cloud-init's user data formats documentation. No MIME library is used: the splitter below
 * handles what {@code cloud-init devel make-mime}, Python's email package and Go's
 * {@code mime/multipart} (Terraform's {@code cloudinit_config}) write.
 */
final class ComputeUserData {

    static final int MAX_DECOMPRESSED_BYTES = 1024 * 1024;
    static final int MAX_DEPTH = 3;
    static final String SHELL = "text/x-shellscript";
    static final String CLOUD_CONFIG = "text/cloud-config";
    static final String BOOTHOOK = "text/cloud-boothook";
    private static final String PER_BOOT = "text/x-shellscript-per-boot";
    static final Set<String> SHELL_TYPES = Set.of(SHELL, PER_BOOT,
            "text/x-shellscript-per-instance", "text/x-shellscript-per-once");
    private static final String BOOTHOOK_HEADER = "#cloud-boothook";
    private static final int SNIFF_BYTES = 4096;
    private static final Set<String> GZIP_TYPES = Set.of("application/gzip", "application/gzip-compressed",
            "application/gzipped", "application/x-compress", "application/x-compressed", "application/x-gunzip",
            "application/x-gzip", "application/x-gzip-compressed");
    /** cloud-init's first-line table, longest prefix first where one prefix contains another. */
    private static final Map<String, String> STARTS_WITH = startsWith();
    private static final List<String> MERGE_HEADERS = List.of("merge-type", "x-merge-type");
    private static final Pattern HEADER_NAME = Pattern.compile("^[!-9;-~]+:");
    private static final Pattern PARAMETER = Pattern.compile(
            ";\\s*([^=;\\s]+)\\s*=\\s*(\"((?:[^\"\\\\]|\\\\.)*)\"|[^;\\s]*)");

    /**
     * One leaf part: its resolved type, its file name (sanitized, or {@code part-NNN}), its decoded
     * body and its {@code Merge-Type} (or {@code X-Merge-Type}) header, null when it has none.
     */
    record Part(String type, String filename, byte[] body, String mergeType) {

        Part(String type, String filename, byte[] body) {
            this(type, filename, body, null);
        }
    }

    /** The leaf parts of a message in order, and the parts that could not be decoded, each with why. */
    record Message(List<Part> parts, List<String> skipped) {
    }

    /**
     * The script that applies a message on the first boot, or null when nothing in it runs, and the
     * one for every later boot ({@link ComputeCloudConfig#everyBoot}), null when nothing runs again.
     */
    record Applied(ComputeCloudConfig.Script script, ComputeCloudConfig.Script everyBoot, List<String> skipped,
            List<String> notes) {
    }

    private ComputeUserData() {
    }

    /** The bytes of {@code value}: base64 decoded, then gunzipped when they start with the gzip magic. */
    static byte[] payload(String value) {
        return gunzip(decode(value));
    }

    /** What is left of the 1 MiB that the gzip parts of one message may inflate to, together. */
    private static final class Budget {

        private int remaining = MAX_DECOMPRESSED_BYTES;
    }

    /** {@code value} base64 decoded, or its own UTF-8 bytes when it is not base64. */
    static byte[] decode(String value) {
        try {
            return Base64.getDecoder().decode(value.replaceAll("\\s", ""));
        } catch (IllegalArgumentException e) {
            return value.getBytes(StandardCharsets.UTF_8);
        }
    }

    /**
     * {@code bytes} decompressed when they start with {@code 1f 8b}, else unchanged.
     *
     * @throws IllegalArgumentException when the gzip stream is corrupt or inflates past 1 MiB
     */
    static byte[] gunzip(byte[] bytes) {
        return gunzip(bytes, MAX_DECOMPRESSED_BYTES);
    }

    /**
     * {@code bytes} decompressed when they start with {@code 1f 8b}, else unchanged.
     *
     * @throws IllegalArgumentException when the gzip stream is corrupt or inflates past {@code limit} bytes
     */
    private static byte[] gunzip(byte[] bytes, int limit) {
        if (!isGzip(bytes)) {
            return bytes;
        }
        try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(bytes))) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) > 0) {
                if (out.size() + read > limit) {
                    throw new IllegalArgumentException(limit == MAX_DECOMPRESSED_BYTES
                            ? "gzip user_data inflates past " + MAX_DECOMPRESSED_BYTES + " bytes"
                            : "the gzip parts of user_data inflate past " + MAX_DECOMPRESSED_BYTES + " bytes together");
                }
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        } catch (IOException e) {
            throw new IllegalArgumentException("gzip user_data is corrupt: " + e.getMessage(), e);
        }
    }

    private static boolean isGzip(byte[] bytes) {
        return bytes.length > 1 && (bytes[0] & 0xff) == 0x1f && (bytes[1] & 0xff) == 0x8b;
    }

    /**
     * Whether {@code body} is a MIME message, by cloud-init's own test in {@code convert_string}:
     * {@code mime-version:}, in any case, anywhere in its first 4 KiB.
     */
    static boolean isMime(byte[] body) {
        String head = new String(body, 0, Math.min(body.length, SNIFF_BYTES), StandardCharsets.ISO_8859_1);
        return head.toLowerCase(Locale.ROOT).contains("mime-version:");
    }

    /** cloud-init's type for a body by its first line, or {@code text/plain} when no prefix matches. */
    static String sniff(byte[] body) {
        String head = new String(body, 0, Math.min(body.length, 64), StandardCharsets.ISO_8859_1);
        for (Map.Entry<String, String> entry : STARTS_WITH.entrySet()) {
            if (head.startsWith(entry.getKey())) {
                return entry.getValue();
            }
        }
        return "text/plain";
    }

    /**
     * The leaf parts of the MIME message {@code body}, nested multiparts flattened in order. The gzip
     * parts share one 1 MiB inflation budget, and a nested part that cannot be read is skipped with its
     * reason while its siblings are kept.
     *
     * @throws IllegalArgumentException when the message's own multipart Content-Type has no boundary
     */
    static Message read(byte[] body) {
        List<Part> parts = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        String text = new String(body, StandardCharsets.ISO_8859_1);
        Entity entity = entity(text);
        collect(entity, 1, parts, skipped, new Budget());
        return new Message(List.copyOf(parts), List.copyOf(skipped));
    }

    /**
     * Sorts the parts of {@code message} into boothooks, cloud-config and shell scripts, merges the
     * cloud-config parts in part order and builds the script that applies them all on the first boot,
     * and the one that runs again on every later boot.
     */
    static Applied apply(Message message, String defaultUser) {
        List<String> skipped = new ArrayList<>(message.skipped());
        List<String> notes = new ArrayList<>();
        List<Part> boothooks = new ArrayList<>();
        List<Part> scripts = new ArrayList<>();
        List<Part> perBoot = new ArrayList<>();
        List<Map<String, Object>> configs = new ArrayList<>();
        for (Part part : message.parts()) {
            if (part.mergeType() != null) {
                notes.add(part.filename() + " sets the Merge-Type header; the default merge was used");
            }
            if (SHELL_TYPES.contains(part.type())) {
                if (PER_BOOT.equals(part.type())) {
                    perBoot.add(part);
                }
                scripts.add(part);
            } else if (BOOTHOOK.equals(part.type())) {
                boothooks.add(new Part(part.type(), part.filename(), stripFirstLine(part.body(), BOOTHOOK_HEADER)));
            } else if (CLOUD_CONFIG.equals(part.type())) {
                Map<String, Object> config;
                try {
                    config = ComputeCloudConfig.parse(new String(part.body(), StandardCharsets.UTF_8));
                } catch (IllegalArgumentException e) {
                    skipped.add(part.filename() + " (" + e.getMessage() + ")");
                    continue;
                }
                Map<String, Object> copy = new LinkedHashMap<>(config);
                for (String key : List.of("merge_how", "merge_type")) {
                    if (copy.remove(key) != null) {
                        notes.add(part.filename() + " sets " + key + "; the default merge was used");
                    }
                }
                configs.add(copy);
            } else {
                skipped.add(part.filename() + " (" + part.type() + ")");
            }
        }
        if (boothooks.isEmpty() && scripts.isEmpty() && configs.isEmpty()) {
            return new Applied(null, null, List.copyOf(skipped), List.copyOf(notes));
        }
        Map<String, Object> merged = ComputeCloudConfig.merge(configs);
        ComputeCloudConfig.Script script = ComputeCloudConfig.toScript(merged, boothooks, scripts, defaultUser);
        return new Applied(script, ComputeCloudConfig.everyBoot(merged, boothooks, perBoot), List.copyOf(skipped),
                List.copyOf(notes));
    }

    /** One MIME entity: its headers (lower-cased names, unfolded values) and its raw body. */
    private record Entity(Map<String, String> headers, String body) {

        String header(String name) {
            return headers.get(name);
        }
    }

    private static void collect(Entity entity, int depth, List<Part> parts, List<String> skipped, Budget budget) {
        String contentType = entity.header("content-type");
        String type = mediaType(contentType);
        if (type.startsWith("multipart/")) {
            String boundary = parameter(contentType, "boundary");
            if (boundary == null || boundary.isEmpty()) {
                throw new IllegalArgumentException("multipart user_data has no boundary");
            }
            for (String section : split(entity.body(), boundary)) {
                Entity child = entity(section);
                if (mediaType(child.header("content-type")).startsWith("multipart/") && depth >= MAX_DEPTH) {
                    skipped.add(name(child, parts.size() + skipped.size() + 1)
                            + " (multipart nested deeper than " + MAX_DEPTH + ")");
                    continue;
                }
                try {
                    collect(child, depth + 1, parts, skipped, budget);
                } catch (IllegalArgumentException e) {
                    skipped.add(name(child, parts.size() + skipped.size() + 1) + " (" + e.getMessage() + ")");
                }
            }
            return;
        }
        String filename = name(entity, parts.size() + skipped.size() + 1);
        String encoding = entity.header("content-transfer-encoding") == null ? "7bit"
                : entity.header("content-transfer-encoding").strip().toLowerCase(Locale.ROOT);
        byte[] raw = entity.body().getBytes(StandardCharsets.ISO_8859_1);
        byte[] body = switch (encoding) {
            case "7bit", "8bit", "binary" -> raw;
            case "base64" -> base64(raw);
            case "quoted-printable" -> quotedPrintable(raw);
            default -> null;
        };
        if (body == null) {
            skipped.add(filename + " (" + ("base64".equals(encoding) ? "base64 that does not decode" : encoding) + ")");
            return;
        }
        boolean compressed = isGzip(body);
        try {
            body = gunzip(body, budget.remaining);
            if (compressed) {
                budget.remaining -= body.length;
            }
        } catch (IllegalArgumentException e) {
            skipped.add(filename + " (" + e.getMessage() + ")");
            return;
        }
        if (compressed && isMime(body)) {
            if (depth >= MAX_DEPTH) {
                skipped.add(filename + " (multipart nested deeper than " + MAX_DEPTH + ")");
                return;
            }
            collect(entity(new String(body, StandardCharsets.ISO_8859_1)), depth + 1, parts, skipped, budget);
            return;
        }
        if (type.isEmpty() || "text/plain".equals(type) || "text/x-not-multipart".equals(type)
                || GZIP_TYPES.contains(type)) {
            type = sniff(body);
        }
        String mergeType = null;
        for (String header : MERGE_HEADERS) {
            if (entity.header(header) != null && !entity.header(header).isBlank()) {
                mergeType = entity.header(header);
                break;
            }
        }
        parts.add(new Part(type, filename, body, mergeType));
    }

    /**
     * {@code raw} decoded as quoted-printable (RFC 2045): soft line breaks dropped, {@code =XX}
     * turned into its byte, and any other {@code =} kept as it is, as Python's {@code quopri} does.
     */
    static byte[] quotedPrintable(byte[] raw) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(raw.length);
        int i = 0;
        while (i < raw.length) {
            byte b = raw[i];
            if (b != '=') {
                out.write(b);
                i++;
                continue;
            }
            int end = i + 1;
            while (end < raw.length && (raw[end] == ' ' || raw[end] == '\t')) {
                end++;
            }
            if (end < raw.length && raw[end] == '\r' && end + 1 < raw.length && raw[end + 1] == '\n') {
                i = end + 2;
            } else if (end < raw.length && raw[end] == '\n') {
                i = end + 1;
            } else if (end == raw.length) {
                i = end;
            } else if (i + 2 < raw.length && hex(raw[i + 1]) >= 0 && hex(raw[i + 2]) >= 0) {
                out.write(hex(raw[i + 1]) * 16 + hex(raw[i + 2]));
                i += 3;
            } else {
                out.write(b);
                i++;
            }
        }
        return out.toByteArray();
    }

    private static int hex(byte b) {
        return Character.digit(b, 16);
    }

    private static byte[] base64(byte[] raw) {
        try {
            return Base64.getMimeDecoder().decode(raw);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** The bodies between the delimiter lines of {@code boundary}; preamble and epilogue are dropped. */
    static List<String> split(String text, String boundary) {
        String delimiter = "--" + boundary;
        List<String> sections = new ArrayList<>();
        int start = -1;
        int position = 0;
        while (position <= text.length()) {
            int newline = text.indexOf('\n', position);
            int lineEnd = newline < 0 ? text.length() : newline;
            String line = text.substring(position, lineEnd).stripTrailing();
            if (line.startsWith(delimiter)) {
                String rest = line.substring(delimiter.length());
                if (rest.isEmpty() || "--".equals(rest)) {
                    if (start >= 0) {
                        sections.add(text.substring(start, Math.max(start, bodyEnd(text, position))));
                    }
                    if ("--".equals(rest)) {
                        return sections;
                    }
                    start = newline < 0 ? text.length() : newline + 1;
                }
            }
            if (newline < 0) {
                break;
            }
            position = newline + 1;
        }
        if (start >= 0) {
            sections.add(text.substring(start));
        }
        return sections;
    }

    /** Where a body ends before the delimiter line at {@code delimiterStart}: its line break belongs to the delimiter. */
    private static int bodyEnd(String text, int delimiterStart) {
        int end = delimiterStart;
        if (end > 0 && text.charAt(end - 1) == '\n') {
            end--;
            if (end > 0 && text.charAt(end - 1) == '\r') {
                end--;
            }
        }
        return end;
    }

    /** The headers of {@code text} up to the first blank line (or the first line that is not a header), and the rest. */
    private static Entity entity(String text) {
        Map<String, String> headers = new LinkedHashMap<>();
        String lastName = null;
        int position = 0;
        while (position < text.length()) {
            int newline = text.indexOf('\n', position);
            int lineEnd = newline < 0 ? text.length() : newline;
            int next = newline < 0 ? text.length() : newline + 1;
            String line = text.substring(position, lineEnd);
            if (line.endsWith("\r")) {
                line = line.substring(0, line.length() - 1);
            }
            if (line.isEmpty()) {
                position = next;
                break;
            }
            if ((line.charAt(0) == ' ' || line.charAt(0) == '\t') && lastName != null) {
                headers.put(lastName, headers.get(lastName) + " " + line.strip());
            } else if (HEADER_NAME.matcher(line).find()) {
                int colon = line.indexOf(':');
                lastName = line.substring(0, colon).strip().toLowerCase(Locale.ROOT);
                headers.putIfAbsent(lastName, line.substring(colon + 1).strip());
            } else {
                break;
            }
            position = next;
        }
        return new Entity(headers, text.substring(Math.min(position, text.length())));
    }

    private static String mediaType(String contentType) {
        if (contentType == null) {
            return "";
        }
        int semicolon = contentType.indexOf(';');
        return (semicolon < 0 ? contentType : contentType.substring(0, semicolon)).strip().toLowerCase(Locale.ROOT);
    }

    private static String parameter(String header, String name) {
        if (header == null) {
            return null;
        }
        Matcher matcher = PARAMETER.matcher(header);
        while (matcher.find()) {
            if (matcher.group(1).equalsIgnoreCase(name)) {
                return matcher.group(3) != null ? matcher.group(3).replaceAll("\\\\(.)", "$1") : matcher.group(2);
            }
        }
        return null;
    }

    /**
     * The part's file name: the Content-Disposition {@code filename} (or Content-Type {@code name})
     * with every character outside {@code [A-Za-z0-9._-]} replaced, or {@code part-NNN} by its number.
     */
    private static String name(Entity entity, int number) {
        String filename = parameter(entity.header("content-disposition"), "filename");
        if (filename == null) {
            filename = parameter(entity.header("content-type"), "name");
        }
        if (filename != null) {
            String safe = filename.replaceAll("[^A-Za-z0-9._-]", "_");
            if (!safe.isEmpty() && !".".equals(safe) && !"..".equals(safe)) {
                return safe;
            }
        }
        return String.format(Locale.ROOT, "part-%03d", number);
    }

    private static byte[] stripFirstLine(byte[] body, String prefix) {
        String head = new String(body, 0, Math.min(body.length, prefix.length()), StandardCharsets.ISO_8859_1);
        if (!head.equals(prefix)) {
            return body;
        }
        for (int i = prefix.length(); i < body.length; i++) {
            if (body[i] == '\n') {
                byte[] rest = new byte[body.length - i - 1];
                System.arraycopy(body, i + 1, rest, 0, rest.length);
                return rest;
            }
        }
        return new byte[0];
    }

    private static Map<String, String> startsWith() {
        Map<String, String> table = new LinkedHashMap<>();
        table.put("#include-once", "text/x-include-once-url");
        table.put("#include", "text/x-include-url");
        table.put("#!", SHELL);
        table.put("#cloud-config-archive", "text/cloud-config-archive");
        table.put("#cloud-config", CLOUD_CONFIG);
        table.put("#upstart-job", "text/upstart-job");
        table.put("#part-handler", "text/part-handler");
        table.put(BOOTHOOK_HEADER, BOOTHOOK);
        table.put("## template: jinja", "text/jinja2");
        return table;
    }
}
