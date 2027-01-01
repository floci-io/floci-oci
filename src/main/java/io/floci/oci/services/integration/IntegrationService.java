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
    /** Terraform finds the instance in a work request by an entity type containing "integration". */
    static final String ENTITY_TYPE = "integrationInstance";
    static final Set<String> SORT_ORDERS = Set.of("ASC", "DESC");

    private static final String ACTIVE = "ACTIVE";
    private static final String INACTIVE = "INACTIVE";
    private static final String BY_NAME = "DISPLAYNAME";
    private static final String UPDATE = "UPDATE_INTEGRATION_INSTANCE";
    private static final List<String> LIFECYCLE_STATES =
            List.of("CREATING", ACTIVE, "FAILED", "UPDATING", INACTIVE, "DELETED", "DELETING");
    private static final Map<String, String> STATE_NAMES = Map.of(ACTIVE, "Active", INACTIVE, "InActive");
    private static final Set<String> SORT_FIELDS = Set.of("TIMECREATED", BY_NAME);
    private static final String HEALTHCARE = "HEALTHCARE";
    private static final Set<String> TYPES =
            Set.of("STANDARD", "ENTERPRISE", "STANDARDX", "ENTERPRISEX", HEALTHCARE);
    private static final Set<String> SHAPES = Set.of("DEVELOPMENT", "PRODUCTION");
    private static final Set<String> CONSUMPTION_MODELS = Set.of("UCM", "GOV", "OIC4SAAS");
    private static final String LONGEST_RETENTION = "MONTHS_6";
    private static final Set<String> RETENTION_PERIODS = Set.of("MONTHS_1", "MONTHS_3", LONGEST_RETENTION);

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
        String compartmentId = IntegrationRequests.requireCompartmentId(details);
        String displayName = IntegrationRequests.newName(details, "displayName");
        String type = IntegrationRequests.require(
                IntegrationRequests.choice(details, "integrationInstanceType", TYPES), "integrationInstanceType");
        boolean byol = IntegrationRequests.require(IntegrationRequests.bool(details, "isByol"), "isByol");
        int messagePacks = IntegrationRequests.require(IntegrationRequests.messagePacks(details), "messagePacks");
        String shape = IntegrationRequests.choice(details, "shape", SHAPES);
        String consumptionModel = IntegrationRequests.choice(details, "consumptionModel", CONSUMPTION_MODELS);
        Map<String, Object> networkEndpoint = IntegrationRequests.networkEndpoint(details);
        String idcsAt = IntegrationRequests.textOrNull(details, "idcsAt");
        String domainId = IntegrationRequests.textOrNull(details, "domainId");
        if (idcsAt != null && domainId != null) {
            throw OciException.invalidParameter("Only one of idcsAt and domainId can be specified");
        }
        if (idcsAt == null && domainId == null) {
            throw OciException.missingParameter("Missing parameter [idcsAt/domainId].");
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
        instance.setNetworkEndpointDetails(networkEndpoint);
        instance.setDataRetentionPeriod(HEALTHCARE.equals(type) ? LONGEST_RETENTION : "MONTHS_1");
        applySettings(instance, details);
        instance.setLifecycleState(ACTIVE);
        instance.setTimeCreated(now);
        instance.setTimeUpdated(now);
        instance.setEtag(Etags.newEtag());
        instances.put(instance.getId(), instance);
        return record("CREATE_INTEGRATION_INSTANCE", "CREATED", instance);
    }

    public synchronized StoredIntegrationInstance get(String instanceId) {
        return new StoredIntegrationInstance(find(instanceId));
    }

    /** TIMECREATED sorts newest first and DISPLAYNAME alphabetically unless {@code sortOrder} says otherwise. */
    public synchronized List<StoredIntegrationInstance> list(String compartmentId, String displayName,
                                                             String lifecycleState, String sortBy, String sortOrder) {
        if (lifecycleState != null && !LIFECYCLE_STATES.contains(lifecycleState)) {
            throw OciException.invalidParameter("The parameter [lifecycleState] contains invalid value ["
                    + lifecycleState + "]. Allowable values are [" + String.join(",", LIFECYCLE_STATES) + "]");
        }
        if (sortBy != null && !SORT_FIELDS.contains(sortBy)
                || sortOrder != null && !SORT_ORDERS.contains(sortOrder)) {
            throw cannotList();
        }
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

    /** OCI's answer to a list with a {@code sortBy} or a {@code limit} it does not take: a 404, not a 400. */
    static OciException cannotList() {
        return OciException.notAuthorizedOrNotFound("Unable to list integration instances.");
    }

    public String update(String instanceId, Map<String, Object> details, String ifMatch) {
        return mutate(instanceId, ifMatch, UPDATE, instance -> {
            requireState(instance, ACTIVE, "update");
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

    /** A deleted instance is gone: OCI neither returns nor lists it, not even as DELETED. */
    public synchronized String delete(String instanceId, String ifMatch) {
        StoredIntegrationInstance instance = find(instanceId);
        if (!Etags.satisfiesIfMatch(ifMatch, instance.getEtag())) {
            // Recorded: unlike the other operations, a delete does not answer 412 NoEtagMatch.
            throw OciException.relatedResourceNotAuthorizedOrNotFound("Unable to delete integration instances.");
        }
        instances.delete(instanceId);
        return record("DELETE_INTEGRATION_INSTANCE", "DELETED", instance);
    }

    public String changeCompartment(String instanceId, String compartmentId, String ifMatch) {
        return mutate(instanceId, ifMatch, UPDATE, instance -> {
            if (compartmentId.equals(instance.getCompartmentId())) {
                throw OciException.invalidParameter(
                        "Destination compartment should be different from source compartment.");
            }
            instance.setCompartmentId(compartmentId);
        });
    }

    /**
     * A PUBLIC endpoint without any restriction clears the configuration. The SDK says that an empty payload does,
     * but OCI refuses that.
     */
    public String changeNetworkEndpoint(String instanceId, Map<String, Object> details, String ifMatch) {
        return mutate(instanceId, ifMatch, UPDATE,
                instance -> instance.setNetworkEndpointDetails(IntegrationRequests.requireNetworkEndpoint(details)));
    }

    /**
     * Oracle's documentation allows this only for Enterprise instances, but OCI also takes it for a Standard one. A
     * Healthcare instance has the longest period and cannot have a shorter one.
     */
    public String extendDataRetention(String instanceId, Map<String, Object> details, String ifMatch) {
        return mutate(instanceId, ifMatch, "EXTEND_DATA_RETENTION", instance -> {
            String period = IntegrationRequests.require(
                    IntegrationRequests.choice(details, "dataRetentionPeriod", RETENTION_PERIODS),
                    "dataRetentionPeriod");
            if (HEALTHCARE.equals(instance.getIntegrationInstanceType()) && !LONGEST_RETENTION.equals(period)) {
                throw OciException.invalidParameter("Unable to update data retention period. The data retention period "
                        + "can not be set to below 6 months for a [HEALTHCARE] edition Integration instance. "
                        + "The parameter [dataRetentionPeriod] contains invalid value.");
            }
            instance.setDataRetentionPeriod(period);
        });
    }

    public String start(String instanceId, String ifMatch) {
        return mutate(instanceId, ifMatch, "START_INTEGRATION_INSTANCE", instance -> {
            requireState(instance, INACTIVE, "start");
            instance.setLifecycleState(ACTIVE);
        });
    }

    public String stop(String instanceId, String ifMatch) {
        return mutate(instanceId, ifMatch, "STOP_INTEGRATION_INSTANCE", instance -> {
            requireState(instance, ACTIVE, "stop");
            instance.setLifecycleState(INACTIVE);
        });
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
     * The addresses of the instance and its application in the identity domain, in the form OCI gives them. Nothing
     * answers on them. They keep the name the instance was created with. On OCI the part after the name belongs to
     * the tenancy; here it is the instance's own, so two instances with one name have different addresses.
     */
    private void addUrls(StoredIntegrationInstance instance) {
        String name = instance.getDisplayName().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-")
                .replaceAll("^-|-$", "");
        String unique = instance.getId().substring(instance.getId().length() - 12);
        String label = (name.isEmpty() ? "" : name.substring(0, Math.min(name.length(), 40)) + "-") + unique + "-"
                + ociContext.regionCode().substring(0, 2);
        String domain = "integration." + ociContext.region() + ".ocp.oraclecloud.com";
        instance.setInstanceUrl("https://" + label + "." + domain);
        instance.setInstanceDesignTimeUrl("https://design." + domain + "?integrationInstance=" + label);
        String appId = hexId();
        String audience = hexId().toUpperCase(Locale.ROOT);
        Map<String, Object> idcs = new LinkedHashMap<>();
        idcs.put("idcsAppLocationUrl", "https://idcs-floci.identity.oraclecloud.com:443/admin/v1/Apps/" + appId);
        idcs.put("idcsAppDisplayName", label);
        idcs.put("idcsAppId", appId);
        idcs.put("idcsAppName", audience + "_APPID");
        idcs.put("instancePrimaryAudienceUrl", "https://" + audience + "." + domain + ":443");
        instance.setIdcsInfo(idcs);
    }

    private static String hexId() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    /** OCI's answer to an update of a stopped instance, in its words, for the operations that need one state. */
    private static void requireState(StoredIntegrationInstance instance, String state, String operation) {
        if (!state.equals(instance.getLifecycleState())) {
            throw OciException.conflict("Unable to perform integration instance " + operation
                    + " operation. This operation is only allowed when the integration instance is in state ["
                    + STATE_NAMES.get(state) + "], however the current integration instance state is ["
                    + STATE_NAMES.get(instance.getLifecycleState()) + "].");
        }
    }

    /** Applies {@code change} to a copy and stores it only once every check inside it has passed. */
    private synchronized String mutate(String instanceId, String ifMatch, String operationType,
                                       Consumer<StoredIntegrationInstance> change) {
        StoredIntegrationInstance current = find(instanceId);
        Etags.checkIfMatch(ifMatch, current.getEtag());
        StoredIntegrationInstance updated = new StoredIntegrationInstance(current);
        change.accept(updated);
        updated.setTimeUpdated(clock.instant().toString());
        updated.setEtag(Etags.newEtag());
        instances.put(updated.getId(), updated);
        return record(operationType, "UPDATED", updated);
    }

    private String record(String operationType, String action, StoredIntegrationInstance instance) {
        return workRequests.succeeded(WR_SERVICE, operationType, instance.getCompartmentId(),
                List.of(WorkRequestService.resource(ENTITY_TYPE, action, instance.getId(),
                        "/integrationInstances/" + instance.getId())));
    }

    private StoredIntegrationInstance find(String instanceId) {
        return instances.get(instanceId).orElseThrow(() -> notFound(instanceId));
    }

    private static OciException notFound(String instanceId) {
        return OciException.notAuthorizedOrNotFound(
                "Authorization failed or requested resource not found: integration instance " + instanceId);
    }
}
