package io.floci.oci.core.storage;

import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A reset finds the service of an unopened file by its name, so every store has to be named after its storage key. */
@QuarkusTest
class StorageResetFileNamesTest {

    private static final Pattern STORE = Pattern.compile("\\.create(?:Global)?\\(\\s*(\"[a-z]+\"|[A-Z_]+),\\s*"
            + "(?:\"([a-z-]+)\\.json\"|GLOBAL_STORE \\+ \"\\.json\")");

    @Inject
    StorageReset storageReset;

    @Test
    void everyStoreFileIsNamedAfterItsStorageKey() throws IOException {
        int stores = 0;
        for (Path source : sources()) {
            Matcher store = STORE.matcher(Files.readString(source));
            while (store.find()) {
                String name = store.group(2) == null ? "identity-workrequests" : store.group(2);
                for (String fileName : List.of(name + ".json", name + "-snapshot.json", name + ".wal")) {
                    Optional<String> key = storageReset.storageKey(fileName);
                    assertTrue(key.isPresent(), source + ": no service for " + fileName);
                    if (store.group(1).startsWith("\"")) {
                        assertEquals(store.group(1), "\"" + key.get() + "\"", source + ": " + fileName);
                    }
                }
                stores++;
            }
        }
        assertTrue(stores >= 70, "Found only " + stores + " stores");
    }

    private static List<Path> sources() throws IOException {
        try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
            return files.filter(file -> file.toString().endsWith(".java")).toList();
        }
    }
}
