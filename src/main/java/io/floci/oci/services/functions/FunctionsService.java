package io.floci.oci.services.functions;

import io.floci.core.json.CoreJackson;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageFactory;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.auth.SecurityTokenAuthority;
import io.floci.oci.core.common.CompartmentUsage;
import io.floci.oci.core.common.ContainerImageResolver;
import io.floci.oci.core.common.Etags;
import io.floci.oci.core.common.FunctionInvoker;
import io.floci.oci.core.common.NetworkClaims;
import io.floci.oci.core.common.NetworkReferences;
import io.floci.oci.core.common.NetworkUsage;
import io.floci.oci.core.common.OciContext;
import io.floci.oci.core.common.OciEvents;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.common.Ocids;
import io.floci.oci.core.common.ServiceDescriptor;
import io.floci.oci.core.common.ServiceRegistry;
import io.floci.oci.core.common.Timestamps;
import io.floci.oci.core.workrequest.WorkRequestService;
import io.floci.oci.services.functions.model.StoredApplication;
import io.floci.oci.services.functions.model.StoredFunction;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

/**
 * OCI Functions management plane + invocation. The community reference for a
 * Docker-sidecar service: state and the OCI wire contract live here; every container
 * interaction is gated on {@code !mock()} and delegated to the flag-free
 * {@link FnServerManager}. In mock mode the management plane is fully usable and
 * invocations return a synthetic body.
 */
@ApplicationScoped
public class FunctionsService implements Resettable, CompartmentUsage, NetworkUsage, FunctionInvoker {

    private static final Logger LOG = Logger.getLogger(FunctionsService.class);
    private static final String HTTP_HEADER_PREFIX = "Fn-Http-H-";
    private static final ObjectMapper MAPPER = CoreJackson.jsonMapper();

    private final StorageBackend<String, StoredApplication> applications;
    private final StorageBackend<String, StoredFunction> functions;
    private final FunctionEvents events;
    private final EmulatorConfig config;
    private final OciContext ociContext;
    private final ServiceRegistry serviceRegistry;
    private final FnServerManager fnServer;
    private final WorkRequestService workRequests;
    /** Turns a stored image into the reference fnserver pulls (an image in the local OCIR). */
    private final UnaryOperator<String> pullableImage;
    private final NetworkReferences networkReferences;
    private final FunctionResourcePrincipals principals;
    private final FunctionInvocationLog invocationLog;
    /**
     * One lock per function, serialising its UpdateFunction with its mirroring into fnserver so a mirror
     * records exactly the settings it sent, and one per application around creating its Fn app. Unrelated
     * functions never wait on each other.
     */
    private final ConcurrentMap<String, Object> fnServerLocks = new ConcurrentHashMap<>();

    /** The work-request partition of Functions, served on {@code /20260325/workRequests}. */
    static final String WR_SERVICE = "functions";
    static final Set<String> SHAPES = Set.of("GENERIC_X86", "GENERIC_ARM", "GENERIC_X86_ARM");

    @Inject
    public FunctionsService(StorageFactory storageFactory, EmulatorConfig config,
                            ServiceRegistry serviceRegistry, FnServerManager fnServer,
                            OciContext ociContext, WorkRequestService workRequests,
                            Instance<ContainerImageResolver> imageResolvers,
                            Instance<NetworkReferences> networkReferences,
                            FunctionResourcePrincipals principals, Instance<OciEvents> events,
                            FunctionInvocationLog invocationLog) {
        this.config = config;
        this.events = new FunctionEvents(OciEvents.of(events));
        this.invocationLog = invocationLog;
        this.principals = principals;
        this.networkReferences = NetworkReferences.of(networkReferences);
        this.pullableImage = image -> imageResolvers.isResolvable() ? imageResolvers.get().pullable(image) : image;
        this.workRequests = workRequests;
        this.ociContext = ociContext;
        this.serviceRegistry = serviceRegistry;
        this.fnServer = fnServer;
        this.applications = storageFactory.create("functions", "functions-applications.json",
                new TypeReference<Map<String, StoredApplication>>() {});
        this.functions = storageFactory.create("functions", "functions-functions.json",
                new TypeReference<Map<String, StoredFunction>>() {});
    }

    FunctionsService(StorageBackend<String, StoredApplication> applications,
                     StorageBackend<String, StoredFunction> functions,
                     EmulatorConfig config, FnServerManager fnServer) {
        this(applications, functions, config, fnServer, new WorkRequestService(new InMemoryStorage<>(), config));
    }

    FunctionsService(StorageBackend<String, StoredApplication> applications,
                     StorageBackend<String, StoredFunction> functions,
                     EmulatorConfig config, FnServerManager fnServer, WorkRequestService workRequests) {
        this(applications, functions, config, fnServer, workRequests, UnaryOperator.identity());
    }

    FunctionsService(StorageBackend<String, StoredApplication> applications,
                     StorageBackend<String, StoredFunction> functions,
                     EmulatorConfig config, FnServerManager fnServer, WorkRequestService workRequests,
                     UnaryOperator<String> pullableImage) {
        this(applications, functions, config, fnServer, workRequests, pullableImage, NetworkReferences.NONE);
    }

    FunctionsService(StorageBackend<String, StoredApplication> applications,
                     StorageBackend<String, StoredFunction> functions,
                     EmulatorConfig config, FnServerManager fnServer, WorkRequestService workRequests,
                     UnaryOperator<String> pullableImage, NetworkReferences networkReferences) {
        this(applications, functions, config, fnServer, workRequests, pullableImage, networkReferences, OciEvents.NONE);
    }

    FunctionsService(StorageBackend<String, StoredApplication> applications,
                     StorageBackend<String, StoredFunction> functions,
                     EmulatorConfig config, FnServerManager fnServer, WorkRequestService workRequests,
                     UnaryOperator<String> pullableImage, NetworkReferences networkReferences, OciEvents events) {
        this.events = new FunctionEvents(events);
        this.networkReferences = networkReferences;
        this.invocationLog = FunctionInvocationLog.NONE;
        this.principals = new FunctionResourcePrincipals(new SecurityTokenAuthority());
        this.pullableImage = pullableImage;
        this.workRequests = workRequests;
        this.ociContext = OciContext.fromConfig(config);
        this.applications = applications;
        this.functions = functions;
        this.config = config;
        this.serviceRegistry = null;
        this.fnServer = fnServer;
    }

    void onStart(@Observes StartupEvent ev) {
        serviceRegistry.register(ServiceDescriptor.builder("functions")
                .enabled(config.services().functions().enabled())
                .storageKey("functions")
                .resourceClasses(FunctionsManagementController.class,
                        FunctionsInvokeController.class,
                        FunctionsManagementV2Controller.class,
                        FunctionsInvokeV2Controller.class,
                        FunctionsWorkRequestController.class)
                .build());
    }

    @PreDestroy
    void shutdown() {
        if (!mock()) {
            fnServer.stop();
        }
    }

    /** {@code POST /_floci/state/reset} must also tear the sidecar down. */
    @Override
    public void clear() {
        applications.clear();
        functions.clear();
        principals.clear();
        if (!mock()) {
            fnServer.stop();
        }
    }

    boolean mock() {
        return config.services().functions().mock();
    }

    // ── Applications ───────────────────────────────────────────────────────────

    public StoredApplication createApplication(String compartmentId, String displayName,
                                               List<String> subnetIds, Map<String, String> appConfig,
                                               String shape,
                                               Map<String, String> freeformTags,
                                               Map<String, Map<String, Object>> definedTags) {
        return createApplication(compartmentId, displayName, subnetIds, appConfig, shape, freeformTags, definedTags,
                null);
    }

    /**
     * @param settings the optional Application fields returned as sent; null for none. The subnets
     *                 and NSGs are claimed from their check until the application is stored, so a
     *                 network delete in between is refused.
     */
    public StoredApplication createApplication(String compartmentId, String displayName,
                                               List<String> subnetIds, Map<String, String> appConfig,
                                               String shape,
                                               Map<String, String> freeformTags,
                                               Map<String, Map<String, Object>> definedTags,
                                               Map<String, Object> settings) {
        try (NetworkClaims.Claim claim = NetworkClaims.claim(NetworkUsage.ids(subnetIds,
                NetworkUsage.field(settings, "networkSecurityGroupIds")))) {
            return createClaimedApplication(compartmentId, displayName, subnetIds, appConfig, shape, freeformTags,
                    definedTags, settings);
        }
    }

    private StoredApplication createClaimedApplication(String compartmentId, String displayName,
                                                       List<String> subnetIds, Map<String, String> appConfig,
                                                       String shape,
                                                       Map<String, String> freeformTags,
                                                       Map<String, Map<String, Object>> definedTags,
                                                       Map<String, Object> settings) {
        require(compartmentId, "compartmentId");
        require(displayName, "displayName");
        if (subnetIds == null || subnetIds.isEmpty()) {
            throw OciException.missingParameter("Missing required parameter: subnetIds");
        }
        if (shape != null && !SHAPES.contains(shape)) {
            throw OciException.invalidParameter("Invalid shape: " + shape);
        }
        networkReferences.requireSubnets(subnetIds);
        requireNsgs(settings);
        boolean duplicate = applications.scan(k -> true).stream()
                .anyMatch(a -> displayName.equals(a.getDisplayName())
                        && compartmentId.equals(a.getCompartmentId())
                        && "ACTIVE".equals(a.getLifecycleState()));
        if (duplicate) {
            throw OciException.conflict("Application " + displayName + " already exists.");
        }
        StoredApplication app = new StoredApplication();
        app.setId(Ocids.generate("fnapp", ociContext.realm(),
                ociContext.regionCode()));
        app.setCompartmentId(compartmentId);
        app.setDisplayName(displayName);
        app.setLifecycleState("ACTIVE");
        app.setShape(shape != null ? shape : "GENERIC_X86");
        app.setSubnetIds(List.copyOf(subnetIds));
        app.setConfig(appConfig != null ? appConfig : Map.of());
        String now = Instant.now().toString();
        app.setTimeCreated(now);
        app.setTimeUpdated(now);
        app.setFreeformTags(freeformTags);
        app.setDefinedTags(definedTags);
        app.setSettings(settings != null && !settings.isEmpty() ? settings : null);
        app.setEtag(Etags.newEtag());
        applications.put(app.getId(), app);
        LOG.infof("createApplication %s (%s)", displayName, app.getId());
        events.application("createapplication", app);
        return app;
    }

    private void requireNsgs(Map<String, Object> settings) {
        if (settings != null) {
            networkReferences.requireNsgs(NetworkReferences.ids(settings.get("networkSecurityGroupIds"), "networkSecurityGroupIds"));
        }
    }

    public StoredApplication getApplication(String applicationId) {
        return applications.get(applicationId)
                .orElseThrow(() -> notFound("application", applicationId));
    }

    public List<StoredApplication> listApplications(String compartmentId, String displayName,
                                                    String id) {
        require(compartmentId, "compartmentId");
        return applications.scan(k -> true).stream()
                .filter(a -> compartmentId.equals(a.getCompartmentId()))
                .filter(a -> displayName == null || displayName.equals(a.getDisplayName()))
                .filter(a -> id == null || id.equals(a.getId()))
                .sorted(Timestamps.byTime(StoredApplication::getTimeCreated))
                .toList();
    }

    public StoredApplication updateApplication(String applicationId, Map<String, String> appConfig,
                                               Map<String, String> freeformTags,
                                               Map<String, Map<String, Object>> definedTags,
                                               String ifMatch) {
        return updateApplication(applicationId, appConfig, freeformTags, definedTags, null, ifMatch);
    }

    /** @param settings optional Application fields to replace; the others stay as they were */
    public StoredApplication updateApplication(String applicationId, Map<String, String> appConfig,
                                               Map<String, String> freeformTags,
                                               Map<String, Map<String, Object>> definedTags,
                                               Map<String, Object> settings, String ifMatch) {
        try (NetworkClaims.Claim claim = NetworkClaims.claim(
                NetworkUsage.ids(NetworkUsage.field(settings, "networkSecurityGroupIds")))) {
            return updateClaimedApplication(applicationId, appConfig, freeformTags, definedTags, settings, ifMatch);
        }
    }

    private StoredApplication updateClaimedApplication(String applicationId, Map<String, String> appConfig,
                                                       Map<String, String> freeformTags,
                                                       Map<String, Map<String, Object>> definedTags,
                                                       Map<String, Object> settings, String ifMatch) {
        StoredApplication app = getApplication(applicationId);
        Etags.checkIfMatch(ifMatch, app.getEtag());
        requireNsgs(settings);
        if (appConfig != null) {
            app.setConfig(appConfig);
        }
        if (freeformTags != null) {
            app.setFreeformTags(freeformTags);
        }
        if (definedTags != null) {
            app.setDefinedTags(definedTags);
        }
        app.setSettings(merged(app.getSettings(), settings));
        app.setTimeUpdated(Instant.now().toString());
        app.setEtag(Etags.newEtag());
        applications.put(applicationId, app);
        events.application("updateapplication", app);
        return app;
    }

    public void deleteApplication(String applicationId, String ifMatch) {
        StoredApplication app = getApplication(applicationId);
        Etags.checkIfMatch(ifMatch, app.getEtag());
        boolean hasFunctions = functions.scan(k -> true).stream()
                .anyMatch(f -> applicationId.equals(f.getApplicationId()));
        if (hasFunctions) {
            throw OciException.conflict(
                    "Application " + applicationId + " still contains functions.");
        }
        applications.delete(applicationId);
        fnServerLocks.remove(applicationId);
        events.application("deleteapplication", app);
    }

    public void changeApplicationCompartment(String applicationId, String compartmentId,
                                             String ifMatch) {
        StoredApplication app = getApplication(applicationId);
        Etags.checkIfMatch(ifMatch, app.getEtag());
        require(compartmentId, "compartmentId");
        app.setCompartmentId(compartmentId);
        app.setTimeUpdated(Instant.now().toString());
        app.setEtag(Etags.newEtag());
        applications.put(applicationId, app);
        // Functions move implicitly with the application. Each move holds the function's lock, so an
        // invoke mirroring it into fnserver sees it either before or after the move, never halfway, and
        // the next invoke mints a resource principal for the new compartment.
        functions.scan(k -> true).stream()
                .filter(f -> applicationId.equals(f.getApplicationId()))
                .map(StoredFunction::getId)
                .forEach(id -> moveWithItsApplication(id, compartmentId));
        events.application("changeapplicationcompartment", app);
    }

    private void moveWithItsApplication(String functionId, String compartmentId) {
        synchronized (lockFor(functionId)) {
            StoredFunction fn = functions.get(functionId).orElse(null);
            if (fn == null) {
                return;
            }
            fn.setCompartmentId(compartmentId);
            functions.put(functionId, fn);
        }
    }

    // ── Functions ──────────────────────────────────────────────────────────────

    public StoredFunction createFunction(String applicationId, String displayName, String image,
                                         Long memoryInMBs, Integer timeoutInSeconds,
                                         Map<String, String> fnConfig,
                                         Map<String, String> freeformTags,
                                         Map<String, Map<String, Object>> definedTags) {
        return createFunction(applicationId, displayName, image, null, memoryInMBs, timeoutInSeconds, fnConfig,
                freeformTags, definedTags, null);
    }

    /**
     * @param imageDigest the digest the client sent with the image; null to derive one
     * @param settings the optional Function fields returned as sent; null for none
     */
    public StoredFunction createFunction(String applicationId, String displayName, String image, String imageDigest,
                                         Long memoryInMBs, Integer timeoutInSeconds,
                                         Map<String, String> fnConfig,
                                         Map<String, String> freeformTags,
                                         Map<String, Map<String, Object>> definedTags,
                                         Map<String, Object> settings) {
        StoredApplication app = getApplication(applicationId);
        require(displayName, "displayName");
        if (memoryInMBs == null) {
            throw OciException.missingParameter("Missing required parameter: memoryInMBs");
        }
        boolean duplicate = functions.scan(k -> true).stream()
                .anyMatch(f -> applicationId.equals(f.getApplicationId())
                        && displayName.equals(f.getDisplayName()));
        if (duplicate) {
            throw OciException.conflict("Function " + displayName + " already exists.");
        }
        StoredFunction fn = new StoredFunction();
        fn.setId(Ocids.generate("fnfunc", ociContext.realm(),
                ociContext.regionCode()));
        fn.setApplicationId(applicationId);
        fn.setCompartmentId(app.getCompartmentId());
        fn.setDisplayName(displayName);
        fn.setLifecycleState("ACTIVE");
        fn.setImage(image);
        fn.setImageDigest(imageDigest != null ? imageDigest : digestFor(image));
        fn.setShape(app.getShape());
        fn.setMemoryInMBs(memoryInMBs);
        fn.setTimeoutInSeconds(timeoutInSeconds != null ? timeoutInSeconds : 30);
        fn.setConfig(fnConfig != null ? fnConfig : Map.of());
        String now = Instant.now().toString();
        fn.setTimeCreated(now);
        fn.setTimeUpdated(now);
        fn.setFreeformTags(freeformTags);
        fn.setDefinedTags(definedTags);
        fn.setSettings(settings != null && !settings.isEmpty() ? settings : null);
        fn.setEtag(Etags.newEtag());
        functions.put(fn.getId(), fn);
        LOG.infof("createFunction %s (%s, image=%s)", displayName, fn.getId(), image);
        events.function("createfunction", fn);
        return fn;
    }

    public StoredFunction getFunction(String functionId) {
        return functions.get(functionId).orElseThrow(() -> notFound("function", functionId));
    }

    public List<StoredFunction> listFunctions(String applicationId, String displayName, String id) {
        require(applicationId, "applicationId");
        return functions.scan(k -> true).stream()
                .filter(f -> applicationId.equals(f.getApplicationId()))
                .filter(f -> displayName == null || displayName.equals(f.getDisplayName()))
                .filter(f -> id == null || id.equals(f.getId()))
                .sorted(Timestamps.byTime(StoredFunction::getTimeCreated))
                .toList();
    }

    public StoredFunction updateFunction(String functionId, String image, Long memoryInMBs,
                                         Integer timeoutInSeconds, Map<String, String> fnConfig,
                                         Map<String, String> freeformTags,
                                         Map<String, Map<String, Object>> definedTags,
                                         String ifMatch) {
        return updateFunction(functionId, image, null, memoryInMBs, timeoutInSeconds, fnConfig, freeformTags,
                definedTags, null, ifMatch);
    }

    /**
     * @param imageDigest the digest sent with a new image; null to derive one
     * @param settings optional Function fields to replace; the others stay as they were
     */
    public StoredFunction updateFunction(String functionId, String image, String imageDigest, Long memoryInMBs,
                                         Integer timeoutInSeconds, Map<String, String> fnConfig,
                                         Map<String, String> freeformTags,
                                         Map<String, Map<String, Object>> definedTags,
                                         Map<String, Object> settings, String ifMatch) {
        synchronized (lockFor(functionId)) {
            StoredFunction fn = getFunction(functionId);
            Etags.checkIfMatch(ifMatch, fn.getEtag());
            boolean newImage = image != null && !image.equals(fn.getImage());
            // A mutable tag (":latest") is redeployed by sending the same image with a new digest.
            boolean newDigest = imageDigest != null && !imageDigest.equals(fn.getImageDigest());
            if (newImage || newDigest) {
                String target = image != null ? image : fn.getImage();
                fn.setImage(target);
                // Terraform's CustomizeDiff demands the digest change with the image.
                fn.setImageDigest(imageDigest != null ? imageDigest : digestFor(target));
            }
            fn.setSettings(merged(fn.getSettings(), settings));
            if (memoryInMBs != null) {
                fn.setMemoryInMBs(memoryInMBs);
            }
            if (timeoutInSeconds != null) {
                fn.setTimeoutInSeconds(timeoutInSeconds);
            }
            if (fnConfig != null) {
                fn.setConfig(fnConfig);
            }
            if (freeformTags != null) {
                fn.setFreeformTags(freeformTags);
            }
            if (definedTags != null) {
                fn.setDefinedTags(definedTags);
            }
            fn.setTimeUpdated(Instant.now().toString());
            fn.setEtag(Etags.newEtag());
            functions.put(functionId, fn);
            events.function("updatefunction", fn);
            return fn;
        }
    }

    public void deleteFunction(String functionId, String ifMatch) {
        synchronized (lockFor(functionId)) {
            StoredFunction fn = getFunction(functionId);
            Etags.checkIfMatch(ifMatch, fn.getEtag());
            functions.delete(functionId);
            fnServerLocks.remove(functionId);
            principals.forget(functionId);
            events.function("deletefunction", fn);
        }
    }

    private Object lockFor(String ocid) {
        return fnServerLocks.computeIfAbsent(ocid, ignored -> new Object());
    }

    /**
     * Records the work request a {@code /20260325} mutation reports. Every Functions mutation is
     * finished when it returns, so the work request is SUCCEEDED, with {@code timeFinished} set,
     * which is what Terraform waits for. The entity types contain "application" and "function",
     * the substrings Terraform's waiters match.
     */
    public String workRequest(String operationType, String compartmentId, String entityType, String actionType,
                              String resourceId, String entityUri) {
        return workRequests.succeeded(WR_SERVICE, operationType, compartmentId,
                List.of(WorkRequestService.resource(entityType, actionType, resourceId, entityUri)));
    }

    private static Map<String, Object> merged(Map<String, Object> current, Map<String, Object> update) {
        if (update == null || update.isEmpty()) {
            return current;
        }
        Map<String, Object> merged = current != null ? new LinkedHashMap<>(current) : new LinkedHashMap<>();
        merged.putAll(update);
        return merged;
    }

    public String invokeEndpoint() {
        return ociContext.baseUrl();
    }

    // ── Invocation ─────────────────────────────────────────────────────────────

    public record InvokeResult(byte[] body, String contentType) {
    }

    public InvokeResult invoke(String functionId, byte[] payload, String contentType) {
        StoredFunction fn = getFunction(functionId);
        if (mock()) {
            invocationLog.begin(getApplication(fn.getApplicationId()), fn).served();
            return new InvokeResult(mockBody(fn), "application/json");
        }
        HttpResponse<byte[]> response = callFnServer(fn, functionId,
                Map.of("Content-Type", List.of(contentType != null ? contentType : "application/octet-stream")),
                payload);
        String responseType = response.headers().firstValue("Content-Type")
                .orElse("application/octet-stream");
        return new InvokeResult(response.body(), responseType);
    }

    /**
     * Invokes the function the way fnserver's HTTP trigger does: the request's method, URL and headers
     * travel as {@code Fn-Http-Method}, {@code Fn-Http-Request-Url} and {@code Fn-Http-H-*}, with
     * {@code Content-Type} kept as it is, and the function's {@code Fn-Http-Status} and
     * {@code Fn-Http-H-*} become the status and headers of the answer
     * (local/oracle/fn/api/server/runner_httptrigger.go). In mock mode the answer is the synthetic body. With
     * Functions disabled the call is refused with 503 ServiceUnavailable, as a Functions request would be.
     */
    @Override
    public HttpResult invokeHttp(String functionId, String method, String requestUrl,
                                 Map<String, List<String>> headers, byte[] body) {
        if (!config.services().functions().enabled()) {
            throw OciException.serviceUnavailable("Service functions is not enabled.");
        }
        StoredFunction fn = getFunction(functionId);
        if (mock()) {
            invocationLog.begin(getApplication(fn.getApplicationId()), fn).served();
            return new HttpResult(200, Map.of("Content-Type", List.of("application/json")), mockBody(fn));
        }
        Map<String, List<String>> encoded = new LinkedHashMap<>();
        headers.forEach((name, values) -> encoded.put(
                "Content-Type".equalsIgnoreCase(name) ? "Content-Type" : HTTP_HEADER_PREFIX + name, values));
        encoded.put("Fn-Http-Method", List.of(method));
        encoded.put("Fn-Http-Request-Url", List.of(requestUrl));
        encoded.put("Fn-Intent", List.of("httprequest"));
        HttpResponse<byte[]> response = callFnServer(fn, functionId, encoded, body);
        int status = 200;
        Map<String, List<String>> answered = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> header : response.headers().map().entrySet()) {
            String name = header.getKey();
            if (name.regionMatches(true, 0, HTTP_HEADER_PREFIX, 0, HTTP_HEADER_PREFIX.length())
                    && name.length() > HTTP_HEADER_PREFIX.length()) {
                answered.put(name.substring(HTTP_HEADER_PREFIX.length()), header.getValue());
            } else if ("Fn-Http-Status".equalsIgnoreCase(name) && !header.getValue().isEmpty()) {
                status = userStatus(header.getValue().getFirst(), status);
            } else if ("Content-Type".equalsIgnoreCase(name)) {
                answered.put("Content-Type", header.getValue());
            }
        }
        return new HttpResult(status, answered, response.body());
    }

    /** fnserver keeps the default status when the function's {@code Fn-Http-Status} is not a number. */
    private static int userStatus(String value, int fallback) {
        try {
            int status = Integer.parseInt(value.trim());
            return status > 0 ? status : fallback;
        } catch (NumberFormatException e) {
            LOG.debugv("Ignoring the function's Fn-Http-Status {0}: not a number", value);
            return fallback;
        }
    }

    private static byte[] mockBody(StoredFunction fn) {
        return ("{\"message\":\"mock invocation of " + fn.getDisplayName() + "\"}").getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Mirrors the function into fnserver and posts {@code payload} to its invoke endpoint with
     * {@code headers}. A failed call, or an answer of 400 or more, is a 500 InternalServerError.
     */
    private HttpResponse<byte[]> callFnServer(StoredFunction fn, String functionId, Map<String, List<String>> headers,
                                              byte[] payload) {
        FunctionInvocationLog.Invocation invocation =
                invocationLog.begin(getApplication(fn.getApplicationId()), fn);
        try {
            HttpResponse<byte[]> response = sendToFnServer(fn, functionId, headers, payload);
            invocation.calledAs(response.headers().firstValue("Fn-Call-Id").orElse(null));
            if (response.statusCode() >= 400) {
                String body = new String(response.body(), StandardCharsets.UTF_8);
                invocation.failed(response.statusCode(), body);
                throw OciException.internalServerError("Function invocation failed ("
                        + response.statusCode() + "): " + body);
            }
            invocation.served();
            return response;
        } catch (OciException e) {
            invocation.failed(e.getHttpStatus(), e.getMessage());
            throw e;
        }
    }

    private HttpResponse<byte[]> sendToFnServer(StoredFunction fn, String functionId,
                                                Map<String, List<String>> headers, byte[] payload) {
        fnServer.ensureStarted();
        waitForFnServerReady();
        try {
            String fnId = mirrorIntoFnServer(functionId);
            HttpRequest.Builder request = HttpRequest.newBuilder(
                            URI.create(fnServer.baseUrl() + "/invoke/" + fnId))
                    .timeout(Duration.ofSeconds(fn.getTimeoutInSeconds() + 60L))
                    .POST(HttpRequest.BodyPublishers.ofByteArray(payload != null ? payload : new byte[0]));
            headers.forEach((name, values) -> values.forEach(value -> request.header(name, value)));
            return fnServer.httpClient().send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
        } catch (OciException e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw OciException.internalServerError("Function invocation was interrupted");
        } catch (Exception e) {
            throw OciException.internalServerError("Function invocation failed: " + e.getMessage());
        }
    }

    /** Bounded wait for the sidecar's first boot; only the invoke path pays it. */
    private void waitForFnServerReady() {
        long deadline = System.currentTimeMillis()
                + config.services().functions().startupTimeoutSeconds() * 1000L;
        while (!fnServer.isReady()) {
            if (System.currentTimeMillis() > deadline) {
                throw OciException.serviceUnavailable("fnserver sidecar did not become ready");
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw OciException.serviceUnavailable("Interrupted waiting for fnserver");
            }
        }
    }

    /**
     * Lazily creates the Fn app + fn mirroring this function's image, memory, timeout and config. The image
     * is resolved on every invoke, and a mirrored fn whose image or settings changed is updated in place:
     * fnserver rejects a second fn with the same name (409 ErrFnsExists), so an UpdateFunction, or a local
     * OCIR registry that came back on another port, must not create the fn again. A fn that fnserver no
     * longer has (404) is created afresh.
     */
    private String mirrorIntoFnServer(String functionId) throws Exception {
        // Resolving can wait for the local registry to start, so it happens before taking the lock.
        String reference = imageReference(getFunction(functionId));
        String pullable = reference != null ? pullableImage.apply(reference) : null;
        synchronized (lockFor(functionId)) {
            StoredFunction fn = getFunction(functionId);
            String current = imageReference(fn);
            if (current != null && !current.equals(reference)) {
                pullable = pullableImage.apply(current);
            }
            return mirrorLocked(fn, pullable);
        }
    }

    /**
     * The settings sent to fnserver, recorded on success so a later invoke can tell whether they moved.
     * {@code principal} is the function's resource principal environment: it is sent with the config,
     * but only its token is recorded, so the session key is never stored.
     */
    private record FnSettings(String image, long memory, int timeout, Map<String, String> config,
                              Map<String, String> principal) {

        static FnSettings of(StoredFunction fn, String image, Map<String, String> principal) {
            return new FnSettings(image, fn.getMemoryInMBs(), fn.getTimeoutInSeconds(),
                    new LinkedHashMap<>(fn.getConfig()), principal);
        }

        /** The function's config and its resource principal environment, which wins a clash. */
        Map<String, String> sentConfig() {
            Map<String, String> sent = new LinkedHashMap<>(config);
            sent.putAll(principal);
            return sent;
        }

        boolean mirroredOn(StoredFunction fn) {
            return image.equals(fn.getFnImage())
                    && Objects.equals(fn.getFnMemory(), memory)
                    && Objects.equals(fn.getFnTimeout(), timeout)
                    && config.equals(fn.getFnConfig())
                    && Objects.equals(principal.get(FunctionResourcePrincipals.RPST), fn.getFnPrincipalToken());
        }

        void recordOn(StoredFunction fn) {
            fn.setFnImage(image);
            fn.setFnMemory(memory);
            fn.setFnTimeout(timeout);
            fn.setFnConfig(config);
            fn.setFnPrincipalToken(principal.get(FunctionResourcePrincipals.RPST));
        }
    }

    private String mirrorLocked(StoredFunction fn, String pullable) throws Exception {
        String fnAppId = fnAppIdOf(fn.getApplicationId());
        if (fn.getImage() == null || fn.getImage().isBlank()) {
            throw OciException.invalidParameter("Function has no image to invoke.");
        }
        FnSettings wanted = FnSettings.of(fn, pullable,
                principals.environment(fn, ociContext.tenancyId(), ociContext.region()));
        if (fn.getFnFnId() != null && !wanted.mirroredOn(fn)) {
            ObjectNode body = MAPPER.createObjectNode();
            body.put("image", wanted.image());
            body.put("memory", wanted.memory());
            body.put("timeout", wanted.timeout());
            ObjectNode fnConfig = body.putObject("config");
            // fnserver merges config on update and deletes a key sent empty (fn/api/models/fn.go, Fn.Update).
            if (fn.getFnConfig() != null) {
                fn.getFnConfig().keySet().forEach(key -> fnConfig.put(key, ""));
            }
            wanted.sentConfig().forEach(fnConfig::put);
            if (fnUpdate("/v2/fns/" + fn.getFnFnId(), body)) {
                wanted.recordOn(fn);
            } else {
                fn.setFnFnId(null);
            }
            functions.put(fn.getId(), fn);
        }
        if (fn.getFnFnId() == null) {
            ObjectNode body = MAPPER.createObjectNode();
            body.put("name", sanitize(fn.getDisplayName()) + "-" + shortId(fn.getId()));
            body.put("app_id", fnAppId);
            body.put("image", wanted.image());
            body.put("memory", wanted.memory());
            body.put("timeout", wanted.timeout());
            ObjectNode fnConfig = body.putObject("config");
            wanted.sentConfig().forEach(fnConfig::put);
            JsonNode created = fnPost("/v2/fns", body);
            fn.setFnFnId(created.get("id").asString());
            wanted.recordOn(fn);
            functions.put(fn.getId(), fn);
        }
        return fn.getFnFnId();
    }

    /** The Fn app mirroring this application, created once even when its functions are invoked at once. */
    private String fnAppIdOf(String applicationId) throws Exception {
        synchronized (lockFor(applicationId)) {
            StoredApplication app = getApplication(applicationId);
            if (app.getFnAppId() == null) {
                ObjectNode body = MAPPER.createObjectNode();
                body.put("name", sanitize(app.getDisplayName()) + "-" + shortId(app.getId()));
                JsonNode created = fnPost("/v2/apps", body);
                app.setFnAppId(created.get("id").asString());
                applications.put(app.getId(), app);
            }
            return app.getFnAppId();
        }
    }

    private JsonNode fnPost(String path, ObjectNode body) throws Exception {
        return fnSend("POST", path, body);
    }

    /** {@code PUT}s a fn update; false when fnserver no longer has the fn. */
    private boolean fnUpdate(String path, ObjectNode body) throws Exception {
        HttpResponse<String> response = fnRequest("PUT", path, body);
        if (response.statusCode() == 404) {
            LOG.infov("fnserver no longer has {0}; creating the fn again", path);
            return false;
        }
        checkFnResponse(path, response);
        return true;
    }

    private JsonNode fnSend(String method, String path, ObjectNode body) throws Exception {
        HttpResponse<String> response = fnRequest(method, path, body);
        checkFnResponse(path, response);
        return MAPPER.readTree(response.body());
    }

    private HttpResponse<String> fnRequest(String method, String path, ObjectNode body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(fnServer.baseUrl() + path))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body)))
                .build();
        return fnServer.httpClient().send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static void checkFnResponse(String path, HttpResponse<String> response) {
        if (response.statusCode() >= 400) {
            throw OciException.internalServerError(
                    "fnserver " + path + " failed (" + response.statusCode() + "): " + response.body());
        }
    }

    // ── Helpers ────────────────────────────────────────────────────────────────

    /** Deterministic per-image digest that changes when the image changes (TF contract). */
    /**
     * The image fnserver runs. A digest the client supplied pins it ({@code image@digest}), so a tag
     * that has moved since cannot run a different image than the API reports; the placeholder
     * floci-oci derives when none was supplied is not a registry digest, so the tag alone is used.
     */
    static String imageReference(StoredFunction fn) {
        String image = fn.getImage();
        String digest = fn.getImageDigest();
        boolean supplied = digest != null && !digest.equals(digestFor(image));
        return supplied && !image.contains("@") ? image + "@" + digest : image;
    }

    static String digestFor(String image) {
        if (image == null || image.isBlank()) {
            return null;
        }
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest(image.getBytes(StandardCharsets.UTF_8));
            return "sha256:" + HexFormat.of().formatHex(hash);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String sanitize(String name) {
        return name.toLowerCase().replaceAll("[^a-z0-9-]", "-");
    }

    private static String shortId(String ocid) {
        return ocid.substring(Math.max(0, ocid.length() - 8));
    }

    private static void require(String value, String field) {
        if (value == null || value.isBlank()) {
            throw OciException.missingParameter("Missing required parameter: " + field);
        }
    }

    private static OciException notFound(String kind, String id) {
        return OciException.notAuthorizedOrNotFound(
                "Authorization failed or requested resource not found: " + kind + " " + id);
    }

    @Override
    public List<String> resourcesIn(String tenancyId, String compartmentId) {
        return Stream.concat(
                CompartmentUsage.live(applications, tenancyId, compartmentId, StoredApplication::getCompartmentId,
                        StoredApplication::getLifecycleState, a -> "application " + a.getId()),
                CompartmentUsage.live(functions, tenancyId, compartmentId, StoredFunction::getCompartmentId,
                        StoredFunction::getLifecycleState, f -> "function " + f.getId())).toList();
    }

    /** An application holds its subnets and its network security groups. */
    @Override
    public List<String> resourcesUsing(String networkId) {
        return NetworkUsage.using(applications.scan(k -> true), networkId, StoredApplication::getLifecycleState,
                app -> NetworkUsage.ids(app.getSubnetIds(),
                        NetworkUsage.field(app.getSettings(), "networkSecurityGroupIds")),
                app -> "application " + app.getId()).toList();
    }
}
