package io.floci.oci.services.integration;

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
import io.floci.oci.core.workrequest.WorkRequestService;
import io.floci.oci.services.integration.model.StoredIntegrationInstance;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

import java.net.URI;
import java.time.Clock;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Oracle Integration, API version {@code 20190131}: the management plane of Integration instances. No integration
 * runs behind one. Every operation completes at once and records a {@code SUCCEEDED} work request, which the
 * service's own {@code /workRequests} serves.
 */
@ApplicationScoped
public class IntegrationService implements Resettable, CompartmentUsage {

    static final String WR_SERVICE = "integration";
    static final String API_PREFIX = "/20190131";
    /** Terraform finds the instance in a work request by an entity type containing "integration". */
    static final String ENTITY_TYPE = "integrationInstance";
    static final Set<String> SORT_ORDERS = Set.of("ASC", "DESC");

    private static final String ACTIVE = "ACTIVE";
    private static final String INACTIVE = "INACTIVE";
    private static final String DELETED = "DELETED";
    private static final String BY_NAME = "DISPLAYNAME";
    private static final String UPDATE = "UPDATE_INTEGRATION_INSTANCE";
    private static final String UPDATED = "UPDATED";
    private static final Set<String> LIFECYCLE_STATES =
            Set.of("CREATING", "UPDATING", ACTIVE, INACTIVE, "DELETING", DELETED, "FAILED");
    private static final Set<String> SORT_FIELDS = Set.of("TIMECREATED", BY_NAME);
    private static final Set<String> TYPES =
            Set.of("STANDARD", "ENTERPRISE", "STANDARDX", "ENTERPRISEX", "HEALTHCARE");
    private static final Set<String> SHAPES = Set.of("DEVELOPMENT", "PRODUCTION");
    private static final Set<String> CONSUMPTION_MODELS = Set.of("UCM", "GOV", "OIC4SAAS");
    private static final Set<String> RETENTION_PERIODS = Set.of("MONTHS_1", "MONTHS_3", "MONTHS_6");

    private final StorageBackend<String, StoredIntegrationInstance> instances;
    private final EmulatorConfig config;
    private final ServiceRegistry serviceRegistry;
    private final WorkRequestService workRequests;
    private final OciContext ociContext;
    private final Clock clock;

    @Inject
    public IntegrationService(StorageFactory storageFactory, EmulatorConfig config, ServiceRegistry serviceRegistry,
                              WorkRequestService workRequests, OciContext ociContext) {
        this(storageFactory.create("integration", "integration-instances.json",
                        new TypeReference<Map<String, StoredIntegrationInstance>>() {}),
                config, serviceRegistry, workRequests, ociContext, Clock.systemUTC());
    }

    /** Storage-injecting constructor for tests. */
    IntegrationService(StorageBackend<String, StoredIntegrationInstance> instances, EmulatorConfig config,
                       ServiceRegistry serviceRegistry, WorkRequestService workRequests, OciContext ociContext,
                       Clock clock) {
        this.instances = instances;
        this.config = config;
        this.serviceRegistry = serviceRegistry;
        this.workRequests = workRequests;
        this.ociContext = ociContext;
        this.clock = clock;
    }

    void onStart(@Observes StartupEvent ev) {
        serviceRegistry.register(ServiceDescriptor.builder("integration")
                .enabled(config.services().integration().enabled())
                .storageKey("integration")
                .resourceClasses(IntegrationController.class)
                .build());
    }

    @Override
    public synchronized void clear() {
        instances.clear();
    }

    @Override
    public List<String> resourcesIn(String tenancyId, String compartmentId) {
        return CompartmentUsage.live(instances, tenancyId, compartmentId,
                StoredIntegrationInstance::getCompartmentId, StoredIntegrationInstance::getLifecycleState,
                instance -> "integration instance " + instance.getId()).toList();
    }

    /** Creates an instance and returns its work request: CreateIntegrationInstance has no response body. */
    public synchronized String create(Map<String, Object> details) {
        String displayName = IntegrationRequests.requireString(details, "displayName");
        String compartmentId = IntegrationRequests.requireString(details, "compartmentId");
        String type = IntegrationRequests.require(
                IntegrationRequests.choice(details, "integrationInstanceType", TYPES), "integrationInstanceType");
        boolean byol = IntegrationRequests.require(IntegrationRequests.bool(details, "isByol"), "isByol");
        int messagePacks = IntegrationRequests.require(IntegrationRequests.messagePacks(details), "messagePacks");
        String shape = IntegrationRequests.choice(details, "shape", SHAPES);
        String consumptionModel = IntegrationRequests.choice(details, "consumptionModel", CONSUMPTION_MODELS);
        if (IntegrationRequests.string(details, "idcsAt") != null
                && IntegrationRequests.string(details, "domainId") != null) {
            throw OciException.invalidParameter("Only one of idcsAt and domainId can be specified");
        }
        if (Boolean.TRUE.equals(IntegrationRequests.bool(details, "isDisasterRecoveryEnabled"))) {
            throw OciException.notImplemented(
                    "Disaster recovery of Integration instances is not emulated by floci-oci");
        }

        String now = clock.instant().toString();
        StoredIntegrationInstance instance = new StoredIntegrationInstance();
        instance.setId(Ocids.generate("integrationinstance", ociContext.realm(), ociContext.regionCode()));
        instance.setDisplayName(displayName);
        instance.setCompartmentId(compartmentId);
        instance.setIntegrationInstanceType(type);
        instance.setByol(byol);
        instance.setMessagePacks(messagePacks);
        instance.setShape(shape != null ? shape : "PRODUCTION");
        instance.setConsumptionModel(consumptionModel != null ? consumptionModel : "UCM");
        addUrls(instance);
        instance.setNetworkEndpointDetails(IntegrationRequests.networkEndpoint(details));
        applySettings(instance, details);
        instance.setLifecycleState(ACTIVE);
        instance.setTimeCreated(now);
        instance.setTimeUpdated(now);
        instance.setEtag(Etags.newEtag());
        instances.put(instance.getId(), instance);
        return record("CREATE_INTEGRATION_INSTANCE", "CREATED", instance);
    }

    /** A deleted instance is still returned, as DELETED. */
    public synchronized StoredIntegrationInstance get(String instanceId) {
        return new StoredIntegrationInstance(find(instanceId));
    }

    /** TIMECREATED sorts newest first and DISPLAYNAME alphabetically unless {@code sortOrder} says otherwise. */
    public synchronized List<StoredIntegrationInstance> list(String compartmentId, String displayName,
                                                             String lifecycleState, String sortBy, String sortOrder) {
        IntegrationRequests.requireEnum(lifecycleState, LIFECYCLE_STATES, "lifecycleState");
        IntegrationRequests.requireEnum(sortBy, SORT_FIELDS, "sortBy");
        IntegrationRequests.requireEnum(sortOrder, SORT_ORDERS, "sortOrder");
        boolean byName = BY_NAME.equals(sortBy);
        Comparator<StoredIntegrationInstance> order = byName
                ? Comparator.comparing(StoredIntegrationInstance::getDisplayName)
                : Timestamps.byTime(StoredIntegrationInstance::getTimeCreated);
        order = order.thenComparing(StoredIntegrationInstance::getId);
        if (sortOrder != null ? "DESC".equals(sortOrder) : !byName) {
            order = order.reversed();
        }
        return instances.scan(k -> true).stream()
                .filter(instance -> compartmentId.equals(instance.getCompartmentId()))
                .filter(instance -> displayName == null || displayName.equals(instance.getDisplayName()))
                .filter(instance -> lifecycleState == null || lifecycleState.equals(instance.getLifecycleState()))
                .sorted(order)
                .map(StoredIntegrationInstance::new)
                .toList();
    }

    public String update(String instanceId, Map<String, Object> details, String ifMatch) {
        return mutate(instanceId, ifMatch, UPDATE, UPDATED, instance -> {
            String displayName = IntegrationRequests.name(details, "displayName");
            if (displayName != null) {
                instance.setDisplayName(displayName);
            }
            String type = IntegrationRequests.choice(details, "integrationInstanceType", TYPES);
            if (type != null) {
                instance.setIntegrationInstanceType(type);
            }
            Boolean byol = IntegrationRequests.bool(details, "isByol");
            if (byol != null) {
                instance.setByol(byol);
            }
            Integer messagePacks = IntegrationRequests.messagePacks(details);
            if (messagePacks != null) {
                instance.setMessagePacks(messagePacks);
            }
            applySettings(instance, details);
        });
    }

    public String delete(String instanceId, String ifMatch) {
        return mutate(instanceId, ifMatch, "DELETE_INTEGRATION_INSTANCE", DELETED,
                instance -> instance.setLifecycleState(DELETED));
    }

    public String changeCompartment(String instanceId, String compartmentId, String ifMatch) {
        return mutate(instanceId, ifMatch, UPDATE, UPDATED, instance -> instance.setCompartmentId(compartmentId));
    }

    /** "An empty payload will clear out any existing configuration." (oci-go-sdk) */
    public String changeNetworkEndpoint(String instanceId, Map<String, Object> details, String ifMatch) {
        return mutate(instanceId, ifMatch, UPDATE, UPDATED,
                instance -> instance.setNetworkEndpointDetails(IntegrationRequests.networkEndpoint(details)));
    }

    public String extendDataRetention(String instanceId, Map<String, Object> details, String ifMatch) {
        return mutate(instanceId, ifMatch, "EXTEND_DATA_RETENTION", UPDATED, instance ->
                instance.setDataRetentionPeriod(IntegrationRequests.require(
                        IntegrationRequests.choice(details, "dataRetentionPeriod", RETENTION_PERIODS),
                        "dataRetentionPeriod")));
    }

    public String start(String instanceId, String ifMatch) {
        return mutate(instanceId, ifMatch, "START_INTEGRATION_INSTANCE", "STARTED",
                instance -> move(instance, INACTIVE, ACTIVE));
    }

    public String stop(String instanceId, String ifMatch) {
        return mutate(instanceId, ifMatch, "STOP_INTEGRATION_INSTANCE", "STOPPED",
                instance -> move(instance, ACTIVE, INACTIVE));
    }

    /** An instance that has not been deleted: a deleted one is still read, but not changed. */
    synchronized StoredIntegrationInstance requireLive(String instanceId) {
        StoredIntegrationInstance instance = find(instanceId);
        if (DELETED.equals(instance.getLifecycleState())) {
            throw notFound(instanceId);
        }
        return instance;
    }

    // ── Helpers ────────────────────────────────────────────────────────────────

    /** The settings that create and update share. One the request leaves out stays as it is. */
    private static void applySettings(StoredIntegrationInstance instance, Map<String, Object> details) {
        Boolean fileServer = IntegrationRequests.bool(details, "isFileServerEnabled");
        if (fileServer != null) {
            instance.setFileServerEnabled(fileServer);
        }
        Boolean visualBuilder = IntegrationRequests.bool(details, "isVisualBuilderEnabled");
        if (visualBuilder != null) {
            instance.setVisualBuilderEnabled(visualBuilder);
        }
        String host = URI.create(instance.getInstanceUrl()).getHost();
        if (details.get("customEndpoint") != null) {
            instance.setCustomEndpoint(IntegrationRequests.customEndpoint(details, "customEndpoint", host));
        }
        if (details.get("alternateCustomEndpoints") != null) {
            instance.setAlternateCustomEndpoints(IntegrationRequests.alternateCustomEndpoints(details, host));
        }
        if (details.get("freeformTags") != null) {
            instance.setFreeformTags(IntegrationRequests.freeformTags(details));
        }
        if (details.get("definedTags") != null) {
            instance.setDefinedTags(IntegrationRequests.nestedTags(details, "definedTags"));
        }
        if (details.get("securityAttributes") != null) {
            instance.setSecurityAttributes(IntegrationRequests.nestedTags(details, "securityAttributes"));
        }
    }

    /**
     * The addresses of the instance and its application in the identity domain. Nothing answers on them, and their
     * exact form on OCI is not recorded. They keep the name the instance was created with.
     */
    private void addUrls(StoredIntegrationInstance instance) {
        String name = instance.getDisplayName().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-")
                .replaceAll("^-|-$", "");
        String unique = instance.getId().substring(instance.getId().length() - 8);
        String label = (name.isEmpty() ? "" : name.substring(0, Math.min(name.length(), 40)) + "-") + unique + "-"
                + ociContext.regionCode();
        String domain = "integration." + ociContext.region() + ".ocp.oraclecloud.com";
        instance.setInstanceUrl("https://" + label + "." + domain);
        instance.setInstanceDesignTimeUrl("https://design." + domain + "/?integrationInstance=" + label);
        String appId = UUID.randomUUID().toString().replace("-", "");
        Map<String, Object> idcs = new LinkedHashMap<>();
        idcs.put("idcsAppLocationUrl", "https://idcs-floci.identity.oraclecloud.com");
        idcs.put("idcsAppDisplayName", label);
        idcs.put("idcsAppId", appId);
        idcs.put("idcsAppName", appId.toUpperCase(Locale.ROOT) + "_APPID");
        idcs.put("instancePrimaryAudienceUrl", instance.getInstanceUrl() + ":443");
        instance.setIdcsInfo(idcs);
    }

    private static void move(StoredIntegrationInstance instance, String from, String to) {
        if (!from.equals(instance.getLifecycleState())) {
            throw OciException.incorrectState("Integration instance " + instance.getId() + " is "
                    + instance.getLifecycleState() + ", not " + from);
        }
        instance.setLifecycleState(to);
    }

    /** Applies {@code change} to a copy and stores it only once every check inside it has passed. */
    private synchronized String mutate(String instanceId, String ifMatch, String operationType, String action,
                                       Consumer<StoredIntegrationInstance> change) {
        StoredIntegrationInstance current = requireLive(instanceId);
        Etags.checkIfMatch(ifMatch, current.getEtag());
        StoredIntegrationInstance updated = new StoredIntegrationInstance(current);
        change.accept(updated);
        updated.setTimeUpdated(clock.instant().toString());
        updated.setEtag(Etags.newEtag());
        instances.put(updated.getId(), updated);
        return record(operationType, action, updated);
    }

    private String record(String operationType, String action, StoredIntegrationInstance instance) {
        return workRequests.succeeded(WR_SERVICE, operationType, instance.getCompartmentId(),
                List.of(WorkRequestService.resource(ENTITY_TYPE, action, instance.getId(),
                        API_PREFIX + "/integrationInstances/" + instance.getId())));
    }

    private StoredIntegrationInstance find(String instanceId) {
        return instances.get(instanceId).orElseThrow(() -> notFound(instanceId));
    }

    private static OciException notFound(String instanceId) {
        return OciException.notAuthorizedOrNotFound(
                "Authorization failed or requested resource not found: integration instance " + instanceId);
    }
}
