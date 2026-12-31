package io.floci.oci.services.apigateway;

import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageFactory;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.CompartmentUsage;
import io.floci.oci.core.common.Etags;
import io.floci.oci.core.common.NetworkClaims;
import io.floci.oci.core.common.NetworkReferences;
import io.floci.oci.core.common.NetworkUsage;
import io.floci.oci.core.common.OciContext;
import io.floci.oci.core.common.OciEvents;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.common.Ocids;
import io.floci.oci.core.common.ServiceDescriptor;
import io.floci.oci.core.common.ServiceRegistry;
import io.floci.oci.core.storage.TenancyAwareStorageBackend;
import io.floci.oci.core.workrequest.WorkRequestService;
import io.floci.oci.services.apigateway.model.StoredDeployment;
import io.floci.oci.services.apigateway.model.StoredGateway;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * API Gateway gateways and deployments, API version {@code 20190501} (oci-go-sdk/apigateway
 * GatewayClient and DeploymentClient). Every write finishes before it returns: the resource is
 * ACTIVE (or DELETED) at once and the work request it reports is SUCCEEDED, with a resource whose
 * {@code entityType} is {@code gateway} or {@code deployment}, which is what Terraform's waiter
 * matches. A deleted resource keeps answering Get with {@code DELETED}, the state Terraform waits
 * for, and drops out of the lists.
 *
 * <p>A gateway's hostname is {@code <label>.apigateway.<region>.oci.localhost.floci.io}, the shape
 * of OCI's {@code <gatewayidentifier>.apigateway.<region-identifier>.oci.customer-oci.com}
 * (local/oracle/oci-docs/apigw-concepts.md) with the emulator's domain, which resolves to the
 * loopback address. {@link ApiGatewayHostFilter} routes requests for that host to
 * {@link ApiGatewayDataPlaneResource}.
 */
@ApplicationScoped
public class ApiGatewayService implements Resettable, CompartmentUsage, NetworkUsage {

    private static final Logger LOG = Logger.getLogger(ApiGatewayService.class);

    static final String SERVICE = "apigateway";
    static final String API_PREFIX = "/20190501";
    static final String HOST_DOMAIN = "oci.localhost.floci.io";
    static final int LABEL_LENGTH = 26;

    static final Set<String> ENDPOINT_TYPES = Set.of("PUBLIC", "PRIVATE");
    static final Set<String> LIFECYCLE_STATES = Set.of("CREATING", "ACTIVE", "UPDATING", "DELETING", "DELETED",
            "FAILED");
    static final Set<String> IP_MODES = Set.of("IPV4", "IPV6", "DUAL_STACK");

    /** Optional CreateGatewayDetails fields that are also Gateway fields, stored and returned as sent. */
    private static final List<String> GATEWAY_SETTINGS = List.of("certificateId", "responseCacheDetails",
            "caBundles", "ipMode", "ipv4AddressConfiguration", "ipv6AddressConfiguration");
    /** The settings UpdateGatewayDetails can change. */
    private static final List<String> GATEWAY_UPDATABLE_SETTINGS = List.of("certificateId", "responseCacheDetails",
            "caBundles");
    private static final DateTimeFormatter NAME_STAMP =
            DateTimeFormatter.ofPattern("yyyyMMddHHmm").withZone(ZoneOffset.UTC);
    private static final char[] BASE32 = "abcdefghijklmnopqrstuvwxyz234567".toCharArray();

    /** What a write returns: the resource and the work request recorded for it. */
    public record Result<T>(T resource, String workRequestId) {
    }

    /** The list filters of ListGateways and ListDeployments. */
    record ListFilter(String displayName, String lifecycleState, String certificateId, String gatewayId,
                      String sortBy, String sortOrder) {
    }

    private final StorageBackend<String, StoredGateway> gateways;
    private final StorageBackend<String, StoredDeployment> deployments;
    private final EmulatorConfig config;
    private final ServiceRegistry serviceRegistry;
    private final WorkRequestService workRequests;
    private final OciContext ociContext;
    private final NetworkReferences networkReferences;
    private final Clock clock;
    private final ApiGatewayEvents events;
    private final Map<String, List<String>> warnedDeployments = new ConcurrentHashMap<>();

    @Inject
    public ApiGatewayService(StorageFactory storageFactory, EmulatorConfig config, ServiceRegistry serviceRegistry,
                             WorkRequestService workRequests, OciContext ociContext,
                             Instance<NetworkReferences> networkReferences, Instance<OciEvents> events) {
        this(storageFactory.create("apigateway", "apigateway-gateways.json",
                        new TypeReference<Map<String, StoredGateway>>() {}),
                storageFactory.create("apigateway", "apigateway-deployments.json",
                        new TypeReference<Map<String, StoredDeployment>>() {}),
                config, serviceRegistry, workRequests, ociContext, NetworkReferences.of(networkReferences),
                Clock.systemUTC(), OciEvents.of(events));
    }

    /** Storage-injecting constructor for tests. */
    ApiGatewayService(StorageBackend<String, StoredGateway> gateways,
                      StorageBackend<String, StoredDeployment> deployments, EmulatorConfig config,
                      ServiceRegistry serviceRegistry, WorkRequestService workRequests, OciContext ociContext,
                      NetworkReferences networkReferences, Clock clock) {
        this(gateways, deployments, config, serviceRegistry, workRequests, ociContext, networkReferences, clock,
                OciEvents.NONE);
    }

    ApiGatewayService(StorageBackend<String, StoredGateway> gateways,
                      StorageBackend<String, StoredDeployment> deployments, EmulatorConfig config,
                      ServiceRegistry serviceRegistry, WorkRequestService workRequests, OciContext ociContext,
                      NetworkReferences networkReferences, Clock clock, OciEvents events) {
        this.events = new ApiGatewayEvents(events);
        this.gateways = gateways;
        this.deployments = deployments;
        this.config = config;
        this.serviceRegistry = serviceRegistry;
        this.workRequests = workRequests;
        this.ociContext = ociContext;
        this.networkReferences = networkReferences;
        this.clock = clock;
    }

    void onStart(@Observes StartupEvent ev) {
        serviceRegistry.register(ServiceDescriptor.builder("apigateway")
                .enabled(config.services().apigateway().enabled())
                .storageKey("apigateway")
                .resourceClasses(ApiGatewayController.class, ApiGatewayWorkRequestController.class,
                        ApiGatewayDataPlaneResource.class)
                .build());
    }

    @Override
    public synchronized void clear() {
        gateways.clear();
        deployments.clear();
        warnedDeployments.clear();
    }

    @Override
    public List<String> resourcesIn(String tenancyId, String compartmentId) {
        return Stream.concat(
                CompartmentUsage.live(gateways, tenancyId, compartmentId, StoredGateway::getCompartmentId,
                        StoredGateway::getLifecycleState, gateway -> "API gateway " + gateway.getId()),
                CompartmentUsage.live(deployments, tenancyId, compartmentId, StoredDeployment::getCompartmentId,
                        StoredDeployment::getLifecycleState, deployment -> "API deployment " + deployment.getId()))
                .toList();
    }

    @Override
    public List<String> resourcesUsing(String networkId) {
        return NetworkUsage.using(gateways.scan(k -> true), networkId, StoredGateway::getLifecycleState,
                gateway -> NetworkUsage.ids(gateway.getSubnetId(), gateway.getNetworkSecurityGroupIds()),
                gateway -> "API gateway " + gateway.getId()).toList();
    }

    // ── Gateways ───────────────────────────────────────────────────────────────

    /** The subnet and NSGs are claimed from their check until the gateway is stored. */
    public Result<StoredGateway> createGateway(Map<String, Object> details) {
        try (NetworkClaims.Claim claim = NetworkClaims.claim(
                NetworkUsage.ids(details.get("subnetId"), details.get("networkSecurityGroupIds")))) {
            return storeGateway(details);
        }
    }

    private synchronized Result<StoredGateway> storeGateway(Map<String, Object> details) {
        String compartmentId = ApiGatewayRequests.requireString(details, "compartmentId");
        String endpointType = ApiGatewayRequests.requireString(details, "endpointType");
        ApiGatewayRequests.requireEnum(endpointType, ENDPOINT_TYPES, "endpointType");
        String subnetId = ApiGatewayRequests.requireString(details, "subnetId");
        List<String> nsgIds = NetworkReferences.ids(details.get("networkSecurityGroupIds"),
                "networkSecurityGroupIds");
        ApiGatewayRequests.requireEnum(ApiGatewayRequests.string(details, "ipMode"), IP_MODES, "ipMode");
        networkReferences.requireSubnet(subnetId);
        networkReferences.requireNsgs(nsgIds);

        Instant now = clock.instant();
        StoredGateway gateway = new StoredGateway();
        gateway.setId(Ocids.generate("apigateway", ociContext.realm(), ociContext.regionCode()));
        gateway.setCompartmentId(compartmentId);
        gateway.setEndpointType(endpointType);
        String displayName = ApiGatewayRequests.string(details, "displayName");
        gateway.setDisplayName(displayName != null ? displayName : "gateway" + NAME_STAMP.format(now));
        gateway.setSubnetId(subnetId);
        gateway.setNetworkSecurityGroupIds(new ArrayList<>(nsgIds));
        gateway.setTimeCreated(now.toString());
        gateway.setTimeUpdated(now.toString());
        gateway.setLifecycleState("ACTIVE");
        gateway.setTenancyId(ociContext.tenancyId());
        gateway.setRegion(ociContext.region());
        gateway.setLabel(label(gateway.getId()));
        gateway.setHostname(gateway.getLabel() + ".apigateway." + gateway.getRegion() + "." + HOST_DOMAIN);
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("ipMode", "IPV4");
        for (String key : GATEWAY_SETTINGS) {
            if (details.get(key) != null) {
                settings.put(key, details.get(key));
            }
        }
        settings.putIfAbsent("responseCacheDetails", Map.of("type", "NONE"));
        gateway.setSettings(settings);
        gateway.setLocks(ResourceLocks.fromCreate(details, now));
        gateway.setFreeformTags(orEmpty(ApiGatewayRequests.freeformTags(details)));
        gateway.setDefinedTags(orEmpty(ApiGatewayRequests.definedTags(details)));
        gateway.setEtag(Etags.newEtag());
        gateways.put(gateway.getId(), gateway);
        LOG.infov("createGateway {0} ({1})", gateway.getId(), gateway.getHostname());
        events.gateway("creategateway", gateway);
        return new Result<>(gateway, record("CREATE_GATEWAY", gateway, "CREATED"));
    }

    public StoredGateway getGateway(String gatewayId) {
        return gateways.get(gatewayId).orElseThrow(() -> gatewayNotFound(gatewayId));
    }

    public List<StoredGateway> listGateways(String compartmentId, ListFilter filter) {
        return sorted(gateways.scan(k -> true).stream()
                .filter(gateway -> compartmentId.equals(gateway.getCompartmentId()))
                .filter(gateway -> visible(gateway.getLifecycleState(), filter.lifecycleState()))
                .filter(gateway -> filter.displayName() == null
                        || filter.displayName().equals(gateway.getDisplayName()))
                .filter(gateway -> filter.certificateId() == null
                        || filter.certificateId().equals(gateway.getSettings().get("certificateId"))),
                filter, StoredGateway::getTimeCreated, StoredGateway::getDisplayName);
    }

    public String updateGateway(String gatewayId, Map<String, Object> details, String ifMatch, Boolean lockOverride) {
        try (NetworkClaims.Claim claim = NetworkClaims.claim(
                NetworkUsage.ids(details.get("networkSecurityGroupIds")))) {
            return changeGateway(gatewayId, details, ifMatch, lockOverride);
        }
    }

    private synchronized String changeGateway(String gatewayId, Map<String, Object> details, String ifMatch,
                                              Boolean lockOverride) {
        StoredGateway gateway = liveGateway(gatewayId);
        Etags.checkIfMatch(ifMatch, gateway.getEtag());
        ResourceLocks.checkUpdate(gateway.getLocks(), lockOverride, "API gateway " + gatewayId);
        List<String> nsgIds = null;
        if (details.containsKey("networkSecurityGroupIds")) {
            nsgIds = NetworkReferences.ids(details.get("networkSecurityGroupIds"), "networkSecurityGroupIds");
            networkReferences.requireNsgs(nsgIds);
        }
        String displayName = ApiGatewayRequests.string(details, "displayName");
        Map<String, String> freeformTags = ApiGatewayRequests.freeformTags(details);
        Map<String, Map<String, Object>> definedTags = ApiGatewayRequests.definedTags(details);
        if (nsgIds != null) {
            gateway.setNetworkSecurityGroupIds(new ArrayList<>(nsgIds));
        }
        if (displayName != null) {
            gateway.setDisplayName(displayName);
        }
        for (String key : GATEWAY_UPDATABLE_SETTINGS) {
            if (details.containsKey(key)) {
                gateway.getSettings().put(key, details.get(key));
            }
        }
        if (freeformTags != null) {
            gateway.setFreeformTags(freeformTags);
        }
        if (definedTags != null) {
            gateway.setDefinedTags(definedTags);
        }
        touch(gateway);
        events.gateway("updategateway", gateway);
        return record("UPDATE_GATEWAY", gateway, "UPDATED");
    }

    /** OCI refuses to delete a gateway that still has deployments (inferred); deleting them first clears it. */
    public synchronized String deleteGateway(String gatewayId, String ifMatch, Boolean lockOverride) {
        StoredGateway gateway = liveGateway(gatewayId);
        Etags.checkIfMatch(ifMatch, gateway.getEtag());
        ResourceLocks.checkDelete(gateway.getLocks(), lockOverride, "API gateway " + gatewayId);
        List<String> deployed = deploymentsOf(gateway).stream().map(StoredDeployment::getId).toList();
        if (!deployed.isEmpty()) {
            throw OciException.conflict("API gateway " + gatewayId + " still has deployments: "
                    + String.join(", ", deployed) + "; delete them first");
        }
        gateway.setLifecycleState("DELETED");
        touch(gateway);
        LOG.infov("deleteGateway {0}", gatewayId);
        events.gateway("deletegateway", gateway);
        return record("DELETE_GATEWAY", gateway, "DELETED");
    }

    public synchronized String changeGatewayCompartment(String gatewayId, String compartmentId, String ifMatch,
                                                        Boolean lockOverride) {
        StoredGateway gateway = liveGateway(gatewayId);
        Etags.checkIfMatch(ifMatch, gateway.getEtag());
        ResourceLocks.checkUpdate(gateway.getLocks(), lockOverride, "API gateway " + gatewayId);
        String from = gateway.getCompartmentId();
        gateway.setCompartmentId(compartmentId);
        touch(gateway);
        events.gatewayMoved("changegatewaycompartment", gateway, from);
        return record("UPDATE_GATEWAY", gateway, "UPDATED");
    }

    public synchronized StoredGateway addGatewayLock(String gatewayId, Map<String, Object> details, String ifMatch) {
        StoredGateway gateway = liveGateway(gatewayId);
        Etags.checkIfMatch(ifMatch, gateway.getEtag());
        ResourceLocks.add(gateway.getLocks(), details, clock.instant());
        touch(gateway);
        return gateway;
    }

    public synchronized StoredGateway removeGatewayLock(String gatewayId, Map<String, Object> details,
                                                        String ifMatch) {
        StoredGateway gateway = liveGateway(gatewayId);
        Etags.checkIfMatch(ifMatch, gateway.getEtag());
        ResourceLocks.remove(gateway.getLocks(), details);
        touch(gateway);
        return gateway;
    }

    // ── Deployments ────────────────────────────────────────────────────────────

    public synchronized Result<StoredDeployment> createDeployment(Map<String, Object> details) {
        String gatewayId = ApiGatewayRequests.requireString(details, "gatewayId");
        String compartmentId = ApiGatewayRequests.requireString(details, "compartmentId");
        String pathPrefix = ApiGatewayRequests.requireString(details, "pathPrefix");
        requirePathPrefix(pathPrefix);
        Map<String, Object> specification = ApiGatewayRequests.object(details.get("specification"),
                "specification");
        DeploymentSpec spec = DeploymentSpec.parse(specification);
        StoredGateway gateway = gateways.get(gatewayId)
                .filter(found -> !"DELETED".equals(found.getLifecycleState()))
                .orElseThrow(() -> OciException.relatedResourceNotAuthorizedOrNotFound(
                        "Authorization failed or requested resource not found: API gateway " + gatewayId));
        if (!"ACTIVE".equals(gateway.getLifecycleState())) {
            throw new OciException("IncorrectState", "API gateway " + gatewayId + " is "
                    + gateway.getLifecycleState() + "; a deployment needs it ACTIVE", 409);
        }
        for (StoredDeployment existing : deploymentsOf(gateway)) {
            if (existing.getPathPrefix().equals(pathPrefix)) {
                throw OciException.conflict("API gateway " + gatewayId + " already has deployment "
                        + existing.getId() + " on path prefix " + pathPrefix);
            }
        }
        Instant now = clock.instant();
        StoredDeployment deployment = new StoredDeployment();
        deployment.setId(Ocids.generate("apideployment", ociContext.realm(), ociContext.regionCode()));
        deployment.setGatewayId(gatewayId);
        deployment.setCompartmentId(compartmentId);
        deployment.setPathPrefix(pathPrefix);
        deployment.setEndpoint(endpoint(gateway, pathPrefix));
        deployment.setSpecification(specification);
        String displayName = ApiGatewayRequests.string(details, "displayName");
        deployment.setDisplayName(displayName != null ? displayName : "deployment" + NAME_STAMP.format(now));
        deployment.setTimeCreated(now.toString());
        deployment.setTimeUpdated(now.toString());
        deployment.setLifecycleState("ACTIVE");
        deployment.setLocks(ResourceLocks.fromCreate(details, now));
        deployment.setFreeformTags(orEmpty(ApiGatewayRequests.freeformTags(details)));
        deployment.setDefinedTags(orEmpty(ApiGatewayRequests.definedTags(details)));
        deployment.setTenancyId(gateway.getTenancyId());
        deployment.setRegion(gateway.getRegion());
        deployment.setEtag(Etags.newEtag());
        deployments.put(deployment.getId(), deployment);
        warnUnenforced(deployment, spec);
        LOG.infov("createDeployment {0} ({1})", deployment.getId(), deployment.getEndpoint());
        events.deployment("createdeployment", deployment);
        return new Result<>(deployment, record("CREATE_DEPLOYMENT", deployment, "CREATED"));
    }

    public StoredDeployment getDeployment(String deploymentId) {
        return deployments.get(deploymentId).orElseThrow(() -> deploymentNotFound(deploymentId));
    }

    public List<StoredDeployment> listDeployments(String compartmentId, ListFilter filter) {
        return sorted(deployments.scan(k -> true).stream()
                .filter(deployment -> compartmentId.equals(deployment.getCompartmentId()))
                .filter(deployment -> visible(deployment.getLifecycleState(), filter.lifecycleState()))
                .filter(deployment -> filter.gatewayId() == null
                        || filter.gatewayId().equals(deployment.getGatewayId()))
                .filter(deployment -> filter.displayName() == null
                        || filter.displayName().equals(deployment.getDisplayName())),
                filter, StoredDeployment::getTimeCreated, StoredDeployment::getDisplayName);
    }

    public synchronized String updateDeployment(String deploymentId, Map<String, Object> details, String ifMatch,
                                                Boolean lockOverride) {
        StoredDeployment deployment = liveDeployment(deploymentId);
        Etags.checkIfMatch(ifMatch, deployment.getEtag());
        ResourceLocks.checkUpdate(deployment.getLocks(), lockOverride, "API deployment " + deploymentId);
        Map<String, Object> specification = null;
        DeploymentSpec spec = null;
        if (details.get("specification") != null) {
            specification = ApiGatewayRequests.object(details.get("specification"), "specification");
            spec = DeploymentSpec.parse(specification);
        }
        String displayName = ApiGatewayRequests.string(details, "displayName");
        Map<String, String> freeformTags = ApiGatewayRequests.freeformTags(details);
        Map<String, Map<String, Object>> definedTags = ApiGatewayRequests.definedTags(details);
        if (specification != null) {
            deployment.setSpecification(specification);
            warnedDeployments.remove(deploymentId);
            warnUnenforced(deployment, spec);
        }
        if (displayName != null) {
            deployment.setDisplayName(displayName);
        }
        if (freeformTags != null) {
            deployment.setFreeformTags(freeformTags);
        }
        if (definedTags != null) {
            deployment.setDefinedTags(definedTags);
        }
        touch(deployment);
        events.deployment("updatedeployment", deployment);
        return record("UPDATE_DEPLOYMENT", deployment, "UPDATED");
    }

    public synchronized String deleteDeployment(String deploymentId, String ifMatch, Boolean lockOverride) {
        StoredDeployment deployment = liveDeployment(deploymentId);
        Etags.checkIfMatch(ifMatch, deployment.getEtag());
        ResourceLocks.checkDelete(deployment.getLocks(), lockOverride, "API deployment " + deploymentId);
        deployment.setLifecycleState("DELETED");
        touch(deployment);
        warnedDeployments.remove(deploymentId);
        LOG.infov("deleteDeployment {0}", deploymentId);
        events.deployment("deletedeployment", deployment);
        return record("DELETE_DEPLOYMENT", deployment, "DELETED");
    }

    public synchronized String changeDeploymentCompartment(String deploymentId, String compartmentId,
                                                           String ifMatch, Boolean lockOverride) {
        StoredDeployment deployment = liveDeployment(deploymentId);
        Etags.checkIfMatch(ifMatch, deployment.getEtag());
        ResourceLocks.checkUpdate(deployment.getLocks(), lockOverride, "API deployment " + deploymentId);
        String from = deployment.getCompartmentId();
        deployment.setCompartmentId(compartmentId);
        touch(deployment);
        events.deploymentMoved("changedeploymentcompartment", deployment, from);
        return record("UPDATE_DEPLOYMENT", deployment, "UPDATED");
    }

    public synchronized StoredDeployment addDeploymentLock(String deploymentId, Map<String, Object> details,
                                                           String ifMatch) {
        StoredDeployment deployment = liveDeployment(deploymentId);
        Etags.checkIfMatch(ifMatch, deployment.getEtag());
        ResourceLocks.add(deployment.getLocks(), details, clock.instant());
        touch(deployment);
        return deployment;
    }

    public synchronized StoredDeployment removeDeploymentLock(String deploymentId, Map<String, Object> details,
                                                              String ifMatch) {
        StoredDeployment deployment = liveDeployment(deploymentId);
        Etags.checkIfMatch(ifMatch, deployment.getEtag());
        ResourceLocks.remove(deployment.getLocks(), details);
        touch(deployment);
        return deployment;
    }

    // ── Data plane lookups ─────────────────────────────────────────────────────

    /**
     * The live gateway whose hostname starts with {@code label}, in whichever tenancy and region owns
     * it: a request to a gateway's hostname is unsigned, so it carries neither.
     */
    public Optional<StoredGateway> gatewayByLabel(String label) {
        return TenancyAwareStorageBackend.scanAll(gateways).stream()
                .filter(gateway -> label.equals(gateway.getLabel()))
                .filter(gateway -> !"DELETED".equals(gateway.getLifecycleState()))
                .findFirst();
    }

    /** The ACTIVE deployments of {@code gateway}, read from the gateway's own partition. */
    public List<StoredDeployment> activeDeployments(StoredGateway gateway) {
        String partition = TenancyAwareStorageBackend.regionalPartition(gateway.getTenancyId(), gateway.getRegion());
        return TenancyAwareStorageBackend.scanIn(deployments, partition, k -> true).stream()
                .filter(deployment -> gateway.getId().equals(deployment.getGatewayId()))
                .filter(deployment -> "ACTIVE".equals(deployment.getLifecycleState()))
                .toList();
    }

    /** The data plane's view of a stored deployment; what it does not enforce is logged as on create. */
    DeploymentSpec specificationOf(StoredDeployment deployment) {
        DeploymentSpec spec = DeploymentSpec.stored(deployment.getSpecification());
        warnUnenforced(deployment, spec);
        return spec;
    }

    // ── Helpers ────────────────────────────────────────────────────────────────

    /** The 26 lowercase base32 characters of the OCID's SHA-256 digest: stable, and a valid DNS label. */
    static String label(String ocid) {
        byte[] digest;
        try {
            digest = MessageDigest.getInstance("SHA-256").digest(ocid.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
        StringBuilder label = new StringBuilder(LABEL_LENGTH);
        int buffer = 0;
        int bits = 0;
        for (byte b : digest) {
            buffer = (buffer << 8) | (b & 0xff);
            bits += 8;
            while (bits >= 5 && label.length() < LABEL_LENGTH) {
                label.append(BASE32[(buffer >> (bits - 5)) & 31]);
                bits -= 5;
            }
        }
        return label.toString();
    }

    /**
     * {@code <scheme>://<gateway hostname>[:<port>]<pathPrefix>}: the scheme and port of the URL the
     * client reached floci-oci on, like every other URL floci-oci returns, with the gateway's hostname.
     */
    private String endpoint(StoredGateway gateway, String pathPrefix) {
        URI base = URI.create(ociContext.baseUrl());
        String port = base.getPort() > 0 ? ":" + base.getPort() : "";
        return base.getScheme() + "://" + gateway.getHostname() + port + pathPrefix;
    }

    private static void requirePathPrefix(String pathPrefix) {
        if (!pathPrefix.startsWith("/")) {
            throw OciException.invalidParameter("pathPrefix must start with /: " + pathPrefix);
        }
        if (pathPrefix.contains("{") || pathPrefix.contains("}") || pathPrefix.contains("?")
                || pathPrefix.contains("#")) {
            throw OciException.invalidParameter("Invalid pathPrefix: " + pathPrefix);
        }
    }

    /**
     * Policies floci-oci stores without enforcing are logged once per deployment specification. The last ones logged
     * are kept, so a request still reading the specification an update replaced cannot hide those of the new one.
     */
    private void warnUnenforced(StoredDeployment deployment, DeploymentSpec spec) {
        List<String> unenforced = spec.unenforcedPolicies();
        if (!unenforced.isEmpty() && !unenforced.equals(warnedDeployments.put(deployment.getId(), unenforced))) {
            LOG.warnv("API deployment {0} sets policies floci-oci stores but does not enforce: {1}",
                    deployment.getId(), String.join(", ", unenforced));
        }
    }

    private List<StoredDeployment> deploymentsOf(StoredGateway gateway) {
        return deployments.scan(k -> true).stream()
                .filter(deployment -> gateway.getId().equals(deployment.getGatewayId()))
                .filter(deployment -> !"DELETED".equals(deployment.getLifecycleState()))
                .toList();
    }

    private StoredGateway liveGateway(String gatewayId) {
        StoredGateway gateway = getGateway(gatewayId);
        if ("DELETED".equals(gateway.getLifecycleState())) {
            throw gatewayNotFound(gatewayId);
        }
        return gateway;
    }

    private StoredDeployment liveDeployment(String deploymentId) {
        StoredDeployment deployment = getDeployment(deploymentId);
        if ("DELETED".equals(deployment.getLifecycleState())) {
            throw deploymentNotFound(deploymentId);
        }
        return deployment;
    }

    private void touch(StoredGateway gateway) {
        gateway.setTimeUpdated(clock.instant().toString());
        gateway.setEtag(Etags.newEtag());
        gateways.put(gateway.getId(), gateway);
    }

    private void touch(StoredDeployment deployment) {
        deployment.setTimeUpdated(clock.instant().toString());
        deployment.setEtag(Etags.newEtag());
        deployments.put(deployment.getId(), deployment);
    }

    /** A list leaves out deleted resources unless it asks for that state (inferred). */
    private static boolean visible(String state, String requested) {
        return requested != null ? requested.equals(state) : !"DELETED".equals(state);
    }

    /** sortBy timeCreated (the default) or displayName, sortOrder ASC or DESC (the default). */
    private static <T> List<T> sorted(Stream<T> items, ListFilter filter,
                                      Function<T, String> timeCreated,
                                      Function<T, String> displayName) {
        Comparator<T> order = "displayName".equals(filter.sortBy())
                ? Comparator.comparing(displayName, Comparator.nullsFirst(Comparator.naturalOrder()))
                : Comparator.comparing(timeCreated, Comparator.nullsFirst(Comparator.naturalOrder()));
        return items.sorted("ASC".equals(filter.sortOrder()) ? order : order.reversed()).toList();
    }

    private String record(String operationType, StoredGateway gateway, String actionType) {
        return workRequests.succeeded(SERVICE, operationType, gateway.getCompartmentId(),
                List.of(WorkRequestService.resource("gateway", actionType, gateway.getId(),
                        API_PREFIX + "/gateways/" + gateway.getId())));
    }

    private String record(String operationType, StoredDeployment deployment, String actionType) {
        return workRequests.succeeded(SERVICE, operationType, deployment.getCompartmentId(),
                List.of(WorkRequestService.resource("deployment", actionType, deployment.getId(),
                        API_PREFIX + "/deployments/" + deployment.getId())));
    }

    private static <K, V> Map<K, V> orEmpty(Map<K, V> map) {
        return map != null ? map : new LinkedHashMap<>();
    }

    static OciException gatewayNotFound(String gatewayId) {
        return OciException.notAuthorizedOrNotFound(
                "Authorization failed or requested resource not found: API gateway " + gatewayId);
    }

    static OciException deploymentNotFound(String deploymentId) {
        return OciException.notAuthorizedOrNotFound(
                "Authorization failed or requested resource not found: API deployment " + deploymentId);
    }
}
