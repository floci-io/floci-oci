package io.floci.oci.core.retrytoken;

import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageBatch;
import io.floci.core.storage.StorageFactory;
import io.floci.oci.core.common.Resettable;
import io.floci.oci.core.common.ServiceDescriptor;
import io.floci.oci.core.common.ServiceRegistry;
import io.floci.oci.core.storage.TenancyAwareStorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * Receipts of requests that carried an {@code opc-retry-token}. OCI: "Retry tokens expire after
 * 24 hours" (oci-go-sdk, every operation declaring the header). The window is fixed from the first
 * use and does not slide.
 *
 * <p>Each service's receipts live beside its resources: one {@link StorageFactory#createGlobal} store
 * per service storage key, so they follow that service's storage mode (a restart keeps or drops
 * receipts exactly when it keeps or drops the resources they describe). Stores are partitioned by
 * tenancy; keys already carry the region. Requests outside a registered service use
 * {@link #DEFAULT_STORAGE_KEY}.
 *
 * <p>{@code POST /_floci/state/reset} runs {@link #clear()} and then {@code StorageFactory.clearAll()}.
 * {@link #clear()} opens every service's store first, because stores open lazily and {@code clearAll()}
 * only empties stores already open: after a restart with persistent storage, receipt files not yet
 * touched would otherwise survive the reset. It also starts a new generation, so a request that began
 * before the reset cannot record its receipt after it. Either way, a retry never replays a response for
 * a resource the reset removed.
 */
@ApplicationScoped
public class RetryTokenStore implements Resettable {

    static final Duration TTL = Duration.ofHours(24);
    /**
     * How long a deleted OCID is remembered, so a create whose receipt is saved after its resource was
     * already deleted (the two raced) is saved invalidated. The race spans one request, not hours.
     */
    static final Duration DELETED_MEMORY = Duration.ofMinutes(10);

    private record Deletion(String workRequestId, Instant forgetAt) {
    }

    /** Recently deleted OCIDs (globally unique), with the delete's work request when it had one. */
    private final Map<String, Deletion> recentlyDeleted = new ConcurrentHashMap<>();
    static final String DEFAULT_STORAGE_KEY = "retrytokens";

    private final Function<String, StorageBackend<String, StoredRetryReceipt>> backendFor;
    private final Map<String, StorageBackend<String, StoredRetryReceipt>> backends = new ConcurrentHashMap<>();
    private final Supplier<List<String>> serviceStorageKeys;
    private final Clock clock;
    private long generation;

    @Inject
    public RetryTokenStore(StorageFactory storageFactory, ServiceRegistry serviceRegistry, Clock clock) {
        this(storageKey -> storageFactory.createGlobal(storageKey, storageKey + "-retrytokens.json",
                        new TypeReference<Map<String, StoredRetryReceipt>>() {}),
                () -> serviceRegistry.all().stream()
                        .map(ServiceDescriptor::storageKey)
                        .filter(Objects::nonNull)
                        .filter(key -> !key.isBlank())
                        .toList(),
                clock);
    }

    RetryTokenStore(Function<String, StorageBackend<String, StoredRetryReceipt>> backendFor,
                    Supplier<List<String>> serviceStorageKeys, Clock clock) {
        this.backendFor = backendFor;
        this.serviceStorageKeys = serviceStorageKeys;
        this.clock = clock;
    }

    /** The current reset generation; a request records its receipt only within the one it began in. */
    public synchronized long generation() {
        return generation;
    }

    /** The unexpired receipt for {@code key}, if a request with that token completed. */
    public Optional<StoredRetryReceipt> find(String storageKey, String key) {
        Instant now = clock.instant();
        return receipts(storageKey).get(key).filter(receipt -> now.isBefore(receipt.expiresAt()));
    }

    /**
     * Records a completed request begun in {@code startedIn}; empty when a reset happened since.
     * Expired receipts in the same tenancy are dropped on the way, never the key being saved.
     * Synchronized so a sweep cannot delete a receipt another request has just saved.
     */
    public synchronized Optional<StoredRetryReceipt> save(String storageKey, String key, long startedIn,
                                                          String fingerprint, int status, String contentType,
                                                          Map<String, List<String>> headers, String body,
                                                          String createdId) {
        if (startedIn != generation) {
            return Optional.empty();
        }
        StorageBackend<String, StoredRetryReceipt> receipts = receipts(storageKey);
        Instant now = clock.instant();
        StoredRetryReceipt fresh = new StoredRetryReceipt(fingerprint, status, contentType, headers, body,
                createdId, false, null, now, now.plus(TTL));
        Deletion deletion = createdId == null ? null : recentlyDeleted.get(createdId);
        StoredRetryReceipt receipt = deletion != null && now.isBefore(deletion.forgetAt())
                ? fresh.deleted(deletion.workRequestId())
                : fresh;
        List<String> expired = receipts.keys().stream()
                .filter(existing -> !existing.equals(key))
                .filter(existing -> receipts.get(existing)
                        .map(stored -> !now.isBefore(stored.expiresAt()))
                        .orElse(false))
                .toList();
        receipts.apply(StorageBatch.of(Map.of(key, receipt), expired));
        return Optional.of(receipt);
    }

    /**
     * Records a delete of {@code resourceId} against every unexpired receipt in the caller's tenancy that
     * created it. Without a work request the delete is complete and the receipts are invalidated:
     * "The provided retry token was used in an earlier request that resulted in a system update, but a
     * subsequent operation invalidated the token" ({@code 409 InvalidatedRetryToken}, Oracle's error
     * catalog). With one, an accepted delete can still fail (a compartment that is not empty), so the
     * receipts only remember it and {@link #resolveDeletion} settles it from the work request's outcome.
     * The OCID is also remembered for {@link #DELETED_MEMORY}, for a receipt saved after the delete.
     */
    public synchronized void deletedResource(String storageKey, String resourceId, String workRequestId) {
        StorageBackend<String, StoredRetryReceipt> receipts = receipts(storageKey);
        recordDeletion(receipts.keys(), receipts::get, updated -> receipts.apply(StorageBatch.puts(updated)),
                resourceId, workRequestId);
    }

    /**
     * Invalidates the receipts in {@code tenancyId} that created {@code resourceId}, for a resource removed
     * by a request that carries no tenancy of its own (an unsigned unsubscribe link) or as a side effect of
     * deleting another resource (the subscriptions of a deleted topic).
     */
    public synchronized void deletedResourceIn(String storageKey, String tenancyId, String resourceId) {
        StorageBackend<String, StoredRetryReceipt> receipts = receipts(storageKey);
        Set<String> keys = receipts instanceof TenancyAwareStorageBackend<StoredRetryReceipt> tenancyAware
                ? tenancyAware.keysForTenancy(tenancyId)
                : receipts.keys();
        recordDeletion(keys, key -> TenancyAwareStorageBackend.getIn(receipts, tenancyId, key),
                updated -> TenancyAwareStorageBackend.putAllIn(receipts, tenancyId, updated), resourceId, null);
    }

    private void recordDeletion(Set<String> keys, Function<String, Optional<StoredRetryReceipt>> read,
                                Consumer<Map<String, StoredRetryReceipt>> write, String resourceId,
                                String workRequestId) {
        Instant now = clock.instant();
        recentlyDeleted.values().removeIf(deletion -> !now.isBefore(deletion.forgetAt()));
        recentlyDeleted.put(resourceId, new Deletion(workRequestId, now.plus(DELETED_MEMORY)));
        Map<String, StoredRetryReceipt> updated = new LinkedHashMap<>();
        for (String key : keys) {
            read.apply(key)
                    .filter(receipt -> resourceId.equals(receipt.createdId()) && !receipt.invalidated()
                            && now.isBefore(receipt.expiresAt()))
                    .ifPresent(receipt -> updated.put(key, receipt.deleted(workRequestId)));
        }
        if (!updated.isEmpty()) {
            write.accept(updated);
        }
    }

    /**
     * Settles a pending delete from the status of {@code workRequestId}: SUCCEEDED invalidates the
     * receipt, FAILED or CANCELED forgets the delete, any other status (still running) changes nothing.
     * The status applies only while the receipt still names that work request: a later delete may have
     * replaced it, and an older delete's outcome must not overwrite the newer one's.
     */
    public synchronized StoredRetryReceipt resolveDeletion(String storageKey, String key, String workRequestId,
                                                           String terminalStatus) {
        StorageBackend<String, StoredRetryReceipt> receipts = receipts(storageKey);
        Optional<StoredRetryReceipt> current = receipts.get(key);
        if (current.isEmpty() || !workRequestId.equals(current.get().deletionWorkRequestId())) {
            return current.orElse(null);
        }
        StoredRetryReceipt settled = switch (terminalStatus) {
            case "SUCCEEDED" -> current.get().invalidate();
            case "FAILED", "CANCELED" -> current.get().deletionPending(null);
            default -> current.get();
        };
        if (settled != current.get()) {
            receipts.put(key, settled);
        }
        return settled;
    }

    /**
     * Opens every service's store, so the {@code StorageFactory.clearAll()} the reset runs next empties
     * receipt files this process never touched, and starts a new generation.
     */
    @Override
    public synchronized void clear() {
        recentlyDeleted.clear();
        Stream.concat(Stream.of(DEFAULT_STORAGE_KEY), serviceStorageKeys.get().stream())
                .distinct()
                .forEach(this::receipts);
        generation++;
    }

    private StorageBackend<String, StoredRetryReceipt> receipts(String storageKey) {
        return backends.computeIfAbsent(storageKey, backendFor);
    }
}
