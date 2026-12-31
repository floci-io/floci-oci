package io.floci.oci.core.workrequest;

import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageFactory;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.OciContext;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.common.Ocids;
import io.floci.oci.core.common.ServiceDescriptor;
import io.floci.oci.core.common.ServiceRegistry;
import io.floci.oci.core.storage.TenancyAwareStorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Shared work-request plane: OCI's async-operation record store. Services create a
 * work request when returning {@code 202} + {@code opc-work-request-id}; clients and
 * Terraform poll it until terminal. Most emulated operations complete synchronously, so the
 * typical call is {@link #succeeded}, and the record carries populated {@code resources}
 * and a {@code timeFinished}. Terraform's retry predicates spin until both are present,
 * which is what an operation that really runs in the background ({@link #inProgress},
 * then {@link #finish}) relies on.
 *
 * <p>Work requests are partitioned by owning service ({@link StoredWorkRequest#getService()})
 * because each OCI service exposes its own {@code /workRequests} listing; a queue work
 * request must not appear in Identity's list.
 *
 * <p>The terminal success status differs per service on real OCI: Identity, Queue and
 * Streaming use {@code SUCCEEDED}; Object Storage uses {@code COMPLETED}.
 */
@ApplicationScoped
public class WorkRequestService {

    private static final Logger LOG = Logger.getLogger(WorkRequestService.class);

    public static final String STORAGE_KEY = "workrequests";
    /** The name of the global store's file, without its extension. */
    public static final String GLOBAL_STORE = "identity-workrequests";

    /** The one service whose work requests predate the global store; see the migration below. */
    private static final String LEGACY_GLOBAL_SERVICE = "identity";

    private final StorageBackend<String, StoredWorkRequest> store;
    private final StorageBackend<String, StoredWorkRequest> globalStore;
    private final OciContext ociContext;
    private final ServiceRegistry serviceRegistry;

    @Inject
    public WorkRequestService(StorageFactory storageFactory, OciContext ociContext,
                              ServiceRegistry serviceRegistry) {
        this.ociContext = ociContext;
        this.serviceRegistry = serviceRegistry;
        this.store = storageFactory.create(STORAGE_KEY, "workrequests.json",
                new TypeReference<Map<String, StoredWorkRequest>>() {});
        this.globalStore = storageFactory.createGlobal(STORAGE_KEY,
                GLOBAL_STORE + ".json",
                new TypeReference<Map<String, StoredWorkRequest>>() {});
        storageFactory.afterLoad(this::moveIdentityWorkRequestsToGlobalStore);
    }

    /** Storage-injecting constructor for tests. */
    public WorkRequestService(StorageBackend<String, StoredWorkRequest> store, EmulatorConfig config) {
        this(store, store, config, new ServiceRegistry());
    }

    WorkRequestService(StorageBackend<String, StoredWorkRequest> store,
                       StorageBackend<String, StoredWorkRequest> globalStore, EmulatorConfig config,
                       ServiceRegistry serviceRegistry) {
        this.store = store;
        this.globalStore = globalStore;
        this.serviceRegistry = serviceRegistry;
        this.ociContext = OciContext.fromConfig(config);
    }

    /**
     * Records an already-completed operation with terminal status {@code SUCCEEDED} and
     * returns its work-request OCID, the value for the {@code opc-work-request-id} header.
     */
    public String succeeded(String service, String operationType, String compartmentId,
                            List<StoredWorkRequest.Resource> resources) {
        return completed(service, operationType, compartmentId, resources, "SUCCEEDED");
    }

    /** Records a completed operation with a service-specific terminal status. */
    public String completed(String service, String operationType, String compartmentId,
                            List<StoredWorkRequest.Resource> resources, String terminalStatus) {
        StoredWorkRequest wr = base(service, operationType, compartmentId, resources);
        wr.setStatus(terminalStatus);
        wr.setPercentComplete(100.0f);
        String now = Instant.now().toString();
        wr.setTimeStarted(now);
        wr.setTimeFinished(now);
        storeFor(service).put(wr.getId(), wr);
        LOG.debugf("workRequest %s: %s %s (%s)", wr.getId(), operationType, terminalStatus, service);
        return wr.getId();
    }

    /**
     * Records an operation that is still running: {@code IN_PROGRESS}, 0%, started, no
     * {@code timeFinished}. The resources must already be populated: Terraform reads them once
     * right after the create to learn the new resource's identifier. Close it with
     * {@link #finish}.
     */
    public String inProgress(String service, String operationType, String compartmentId,
                             List<StoredWorkRequest.Resource> resources) {
        StoredWorkRequest wr = base(service, operationType, compartmentId, resources);
        wr.setStatus("IN_PROGRESS");
        wr.setPercentComplete(0.0f);
        wr.setTimeStarted(Instant.now().toString());
        storeFor(service).put(wr.getId(), wr);
        LOG.debugv("workRequest {0}: {1} IN_PROGRESS ({2})", wr.getId(), operationType, service);
        return wr.getId();
    }

    /**
     * Moves an in-progress work request to {@code terminalStatus}. Takes the owning tenancy and
     * region explicitly because async workers run outside any request scope; work-request OCIDs
     * are global, so the region comes from the resource the work request is about. A work
     * request that is missing or already finished is left untouched. A global service's work
     * request is found in the tenancy's partition of the global store, whatever the region.
     *
     * @return the work request this call finished, empty when it had nothing to finish
     */
    public Optional<StoredWorkRequest> finish(String tenancyId, String region, String workRequestId,
                                              String terminalStatus) {
        return finish(tenancyId, region, workRequestId, terminalStatus, List.of());
    }

    /** Like {@link #finish(String, String, String, String)}, recording the errors that explain a failure. */
    public Optional<StoredWorkRequest> finish(String tenancyId, String region, String workRequestId,
                                              String terminalStatus, List<StoredWorkRequest.ErrorEntry> errors) {
        StorageBackend<String, StoredWorkRequest> target = store;
        String partition = TenancyAwareStorageBackend.regionalPartition(tenancyId, region);
        Optional<StoredWorkRequest> found = TenancyAwareStorageBackend.getIn(store, partition, workRequestId);
        if (found.isEmpty() && globalStore != store) {
            target = globalStore;
            partition = tenancyId;
            found = TenancyAwareStorageBackend.getIn(globalStore, partition, workRequestId);
        }
        if (found.isEmpty()) {
            LOG.warnv("workRequest {0} not found in tenancy {1}, region {2}; cannot mark it {3}",
                    workRequestId, tenancyId, region, terminalStatus);
            return Optional.empty();
        }
        StoredWorkRequest wr = found.get();
        if (wr.getTimeFinished() != null) {
            return Optional.empty();
        }
        wr.setStatus(terminalStatus);
        if (!errors.isEmpty()) {
            wr.setErrors(new ArrayList<>(errors));
        }
        if ("SUCCEEDED".equals(terminalStatus)) {
            wr.setPercentComplete(100.0f);
        }
        wr.setTimeFinished(Instant.now().toString());
        TenancyAwareStorageBackend.putIn(target, partition, workRequestId, wr);
        LOG.debugv("workRequest {0}: {1} ({2})", workRequestId, terminalStatus, wr.getService());
        return Optional.of(wr);
    }

    /** Records a failed operation and returns its work-request OCID. */
    public String failed(String service, String operationType, String compartmentId,
                         List<StoredWorkRequest.Resource> resources) {
        return failed(service, operationType, compartmentId, resources, List.of());
    }

    /** Records a failed operation with the errors that explain it; returns its OCID. */
    public String failed(String service, String operationType, String compartmentId,
                         List<StoredWorkRequest.Resource> resources,
                         List<StoredWorkRequest.ErrorEntry> errors) {
        StoredWorkRequest wr = base(service, operationType, compartmentId, resources);
        wr.setErrors(new ArrayList<>(errors));
        wr.setStatus("FAILED");
        wr.setPercentComplete(0.0f);
        String now = Instant.now().toString();
        wr.setTimeStarted(now);
        wr.setTimeFinished(now);
        storeFor(service).put(wr.getId(), wr);
        return wr.getId();
    }

    public StoredWorkRequest get(String workRequestId) {
        return store.get(workRequestId)
                .or(() -> globalStore.get(workRequestId))
                .orElseThrow(() -> OciException.notAuthorizedOrNotFound(
                        "Work request not found or not authorized: " + workRequestId));
    }

    /** Get scoped to a service: foreign-service work requests read as not found. */
    public StoredWorkRequest get(String service, String workRequestId) {
        StoredWorkRequest wr = get(workRequestId);
        if (service != null && wr.getService() != null && !service.equals(wr.getService())) {
            throw OciException.notAuthorizedOrNotFound(
                    "Work request not found or not authorized: " + workRequestId);
        }
        return wr;
    }

    public List<StoredWorkRequest> list(String service, String compartmentId) {
        return storeFor(service).scan(k -> true).stream()
                .filter(wr -> service == null || service.equals(wr.getService()))
                .filter(wr -> compartmentId == null || compartmentId.equals(wr.getCompartmentId()))
                .toList();
    }

    /**
     * Identity work requests written before Identity became global sit in the regional store;
     * moves them into the global one, keeping their tenancy.
     */
    void moveIdentityWorkRequestsToGlobalStore() {
        if (store == globalStore) {
            return;
        }
        Map<String, Map<String, StoredWorkRequest>> byPartition = new LinkedHashMap<>();
        TenancyAwareStorageBackend.entriesByPartition(store).forEach((partition, records) ->
                records.forEach((key, wr) -> {
                    if (LEGACY_GLOBAL_SERVICE.equals(wr.getService())) {
                        byPartition.computeIfAbsent(partition, p -> new LinkedHashMap<>()).put(key, wr);
                    }
                }));
        if (byPartition.isEmpty()) {
            return;
        }
        // Copy and persist before deleting, so an interrupted move duplicates rather than loses.
        byPartition.forEach((partition, records) -> TenancyAwareStorageBackend.putAllIn(
                globalStore, TenancyAwareStorageBackend.tenancyOf(partition), records));
        globalStore.flush();
        byPartition.forEach((partition, records) ->
                TenancyAwareStorageBackend.deleteAllIn(store, partition, records.keySet()));
        store.flush();
        LOG.infov("Moved {0} Identity work requests into the global store",
                byPartition.values().stream().mapToInt(Map::size).sum());
    }

    /**
     * A service that registers itself as global keeps its work requests in the tenancy-wide
     * store; every other service's are regional.
     */
    private StorageBackend<String, StoredWorkRequest> storeFor(String service) {
        boolean global = serviceRegistry.byName(service).map(ServiceDescriptor::global).orElse(false);
        return global ? globalStore : store;
    }

    public static StoredWorkRequest.Resource resource(String entityType, String actionType,
                                                      String identifier, String entityUri) {
        return new StoredWorkRequest.Resource(entityType, actionType, identifier, entityUri);
    }

    private StoredWorkRequest base(String service, String operationType, String compartmentId,
                                   List<StoredWorkRequest.Resource> resources) {
        StoredWorkRequest wr = new StoredWorkRequest();
        wr.setId(Ocids.generateGlobal("coreservicesworkrequest", ociContext.realm()));
        wr.setService(service);
        wr.setOperationType(operationType);
        wr.setCompartmentId(compartmentId);
        wr.setTimeAccepted(Instant.now().toString());
        wr.setResources(resources == null ? List.of() : resources);
        return wr;
    }
}
