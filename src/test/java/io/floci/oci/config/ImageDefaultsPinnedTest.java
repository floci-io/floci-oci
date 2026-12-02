package io.floci.oci.config;

import io.smallrye.config.WithDefault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Every container image default must name an exact tag. A moving tag ({@code latest},
 * {@code 2025-latest}, {@code latest-26ai}) is resolved once, on a machine's first pull, and never
 * re-pulled, so two installs of the same release could run different engines and an upstream
 * release could break a fresh install with no change here.
 */
class ImageDefaultsPinnedTest {

    private static final Path APPLICATION_YML = Path.of("src/main/resources/application.yml");
    /** A yml key ending in {@code image} ({@code image}, {@code server-image}, ...) and the raw rest of the line. */
    private static final Pattern YML_IMAGE = Pattern.compile("^\\s*([A-Za-z0-9-]*image):\\s*(.*)$");

    @Test
    void applicationYmlImageDefaultsArePinned() throws IOException {
        List<String> images = new ArrayList<>();
        for (String line : Files.readAllLines(APPLICATION_YML)) {
            Optional<Map.Entry<String, String>> image = ymlImage(line);
            if (image.isPresent()) {
                String key = image.get().getKey();
                String value = image.get().getValue();
                images.add(key + "=" + value);
                assertPinned(value, "application.yml " + key);
            }
        }
        assertTrue(images.stream().anyMatch(i -> i.startsWith("server-image=")),
                "expected the Functions server image in application.yml, found " + images);
        assertTrue(images.stream().anyMatch(i -> i.startsWith("image=container-registry.oracle.com/")),
                "expected the Autonomous Database image in application.yml, found " + images);
    }

    @Test
    void withDefaultImageDefaultsArePinned() {
        List<String> checked = new ArrayList<>();
        collect(EmulatorConfig.class, checked);
        assertTrue(checked.contains("FunctionsServiceConfig.serverImage"), "checked " + checked);
        assertTrue(checked.contains("DatabaseServiceConfig.image"), "checked " + checked);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "fnproject/fnserver:latest",
            "fnproject/fnserver",
            "container-registry.oracle.com/database/adb-free:latest-26ai",
            "mcr.microsoft.com/mssql/server:2025-latest",
            "localhost:5000/engine",
            "localhost:5000/engine:LATEST"})
    void movingTagsAreRejected(String image) {
        assertThrows(AssertionError.class, () -> assertPinned(image, "sample"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "fnproject/fnserver:0.3.770",
            "container-registry.oracle.com/database/adb-free:26.11.3.1-26ai",
            "postgres:{major}-alpine",
            "localhost:5000/engine:1.2",
            "registry:2",
            "busybox@sha256:0123456789abcdef"})
    void exactTagsAreAccepted(String image) {
        assertPinned(image, "sample");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "registry:latest",
            "fnproject/fnserver",
            "container-registry.oracle.com/database/adb-free:latest-26ai",
            "mcr.microsoft.com/mssql/server:2025-latest"})
    void movingTagsAreRejectedInEveryYmlQuotingStyle(String image) {
        for (String line : quotingStyles("registry-image", image)) {
            Map.Entry<String, String> parsed = ymlImage(line).orElseThrow(() -> new AssertionError("not parsed: " + line));
            assertEquals("registry-image", parsed.getKey(), line);
            assertEquals(image, parsed.getValue(), line);
            assertThrows(AssertionError.class, () -> assertPinned(parsed.getValue(), line), line);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"registry:2", "fnproject/fnserver:0.3.770", "postgres:{major}-alpine"})
    void exactTagsAreAcceptedInEveryYmlQuotingStyle(String image) {
        for (String line : quotingStyles("image", image)) {
            Map.Entry<String, String> parsed = ymlImage(line).orElseThrow(() -> new AssertionError("not parsed: " + line));
            assertEquals(image, parsed.getValue(), line);
            assertPinned(parsed.getValue(), line);
        }
    }

    @Test
    void linesWithoutAnImageValueAreSkipped() {
        assertEquals(Optional.empty(), ymlImage("    image:"));
        assertEquals(Optional.empty(), ymlImage("    image:   # set per service"));
        assertEquals(Optional.empty(), ymlImage("    image-pull-timeout-seconds: 300"));
        assertEquals(Optional.empty(), ymlImage("      # RNG into the image heap"));
    }

    private static List<String> quotingStyles(String key, String image) {
        List<String> lines = new ArrayList<>();
        for (String quoted : List.of(image, "\"" + image + "\"", "'" + image + "'")) {
            lines.add("      " + key + ": " + quoted);
            lines.add("      " + key + ": " + quoted + "  # a trailing comment");
            lines.add("      " + key + ":    " + quoted + "   ");
        }
        return lines;
    }

    /**
     * The key and scalar value of a yml line whose key ends in {@code image}, or empty when the line has no such
     * key or no value. Matching single or double quotes are stripped and a trailing {@code # comment} is dropped.
     */
    static Optional<Map.Entry<String, String>> ymlImage(String line) {
        Matcher m = YML_IMAGE.matcher(line);
        if (!m.matches()) {
            return Optional.empty();
        }
        String rest = m.group(2).trim();
        String value;
        if (rest.startsWith("\"") || rest.startsWith("'")) {
            char quote = rest.charAt(0);
            int close = rest.indexOf(quote, 1);
            value = close < 0 ? rest.substring(1) : rest.substring(1, close);
        } else {
            int comment = rest.startsWith("#") ? 0 : rest.indexOf(" #");
            value = comment < 0 ? rest : rest.substring(0, comment);
        }
        value = value.trim();
        return value.isEmpty() ? Optional.empty() : Optional.of(Map.entry(m.group(1), value));
    }

    private static void collect(Class<?> iface, List<String> checked) {
        for (Method method : iface.getDeclaredMethods()) {
            WithDefault annotation = method.getAnnotation(WithDefault.class);
            if (annotation != null && method.getName().toLowerCase(Locale.ROOT).endsWith("image")) {
                checked.add(iface.getSimpleName() + "." + method.getName());
                assertPinned(annotation.value(), "@WithDefault on " + iface.getSimpleName() + "." + method.getName());
            }
        }
        for (Class<?> nested : iface.getDeclaredClasses()) {
            if (nested.isInterface()) {
                collect(nested, checked);
            }
        }
    }

    static void assertPinned(String image, String where) {
        if (image.contains("@sha256:")) {
            return;
        }
        int slash = image.lastIndexOf('/');
        int colon = image.lastIndexOf(':');
        assertTrue(colon > slash, where + ": " + image + " has no tag, so it pulls latest");
        String tag = image.substring(colon + 1).toLowerCase(Locale.ROOT);
        assertFalse(tag.equals("latest") || tag.endsWith("-latest") || tag.startsWith("latest-"),
                where + ": " + image + " uses a moving tag; pin an exact version");
    }
}
