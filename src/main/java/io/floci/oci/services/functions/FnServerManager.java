package io.floci.oci.services.functions;

import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.CurrentContainerNetworkResolver;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.docker.ContainerBuilder;
import io.floci.oci.core.common.docker.ContainerLifecycleManager;
import io.floci.oci.core.common.docker.ContainerSpec;
import io.floci.oci.core.common.docker.ContainerStorageHelper;
import io.floci.oci.core.common.docker.PortAllocator;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.function.Consumer;

/**
 * Driver for the shared {@code fnproject/fnserver} sidecar — the open-source engine
 * behind OCI Functions. One container serves every application; it spawns the actual
 * function containers itself via the mounted Docker socket.
 *
 * <p>Deliberately flag-free (the {@code mock()} gate lives in {@link FunctionsService})
 * and never blocks a request thread beyond the lazy first start. Lifecycle follows the
 * shared-sidecar shape: lazy idempotent {@link #ensureStarted()}, self-healing when the
 * container died underneath us, {@link PortAllocator#release(int)} on stop.
 */
@ApplicationScoped
public class FnServerManager {

    private static final Logger LOG = Logger.getLogger(FnServerManager.class);
    private static final int FN_PORT = 8080;
    private static final Duration LOG_TIMEOUT = Duration.ofSeconds(10);

    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final ContainerDetector containerDetector;
    private final PortAllocator portAllocator;
    private final CurrentContainerNetworkResolver networkResolver;
    private final EmulatorConfig config;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    private volatile String containerId;
    private volatile String baseUrl;
    private volatile int hostPort = -1;

    @Inject
    public FnServerManager(ContainerBuilder containerBuilder,
                           ContainerLifecycleManager lifecycleManager,
                           ContainerDetector containerDetector,
                           PortAllocator portAllocator,
                           CurrentContainerNetworkResolver networkResolver,
                           EmulatorConfig config) {
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.containerDetector = containerDetector;
        this.portAllocator = portAllocator;
        this.networkResolver = networkResolver;
        this.config = config;
    }

    /** Lazily starts (or restarts) the shared fnserver container. Idempotent. */
    public synchronized void ensureStarted() {
        if (containerId != null && lifecycleManager.isContainerRunning(containerId)) {
            return;
        }
        if (containerId != null) {
            LOG.warn("fnserver container died — restarting");
            stop();
        }
        String name = ContainerStorageHelper.dockerName(config, "fnserver");
        lifecycleManager.removeIfExists(name);
        int port = portAllocator.allocate(
                config.services().functions().serverBasePort(),
                config.services().functions().serverMaxPort());
        ContainerLifecycleManager.ContainerInfo info;
        try {
            info = startContainer(name, port);
        } catch (RuntimeException e) {
            // stop() only releases a port recorded after a successful start.
            portAllocator.release(port);
            throw e;
        }
        containerId = info.containerId();
        hostPort = port;
        try {
            baseUrl = "http://" + reachableEndpoint(info.containerId(), port);
        } catch (RuntimeException e) {
            // A running container without an address would short-circuit every later call; start over next time.
            stop();
            throw e;
        }
        LOG.infof("fnserver started (%s) at %s", containerId, baseUrl);
    }

    /**
     * Where floci-oci reaches fnserver. In a container that is the sidecar's IP on the network they
     * share, which also works on Docker's default {@code bridge}, where container names do not
     * resolve. On the host it is the published port on the Docker daemon's host, which is not
     * {@code localhost} when the daemon is remote.
     */
    private String reachableEndpoint(String id, int port) {
        if (!containerDetector.isRunningInContainer()) {
            return lifecycleManager.daemonHost() + ":" + port;
        }
        String network = config.docker().network()
                .filter(n -> !n.isBlank())
                .or(networkResolver::resolveNetworkName)
                .orElse(null);
        ContainerLifecycleManager.EndpointInfo info = lifecycleManager.resolveEndpoint(id, FN_PORT, network);
        String host = info.host().contains(":") ? "[" + info.host() + "]" : info.host();
        return host + ":" + info.port();
    }

    private ContainerLifecycleManager.ContainerInfo startContainer(String name, int port) {
        // fnserver hands each function container a unix socket under its iofs directory.
        // Function containers are siblings on the SAME daemon, so the directory is shared
        // through a NAMED VOLUME whose name doubles as the daemon-side bind source
        // (FN_IOFS_DOCKER_PATH=<volumeName>) — the recipe from fnproject/fn's own Makefile.
        // Host bind-mounts break here: unix sockets don't survive Docker Desktop's shared
        // filesystems, failing every invoke with "Container failed to initialize".
        String iofsVolume = name + "-iofs";
        lifecycleManager.ensureVolume(iofsVolume);
        ContainerSpec spec = containerBuilder.newContainer(config.services().functions().serverImage())
                .withName(name)
                .withEnv("FN_LOG_LEVEL", "debug")
                .withEnv("FN_LOG_FORMAT", "json")
                .withEnv("FN_IOFS_PATH", "/iofs")
                .withEnv("FN_IOFS_DOCKER_PATH", iofsVolume)
                .withPortBinding(FN_PORT, port)
                .withBind("/var/run/docker.sock", "/var/run/docker.sock")
                .withNamedVolume(iofsVolume, "/iofs")
                .withDockerNetwork(config.docker().network())
                .withEmbeddedDns()
                .withLogRotation()
                // One Fn server serves every tenancy and region, so it names no resource,
                // compartment or region.
                .withLabels(ContainerStorageHelper.resourceIdentityLabels("functions", null, null, null))
                .build();
        return lifecycleManager.createAndStart(spec);
    }

    /** One cheap readiness probe — the service's poller decides how often to ask. */
    public boolean isReady() {
        if (baseUrl == null) {
            return false;
        }
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + "/version"))
                    .timeout(Duration.ofSeconds(2)).GET().build();
            return http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode() == 200;
        } catch (Exception e) {
            return false;
        }
    }

    public boolean isStarted() {
        return containerId != null;
    }

    public String baseUrl() {
        return baseUrl;
    }

    public HttpClient httpClient() {
        return http;
    }

    /**
     * Passes fnserver's own log since {@code since} to {@code line}, one JSON object each; nothing when it is not
     * running. At its debug level that has each line a function prints, with the id of the call.
     *
     * @return whether all of it was read
     */
    public boolean readLogLines(Instant since, Consumer<String> line) {
        String id = containerId;
        return id == null || lifecycleManager.readLogLines(id, since, LOG_TIMEOUT, line);
    }

    public synchronized void stop() {
        if (containerId != null) {
            try {
                lifecycleManager.stopAndRemove(containerId, null);
                lifecycleManager.removeVolume(
                        ContainerStorageHelper.dockerName(config, "fnserver") + "-iofs");
            } catch (Exception e) {
                LOG.warnv("Failed to stop fnserver container: {0}", e.getMessage());
            }
            containerId = null;
            baseUrl = null;
        }
        if (hostPort > 0) {
            portAllocator.release(hostPort);
            hostPort = -1;
        }
    }
}
