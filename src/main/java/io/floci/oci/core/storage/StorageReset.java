package io.floci.oci.core.storage;

import io.floci.core.storage.StorageException;
import io.floci.core.storage.StorageFactory;
import io.floci.core.storage.StorageSettings;
import io.floci.oci.core.common.ServiceDescriptor;
import io.floci.oci.core.common.ServiceRegistry;
import io.floci.oci.core.retrytoken.RetryTokenStore;
import io.floci.oci.core.workrequest.WorkRequestService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Clears the stores of every service, including the files of stores that no request has opened since startup.
 *
 * <p>Only files that a service of this emulator writes in its current mode are deleted. The files of a service in
 * {@code memory} mode stay: they are seeds ({@code storage.memory.load-on-start}) or come from a run in another
 * mode. So does everything else in the data directory.
 */
@ApplicationScoped
public class StorageReset {

    private static final Pattern LOCK_FILE = Pattern.compile("\\.floci(-[A-Za-z0-9-]+)?\\.lock");

    private final StorageFactory storageFactory;
    private final ServiceRegistry serviceRegistry;

    @Inject
    public StorageReset(StorageFactory storageFactory, ServiceRegistry serviceRegistry) {
        this.storageFactory = storageFactory;
        this.serviceRegistry = serviceRegistry;
    }

    /**
     * Fails when {@link #clear()} would refuse the data directory because another emulator uses it too. A reset
     * calls this before it removes the first container, so a refused reset changes nothing.
     */
    // floci-core has this check as StorageFactory.checkResetAllowed() after 0.6.1.
    public void requireAllowed() {
        if (inMemory() || Files.notExists(storageFactory.dataPath())) {
            return;
        }
        Path own = storageFactory.lockFile().getFileName();
        List<Path> others = entries().stream()
                .filter(entry -> LOCK_FILE.matcher(entry.getFileName().toString()).matches()
                        && !entry.getFileName().equals(own) && !Files.isDirectory(entry))
                .toList();
        if (!others.isEmpty()) {
            throw new StorageException("Refusing to reset " + storageFactory.dataPath() + ": another emulator uses it too ("
                    + others.getFirst().getFileName() + "). Set FLOCI_OCI_STORAGE_PERSISTENT_PATH to a separate directory.");
        }
    }

    public void clear() {
        if (inMemory() || Files.notExists(storageFactory.dataPath())) {
            storageFactory.clearAll();
            return;
        }
        Set<Path> kept = entries().stream()
                .filter(entry -> Files.isDirectory(entry) || !isStored(entry.getFileName().toString()))
                .collect(Collectors.toSet());
        storageFactory.clearAll(kept);
    }

    private boolean inMemory() {
        return storageKeys().allMatch(this::inMemory);
    }

    private boolean inMemory(String storageKey) {
        return StorageSettings.MEMORY.equals(storageFactory.mode(storageKey));
    }

    private boolean isStored(String fileName) {
        return storageKey(fileName).filter(key -> !inMemory(key)).isPresent();
    }

    /** The storage key of the service a file belongs to: every store file is named after its key, except one. */
    Optional<String> storageKey(String fileName) {
        if (belongsTo(WorkRequestService.GLOBAL_STORE, fileName)) {
            return Optional.of(WorkRequestService.STORAGE_KEY);
        }
        return storageKeys().filter(key -> belongsTo(key, fileName)).findFirst();
    }

    private static boolean belongsTo(String prefix, String fileName) {
        return fileName.startsWith(prefix + ".") || fileName.startsWith(prefix + "-");
    }

    private Stream<String> storageKeys() {
        return Stream.concat(Stream.of(WorkRequestService.STORAGE_KEY, RetryTokenStore.DEFAULT_STORAGE_KEY),
                serviceRegistry.all().stream().filter(ServiceDescriptor::supportsStorage).map(ServiceDescriptor::storageKey));
    }

    private List<Path> entries() {
        try (Stream<Path> entries = Files.list(storageFactory.dataPath())) {
            return entries.toList();
        } catch (IOException e) {
            throw new StorageException("Failed to list " + storageFactory.dataPath(), e);
        }
    }
}
