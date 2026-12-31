package io.floci.oci.services.connectorhub;

import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageFactory;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.CompartmentUsage;
import io.floci.oci.core.common.Etags;
import io.floci.oci.core.common.OciContext;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.common.Ocids;
import io.floci.oci.core.common.ServiceDescriptor;
import io.floci.oci.core.common.ServiceRegistry;
import io.floci.oci.core.common.Timestamps;
import io.floci.oci.core.storage.TenancyAwareStorageBackend;
import io.floci.oci.core.workrequest.WorkRequestService;
import io.floci.oci.services.connectorhub.model.StoredServiceConnector;
import io.floci.oci.services.objectstorage.ObjectStorageService;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Connector Hub's connectors and how far each has moved its data; {@link ConnectorRunner} moves it. A change
 * completes at once and records a {@code SUCCEEDED} work request.
 *
 * <p>A connector whose source, target or function does not exist is still created: OCI documents a first run that
 * fails and moves the data once that is resolved, so only the shape of the request is checked here.
 */
@ApplicationScoped
public class ConnectorHubService implements Resettable, CompartmentUsage {

    private static final Logger LOG = Logger.getLogger(ConnectorHubService.class);

    static final String WR_SERVICE = "connectorhub";
    /** Terraform finds the connector in a work request by an entity type containing "serviceconnector". */
    private static final String ENTITY_TYPE = "serviceConnector";
    private static final Set<String> LIFECYCLE_STATES = Set.of("CREATING", "UPDATING", "ACTIVE", "INACTIVE",
            "NEEDS_ATTENTION", "DELETING", "DELETED", "FAILED");

    /** An active connector and the partition its data is in. */
    record Active(String tenancyId, String region, StoredServiceConnector connector) {
    }

    private final StorageBackend<String, StoredServiceConnector> connectors;
    private final EmulatorConfig config;
    private final ServiceRegistry serviceRegistry;
    private final WorkRequestService workRequests;
    private final OciContext ociContext;
    private final Supplier<String> namespace;
    private final Clock clock;

    /** The clock is the system's, not the shared bean: it is compared with the times other services stamp data with. */
    @Inject
    public ConnectorHubService(StorageFactory storageFactory, EmulatorConfig config, ServiceRegistry serviceRegistry,
                               WorkRequestService workRequests, OciContext ociContext,
                               ObjectStorageService objectStorage) {
        this(storageFactory.create("connectorhub", "connectorhub-connectors.json",
                        new TypeReference<Map<String, StoredServiceConnector>>() {}),
                config, serviceRegistry, workRequests, ociContext, objectStorage::namespace, Clock.systemUTC());
    }

    ConnectorHubService(StorageBackend<String, StoredServiceConnector> connectors, EmulatorConfig config,
                        ServiceRegistry serviceRegistry, WorkRequestService workRequests, OciContext ociContext,
                        Supplier<String> namespace, Clock clock) {
        this.connectors = connectors;
        this.config = config;
        this.serviceRegistry = serviceRegistry;
        this.workRequests = workRequests;
        this.ociContext = ociContext;
        this.namespace = namespace;
        this.clock = clock;
    }

    void onStart(@Observes StartupEvent ev) {
        serviceRegistry.register(ServiceDescriptor.builder("connectorhub")
                .enabled(config.services().connectorhub().enabled())
                .storageKey("connectorhub")
                .resourceClasses(ConnectorHubController.class)
                .build());
    }

    @Override
    public synchronized void clear() {
        connectors.clear();
    }

    @Override
    public List<String> resourcesIn(String tenancyId, String compartmentId) {
        return CompartmentUsage.live(connectors, tenancyId, compartmentId, StoredServiceConnector::getCompartmentId,
                StoredServiceConnector::getLifecycleState, connector -> "connector " + connector.getId()).toList();
    }

    // ── Connectors ─────────────────────────────────────────────────────────────

    public synchronized String create(Map<String, Object> details) {
        StoredServiceConnector connector = new StoredServiceConnector();
        connector.setCompartmentId(ConnectorHubRequests.requireString(details, "compartmentId", "compartmentId"));
        connector.setDisplayName(ConnectorHubRequests.requireString(details, "displayName", "displayName"));
        connector.setDescription(ConnectorHubRequests.string(details, "description"));
        connector.setSource(ConnectorHubRequests.source(details));
        connector.setTasks(ConnectorHubRequests.tasks(details, connector.getSource()));
        connector.setTarget(ConnectorHubRequests.target(details, namespace.get()));
        connector.setFreeformTags(ConnectorHubRequests.tags(details, "freeformTags"));
        connector.setDefinedTags(ConnectorHubRequests.tags(details, "definedTags"));
        connector.setId(Ocids.generate("serviceconnector", ociContext.realm(), ociContext.regionCode()));
        connector.setLifecycleState("ACTIVE");
        String now = clock.instant().toString();
        connector.setTimeCreated(now);
        start(connector, now);
        LOG.infov("createServiceConnector {0} ({1})", connector.getDisplayName(), connector.getId());
        return store(connector, now, "CREATE_SERVICE_CONNECTOR", "CREATED");
    }

    /** A deleted connector is still returned, as DELETED. */
    public StoredServiceConnector get(String serviceConnectorId) {
        return connectors.get(serviceConnectorId).orElseThrow(() -> notFound(serviceConnectorId));
    }

    public List<StoredServiceConnector> list(String compartmentId, String lifecycleState, String displayName,
                                             String sortBy, String sortOrder) {
        ConnectorHubRequests.requireEnum(lifecycleState, LIFECYCLE_STATES, "lifecycleState");
        ConnectorHubRequests.requireEnum(sortBy, Set.of("timeCreated", "displayName"), "sortBy");
        ConnectorHubRequests.requireEnum(sortOrder, ConnectorHubRequests.SORT_ORDERS, "sortOrder");
        boolean byName = "displayName".equals(sortBy);
        Comparator<StoredServiceConnector> order = byName
                ? Comparator.comparing(StoredServiceConnector::getDisplayName)
                : Timestamps.byTime(StoredServiceConnector::getTimeCreated);
        if (sortOrder != null ? "DESC".equals(sortOrder) : !byName) {
            order = order.reversed();
        }
        return connectors.scan(k -> true).stream()
                .filter(connector -> compartmentId.equals(connector.getCompartmentId()))
                .filter(connector -> lifecycleState == null || lifecycleState.equals(connector.getLifecycleState()))
                .filter(connector -> displayName == null || displayName.equals(connector.getDisplayName()))
                .sorted(order)
                .toList();
    }

    /**
     * "When a source, task, or target configuration is updated, the connector is internally reset" (overview.htm):
     * it behaves as if it were new. Naming the configuration it already has changes nothing.
     */
    public String update(String serviceConnectorId, Map<String, Object> details, String ifMatch) {
        return change(serviceConnectorId, ifMatch, "UPDATE_SERVICE_CONNECTOR", "UPDATED", connector -> {
            String displayName = ConnectorHubRequests.string(details, "displayName");
            if (displayName != null) {
                connector.setDisplayName(displayName);
            }
            if (details.containsKey("description")) {
                connector.setDescription(ConnectorHubRequests.string(details, "description"));
            }
            if (details.get("freeformTags") != null) {
                connector.setFreeformTags(ConnectorHubRequests.tags(details, "freeformTags"));
            }
            if (details.get("definedTags") != null) {
                connector.setDefinedTags(ConnectorHubRequests.tags(details, "definedTags"));
            }
            List<Object> before = List.of(connector.getSource(), connector.getTasks(), connector.getTarget());
            if (details.get("source") != null) {
                connector.setSource(ConnectorHubRequests.source(details));
            }
            if (details.get("target") != null) {
                connector.setTarget(ConnectorHubRequests.target(details, namespace.get()));
            }
            Map<String, Object> tasks = new LinkedHashMap<>();
            tasks.put("tasks", details.get("tasks") != null ? details.get("tasks") : connector.getTasks());
            connector.setTasks(ConnectorHubRequests.tasks(tasks, connector.getSource()));
            if (!before.equals(List.of(connector.getSource(), connector.getTasks(), connector.getTarget()))) {
                start(connector, clock.instant().toString());
            }
        });
    }

    public String activate(String serviceConnectorId, String ifMatch) {
        return change(serviceConnectorId, ifMatch, "ACTIVATE_SERVICE_CONNECTOR", "UPDATED",
                connector -> move(connector, "INACTIVE", "ACTIVE"));
    }

    public String deactivate(String serviceConnectorId, String ifMatch) {
        return change(serviceConnectorId, ifMatch, "DEACTIVATE_SERVICE_CONNECTOR", "UPDATED",
                connector -> move(connector, "ACTIVE", "INACTIVE"));
    }

    /** The API has no operation type for a move, so its work request is an update. */
    public String changeCompartment(String serviceConnectorId, String compartmentId, String ifMatch) {
        return change(serviceConnectorId, ifMatch, "UPDATE_SERVICE_CONNECTOR", "UPDATED",
                connector -> connector.setCompartmentId(compartmentId));
    }

    public String delete(String serviceConnectorId, String ifMatch) {
        return change(serviceConnectorId, ifMatch, "DELETE_SERVICE_CONNECTOR", "DELETED",
                connector -> connector.setLifecycleState("DELETED"));
    }

    private static void move(StoredServiceConnector connector, String from, String to) {
        if (!from.equals(connector.getLifecycleState())) {
            throw OciException.incorrectState("Connector " + connector.getId() + " is "
                    + connector.getLifecycleState() + ", not " + from);
        }
        connector.setLifecycleState(to);
    }

    private synchronized String change(String serviceConnectorId, String ifMatch, String operation, String action,
                                       Consumer<StoredServiceConnector> change) {
        StoredServiceConnector connector = new StoredServiceConnector(get(serviceConnectorId));
        if ("DELETED".equals(connector.getLifecycleState())) {
            throw notFound(serviceConnectorId);
        }
        Etags.checkIfMatch(ifMatch, connector.getEtag());
        change.accept(connector);
        return store(connector, clock.instant().toString(), operation, action);
    }

    private String store(StoredServiceConnector connector, String now, String operation, String action) {
        connector.setTimeUpdated(now);
        connector.setEtag(Etags.newEtag());
        connectors.put(connector.getId(), connector);
        return workRequests.succeeded(WR_SERVICE, operation, connector.getCompartmentId(),
                List.of(WorkRequestService.resource(ENTITY_TYPE, action, connector.getId(),
                        "/20200909/serviceConnectors/" + connector.getId())));
    }

    private static void start(StoredServiceConnector connector, String now) {
        connector.setGeneration(UUID.randomUUID().toString());
        connector.setReadFrom(now);
        connector.setPositions(new LinkedHashMap<>());
    }

    // ── For the runner ─────────────────────────────────────────────────────────

    /** The active connectors of every tenancy and region. */
    List<Active> active() {
        List<Active> active = new ArrayList<>();
        TenancyAwareStorageBackend.entriesByPartition(connectors, TenancyAwareStorageBackend.regionalPartition(
                config.defaultTenancyId(), config.defaultRegion())).forEach((partition, stored) -> {
            String region = TenancyAwareStorageBackend.regionOf(partition).orElse(config.defaultRegion());
            for (StoredServiceConnector connector : stored.values()) {
                if ("ACTIVE".equals(connector.getLifecycleState())) {
                    active.add(new Active(TenancyAwareStorageBackend.tenancyOf(partition), region, connector));
                }
            }
        });
        return active;
    }

    /** Whether the connector still moves data with the configuration of {@code generation}. */
    boolean runs(String serviceConnectorId, String generation) {
        return connectors.get(serviceConnectorId)
                .filter(connector -> "ACTIVE".equals(connector.getLifecycleState()))
                .filter(connector -> generation.equals(connector.getGeneration()))
                .isPresent();
    }

    /**
     * Records what has been delivered, so a restart goes on from there. Leaves a connector alone that was reset,
     * deleted or removed meanwhile; one that was only deactivated keeps its place for when it is activated.
     */
    synchronized void delivered(String serviceConnectorId, String generation, Map<String, Long> positions) {
        connectors.get(serviceConnectorId)
                .filter(connector -> generation.equals(connector.getGeneration()))
                .ifPresent(stored -> {
                    StoredServiceConnector connector = new StoredServiceConnector(stored);
                    connector.setPositions(new LinkedHashMap<>(positions));
                    connectors.put(serviceConnectorId, connector);
                });
    }

    private static OciException notFound(String serviceConnectorId) {
        return OciException.notAuthorizedOrNotFound(
                "Authorization failed or requested resource not found: connector " + serviceConnectorId);
    }
}
