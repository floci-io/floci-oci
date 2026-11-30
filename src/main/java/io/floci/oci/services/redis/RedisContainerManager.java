package io.floci.oci.services.redis;

import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.docker.ContainerBuilder;
import io.floci.oci.core.common.docker.ContainerLifecycleManager;
import io.floci.oci.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.oci.core.common.docker.ContainerLifecycleManager.ExecResult;
import io.floci.oci.core.common.docker.ContainerSpec;
import io.floci.oci.core.common.docker.ContainerStorageHelper;
import io.floci.oci.core.common.docker.ImageCacheService;
import io.floci.oci.core.common.docker.PortAllocator;
import io.floci.oci.services.redis.model.StoredRedisCluster;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * Runs one Valkey (or Redis) container per OCI Cache cluster. It owns only the mechanics: it never
 * reads the {@code mock} flag (the service gates every call) and knows nothing about lifecycle
 * states or work requests. The server keeps its data in memory only, as a cache does.
 */
@ApplicationScoped
public class RedisContainerManager {

    private static final Logger LOG = Logger.getLogger(RedisContainerManager.class);

    /**
     * The port OCI Cache serves on, and the one clients assume
     * (docs.oracle.com/en-us/iaas/Content/ocicache/connecttocluster.htm).
     */
    static final int REDIS_PORT = 6379;
    private static final int SHORT_ID_LENGTH = 16;
    private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(5);

    /** The image family, tag and server binaries of one softwareVersion value. */
    record Engine(boolean valkey, String tag) {
        String server() {
            return valkey ? "valkey-server" : "redis-server";
        }

        String cli() {
            return valkey ? "valkey-cli" : "redis-cli";
        }
    }

    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final ImageCacheService imageCacheService;
    private final PortAllocator portAllocator;
    private final EmulatorConfig config;

    @Inject
    public RedisContainerManager(ContainerBuilder containerBuilder,
                                 ContainerLifecycleManager lifecycleManager,
                                 ImageCacheService imageCacheService,
                                 PortAllocator portAllocator,
                                 EmulatorConfig config) {
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.imageCacheService = imageCacheService;
        this.portAllocator = portAllocator;
        this.config = config;
    }

    /** The engine behind each RedisClusterSoftwareVersionEnum value of oci-go-sdk/redis. */
    static Engine engine(String softwareVersion) {
        return switch (softwareVersion) {
            case "VALKEY_8_1" -> new Engine(true, "8.1");
            case "VALKEY_7_2" -> new Engine(true, "7.2");
            case "REDIS_7_0" -> new Engine(false, "7.0");
            case "V7_0_5" -> new Engine(false, "7.0.5");
            default -> throw new IllegalArgumentException("Unknown softwareVersion " + softwareVersion);
        };
    }

    String image(String softwareVersion) {
        Engine engine = engine(softwareVersion);
        String template = engine.valkey() ? config.services().redis().valkeyImage()
                : config.services().redis().redisImage();
        return template.replace("{version}", engine.tag());
    }

    /** The container's name: the end of the OCID's unique part, since a name must fit a DNS label. */
    public String containerName(String clusterId) {
        return ContainerStorageHelper.dockerName(config,
                "redis-" + clusterId.substring(Math.max(0, clusterId.length() - SHORT_ID_LENGTH)));
    }

    /** The address clients are given for this cluster's port. */
    public EndpointInfo clientEndpoint(StoredRedisCluster cluster) {
        return lifecycleManager.clientEndpoint(cluster.getContainerName(), REDIS_PORT, cluster.getHostPort());
    }

    /**
     * Starts the cluster's container and records its host port on {@code cluster}. The image is
     * pulled before a port is claimed, so a slow first pull holds nothing. On failure the container
     * is removed and the port released before the exception is rethrown.
     */
    public void start(StoredRedisCluster cluster) {
        Engine engine = engine(cluster.getSoftwareVersion());
        String image = image(cluster.getSoftwareVersion());
        imageCacheService.ensureImageExists(containerBuilder.newContainer(image).build().image());

        String name = cluster.getContainerName();
        lifecycleManager.removeIfExists(name);
        int hostPort = claimPort(cluster.getHostPort());
        try {
            ContainerSpec spec = containerBuilder.newContainer(image)
                    .withName(name)
                    .withCmd(List.of(engine.server(), "--port", String.valueOf(REDIS_PORT),
                            "--protected-mode", "no", "--save", "", "--appendonly", "no"))
                    .withPortBinding(REDIS_PORT, hostPort)
                    .withDockerNetwork(Optional.empty())
                    .withEmbeddedDns()
                    .withLogRotation()
                    .withLabels(ContainerStorageHelper.resourceIdentityLabels(
                            "redis", cluster.getId(), cluster.getCompartmentId(), cluster.getRegion()))
                    .build();
            lifecycleManager.createAndStart(spec);
            cluster.setHostPort(hostPort);
            LOG.infov("Started {0} for OCI Cache cluster {1} on host port {2}", image, cluster.getId(), hostPort);
        } catch (RuntimeException e) {
            lifecycleManager.removeIfExists(name);
            portAllocator.release(hostPort);
            throw e;
        }
    }

    public boolean isRunning(StoredRedisCluster cluster) {
        return lifecycleManager.isContainerRunning(cluster.getContainerName());
    }

    /** Whether the server answers a RESP PING, asked through its own CLI inside the container. */
    public boolean probeReady(StoredRedisCluster cluster) {
        Engine engine = engine(cluster.getSoftwareVersion());
        ExecResult result = lifecycleManager.exec(cluster.getContainerName(), List.of(),
                List.of(engine.cli(), "-p", String.valueOf(REDIS_PORT), "PING"), PROBE_TIMEOUT);
        return result.succeeded() && result.stdout() != null && result.stdout().contains("PONG");
    }

    /**
     * Removes the container and releases its port. A container that is already gone counts as
     * removed; any other Docker error propagates and the port stays reserved.
     */
    public void stop(StoredRedisCluster cluster) {
        lifecycleManager.forceRemove(cluster.getContainerName());
        if (cluster.getHostPort() > 0) {
            portAllocator.release(cluster.getHostPort());
        }
    }

    /**
     * The port the cluster had before, when nothing else holds it, so its endpoint survives a
     * restart; otherwise the first free one from {@code base-port}.
     */
    private int claimPort(int previous) {
        if (previous > 0 && portAllocator.reclaim(previous)) {
            return previous;
        }
        return portAllocator.allocate(config.services().redis().basePort(), config.services().redis().maxPort());
    }
}
