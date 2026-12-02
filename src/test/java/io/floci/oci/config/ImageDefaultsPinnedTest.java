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
    /** A yml key ending in {@code image} ({@code image}, {@code server-image}, ...) and its value. */
    private static final Pattern YML_IMAGE = Pattern.compile(
            "^\\s*([A-Za-z0-9-]*image):\\s*\"?([^\"#\\s]+)\"?");

    @Test
    void applicationYmlImageDefaultsArePinned() throws IOException {
        List<String> images = new ArrayList<>();
        for (String line : Files.readAllLines(APPLICATION_YML)) {
            Matcher m = YML_IMAGE.matcher(line);
            if (m.find()) {
                images.add(m.group(1) + "=" + m.group(2));
                assertPinned(m.group(2), "application.yml " + m.group(1));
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
