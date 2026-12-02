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
import io.floci.oci.core.tls.SidecarCertificates;
import io.floci.oci.core.tls.SidecarCertificates.ServerCertificate;
import io.floci.oci.services.redis.model.StoredRedisCluster;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Runs one Valkey (or Redis) container per OCI Cache cluster. It owns only the mechanics: it never
 * reads the {@code mock} flag (the service gates every call) and knows nothing about lifecycle
 * states or work requests. The server accepts TLS only, as OCI Cache does by default, and keeps
 * its data in memory only, as a cache does.
 */
@ApplicationScoped
public class RedisContainerManager {

    private static final Logger LOG = Logger.getLogger(RedisContainerManager.class);

    /**
     * The port OCI Cache serves on, and the one clients assume
     * (docs.oracle.com/en-us/iaas/Content/ocicache/connecttocluster.htm).
     */
    static final int REDIS_PORT = 6379;
    static final String TLS_DIR = "/tls";
    static final String TLS_CERT_ENV = "FLOCI_TLS_CERT";
    static final String TLS_KEY_ENV = "FLOCI_TLS_KEY";
    static final String TLS_CA_ENV = "FLOCI_TLS_CA";
    /** Writes the TLS material the container received in its environment, then execs the server. */
    private static final String TLS_SCRIPT = String.join(" && ",
            "mkdir -p " + TLS_DIR,
            "printf '%s\\n' \"$" + TLS_CERT_ENV + "\" > " + TLS_DIR + "/server.crt",
            "printf '%s\\n' \"$" + TLS_KEY_ENV + "\" > " + TLS_DIR + "/server.key",
            "printf '%s\\n' \"$" + TLS_CA_ENV + "\" > " + TLS_DIR + "/ca.crt",
            "chmod 600 " + TLS_DIR + "/server.key",
            "unset " + TLS_CERT_ENV + " " + TLS_KEY_ENV + " " + TLS_CA_ENV,
            "exec ");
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
    private final SidecarCertificates certificates;

    @Inject
    public RedisContainerManager(ContainerBuilder containerBuilder,
                                 ContainerLifecycleManager lifecycleManager,
                                 ImageCacheService imageCacheService,
                                 PortAllocator portAllocator,
                                 EmulatorConfig config,
                                 SidecarCertificates certificates) {
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.imageCacheService = imageCacheService;
        this.portAllocator = portAllocator;
        this.config = config;
        this.certificates = certificates;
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
     * pulled before a port is claimed, so a slow first pull holds nothing. The server serves TLS
     * only, on 6379, with a certificate floci-oci's sidecar CA issues for the names clients reach
     * it by. On failure the container is removed and the port released before the exception is
     * rethrown.
     */
    public void start(StoredRedisCluster cluster) {
        String image = image(cluster.getSoftwareVersion());
        imageCacheService.ensureImageExists(containerBuilder.newContainer(image).build().image());

        String name = cluster.getContainerName();
        ServerCertificate certificate = certificates.issue(List.of(name, lifecycleManager.daemonHost()));
        lifecycleManager.removeIfExists(name);
        int hostPort = claimPort(cluster.getHostPort());
        try {
            ContainerSpec spec = containerBuilder.newContainer(image)
                    .withName(name)
                    .withCmd(command(cluster.getSoftwareVersion()))
                    .withEnv(TLS_CERT_ENV, certificate.certificatePem())
                    .withEnv(TLS_KEY_ENV, certificate.privateKeyPem())
                    .withEnv(TLS_CA_ENV, certificate.caPem())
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

    /**
     * The container's command: write the TLS material the environment carries where the server
     * reads it, then start the server with TLS only on {@link #REDIS_PORT}.
     */
    static List<String> command(String softwareVersion) {
        Engine engine = engine(softwareVersion);
        return new ArrayList<>(List.of("sh", "-c", TLS_SCRIPT + engine.server() + " \"$@\"",
                "sh",
                "--port", "0",
                "--tls-port", String.valueOf(REDIS_PORT),
                "--tls-cert-file", TLS_DIR + "/server.crt",
                "--tls-key-file", TLS_DIR + "/server.key",
                "--tls-ca-cert-file", TLS_DIR + "/ca.crt",
                "--tls-auth-clients", "no",
                "--protected-mode", "no", "--save", "", "--appendonly", "no"));
    }

    public boolean isRunning(StoredRedisCluster cluster) {
        return lifecycleManager.isContainerRunning(cluster.getContainerName());
    }

    /**
     * Whether the server answers a RESP PING over TLS, asked through its own CLI inside the
     * container, verifying it with the CA it was given.
     */
    public boolean probeReady(StoredRedisCluster cluster) {
        Engine engine = engine(cluster.getSoftwareVersion());
        ExecResult result = lifecycleManager.exec(cluster.getContainerName(), List.of(),
                List.of(engine.cli(), "--tls", "--cacert", TLS_DIR + "/ca.crt", "-h", "127.0.0.1",
                        "-p", String.valueOf(REDIS_PORT), "PING"), PROBE_TIMEOUT);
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
