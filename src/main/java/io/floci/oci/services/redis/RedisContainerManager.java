package io.floci.oci.services.redis;

import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.model.ContainerNetwork;
import io.floci.core.docker.PortAllocator;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.docker.ContainerBuilder;
import io.floci.oci.core.common.docker.ContainerLifecycleManager;
import io.floci.oci.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.oci.core.common.docker.ContainerLifecycleManager.ExecResult;
import io.floci.oci.core.common.docker.ContainerSpec;
import io.floci.oci.core.common.docker.ContainerStorageHelper;
import io.floci.oci.core.common.docker.ImageCacheService;
import io.floci.oci.core.tls.SidecarCertificates;
import io.floci.oci.core.tls.SidecarCertificates.ServerCertificate;
import io.floci.oci.services.redis.model.StoredRedisCluster;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;

/**
 * Runs the Valkey (or Redis) containers of OCI Cache clusters: one for a non-sharded cluster, one
 * per shard, joined into a Valkey cluster, for a sharded one. Every server accepts TLS only, as
 * OCI Cache does by default. It owns only the mechanics: it never reads the {@code mock} flag (the
 * service gates every call) and knows nothing about lifecycle states or work requests. The servers
 * keep their data in memory only, as a cache does.
 */
@ApplicationScoped
public class RedisContainerManager {

    private static final Logger LOG = Logger.getLogger(RedisContainerManager.class);

    /**
     * The port OCI Cache serves on, and the one clients assume
     * (docs.oracle.com/en-us/iaas/Content/ocicache/connecttocluster.htm).
     */
    static final int REDIS_PORT = 6379;
    /** The cluster bus of a shard node: the client port plus 10000, the Valkey default. */
    static final int CLUSTER_BUS_PORT = 16379;
    static final int SLOTS = 16384;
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

    /**
     * The containers that serve the cluster: one for a non-sharded cluster, and one per shard,
     * each the primary of its shard, for a sharded one. Replicas are not run.
     */
    public List<String> containerNames(StoredRedisCluster cluster) {
        if (!sharded(cluster)) {
            return List.of(cluster.getContainerName());
        }
        int shards = Math.max(cluster.getShardCount(), cluster.getShardHostPorts().size());
        List<String> names = new ArrayList<>();
        for (int shard = 1; shard <= shards; shard++) {
            names.add(shardContainerName(cluster, shard));
        }
        return names;
    }

    static String shardContainerName(StoredRedisCluster cluster, int shard) {
        return cluster.getContainerName() + "-" + shard;
    }

    static boolean sharded(StoredRedisCluster cluster) {
        return "SHARDED".equals(cluster.getClusterMode());
    }

    /** The addresses clients are given: the cluster's one container, or each shard's, in shard order. */
    public List<EndpointInfo> clientEndpoints(StoredRedisCluster cluster) {
        if (!sharded(cluster)) {
            return List.of(lifecycleManager.clientEndpoint(cluster.getContainerName(), REDIS_PORT,
                    cluster.getHostPort()));
        }
        List<EndpointInfo> endpoints = new ArrayList<>();
        List<Integer> ports = cluster.getShardHostPorts();
        for (int shard = 1; shard <= cluster.getShardCount(); shard++) {
            int hostPort = shard <= ports.size() ? ports.get(shard - 1) : 0;
            endpoints.add(lifecycleManager.clientEndpoint(shardContainerName(cluster, shard), REDIS_PORT, hostPort));
        }
        return endpoints;
    }

    /**
     * Starts the cluster's containers and records their host ports on {@code cluster}. The image is
     * pulled before a port is claimed, so a slow first pull holds nothing. Every container serves
     * TLS only, on 6379, with a certificate floci-oci's sidecar CA issues for the names clients
     * reach it by. On failure every container started is removed and its port released before the
     * exception is rethrown.
     */
    public void start(StoredRedisCluster cluster) {
        String image = image(cluster.getSoftwareVersion());
        imageCacheService.ensureImageExists(containerBuilder.newContainer(image).build().image());

        boolean sharded = sharded(cluster);
        int count = sharded ? cluster.getShardCount() : 1;
        List<String> names = new ArrayList<>();
        for (int node = 1; node <= count; node++) {
            names.add(sharded ? shardContainerName(cluster, node) : cluster.getContainerName());
        }
        List<String> hosts = new ArrayList<>(names);
        hosts.add(lifecycleManager.daemonHost());
        ServerCertificate certificate = certificates.issue(hosts);

        List<Integer> previous = sharded ? cluster.getShardHostPorts() : List.of(cluster.getHostPort());
        List<Integer> claimed = new ArrayList<>();
        try {
            for (int node = 0; node < count; node++) {
                String name = names.get(node);
                lifecycleManager.removeIfExists(name);
                int hostPort = claimPort(node < previous.size() ? previous.get(node) : 0);
                claimed.add(hostPort);
                EndpointInfo announced = lifecycleManager.clientEndpoint(name, REDIS_PORT, hostPort);
                ContainerSpec spec = containerBuilder.newContainer(image)
                        .withName(name)
                        .withCmd(command(cluster.getSoftwareVersion(), sharded ? announced : null))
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
            }
        } catch (RuntimeException e) {
            for (int node = 0; node < claimed.size(); node++) {
                lifecycleManager.removeIfExists(names.get(node));
                portAllocator.release(claimed.get(node));
            }
            throw e;
        }
        if (sharded) {
            cluster.setShardHostPorts(claimed);
        } else {
            cluster.setHostPort(claimed.getFirst());
        }
        LOG.infov("Started {0} for OCI Cache cluster {1} on host ports {2}", image, cluster.getId(), claimed);
    }

    /**
     * The container's command: write the TLS material the environment carries where the server
     * reads it, then start the server with TLS only on {@link #REDIS_PORT}. A shard node also runs
     * in cluster mode, with its cluster bus on TLS too, and announces the host name and port a
     * client reaches it at, so CLUSTER SLOTS and MOVED replies name addresses the client can use.
     */
    static List<String> command(String softwareVersion, EndpointInfo announced) {
        Engine engine = engine(softwareVersion);
        List<String> command = new ArrayList<>(List.of("sh", "-c", TLS_SCRIPT + engine.server() + " \"$@\"",
                "sh",
                "--port", "0",
                "--tls-port", String.valueOf(REDIS_PORT),
                "--tls-cert-file", TLS_DIR + "/server.crt",
                "--tls-key-file", TLS_DIR + "/server.key",
                "--tls-ca-cert-file", TLS_DIR + "/ca.crt",
                "--tls-auth-clients", "no",
                "--protected-mode", "no", "--save", "", "--appendonly", "no"));
        if (announced != null) {
            command.addAll(List.of(
                    "--cluster-enabled", "yes",
                    "--cluster-config-file", "nodes.conf",
                    "--cluster-port", String.valueOf(CLUSTER_BUS_PORT),
                    "--tls-cluster", "yes",
                    "--tls-replication", "yes",
                    "--cluster-announce-hostname", announced.host(),
                    "--cluster-announce-tls-port", String.valueOf(announced.port()),
                    "--cluster-preferred-endpoint-type", "hostname"));
        }
        return command;
    }

    public boolean isRunning(StoredRedisCluster cluster) {
        for (String name : containerNames(cluster)) {
            if (!lifecycleManager.isContainerRunning(name)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Whether the cluster serves clients. A non-sharded cluster is ready once its server answers a
     * PING over TLS, asked through its own CLI inside the container. A sharded one is ready once
     * every shard answers and they form one cluster with every slot assigned; until then each
     * call takes the next formation step, so it runs on the readiness poller, never a request.
     */
    public boolean probeReady(StoredRedisCluster cluster) {
        Engine engine = engine(cluster.getSoftwareVersion());
        List<String> names = containerNames(cluster);
        for (String name : names) {
            ExecResult result = cli(engine, name, "PING");
            if (!result.succeeded() || result.stdout() == null || !result.stdout().contains("PONG")) {
                return false;
            }
        }
        if (!sharded(cluster)) {
            return true;
        }
        if (formed(engine, names)) {
            return true;
        }
        form(engine, names);
        return false;
    }

    /** Every node reports cluster_state:ok and knows every other node. */
    private boolean formed(Engine engine, List<String> names) {
        for (String name : names) {
            ExecResult info = cli(engine, name, "CLUSTER", "INFO");
            if (!info.succeeded() || info.stdout() == null) {
                return false;
            }
            List<String> lines = info.stdout().lines().map(String::strip).toList();
            if (!lines.contains("cluster_state:ok") || !lines.contains("cluster_known_nodes:" + names.size())) {
                return false;
            }
        }
        return true;
    }

    /**
     * One formation pass, what {@code valkey-cli --cluster create} does without replicas: a distinct
     * config epoch per node, an even share of the 16384 slots per shard, then a MEET from the first
     * node to each other. Every step is idempotent in effect: a node that already has its epoch or
     * its slots refuses the repeat, which is harmless and only logged.
     */
    private void form(Engine engine, List<String> names) {
        List<String> addresses = new ArrayList<>();
        for (String name : names) {
            addresses.add(busAddress(name));
        }
        List<int[]> ranges = slotRanges(names.size());
        for (int node = 0; node < names.size(); node++) {
            String name = names.get(node);
            logRefusal(name, cli(engine, name, "CLUSTER", "SET-CONFIG-EPOCH", String.valueOf(node + 1)));
            logRefusal(name, cli(engine, name, "CLUSTER", "ADDSLOTSRANGE",
                    String.valueOf(ranges.get(node)[0]), String.valueOf(ranges.get(node)[1])));
        }
        for (int node = 1; node < names.size(); node++) {
            logRefusal(names.getFirst(), cli(engine, names.getFirst(), "CLUSTER", "MEET", addresses.get(node),
                    String.valueOf(REDIS_PORT), String.valueOf(CLUSTER_BUS_PORT)));
        }
    }

    /** The first and last slot of each shard: 16384 slots split as evenly as they go, in order. */
    static List<int[]> slotRanges(int shards) {
        List<int[]> ranges = new ArrayList<>();
        int first = 0;
        for (int shard = 0; shard < shards; shard++) {
            int size = SLOTS / shards + (shard < SLOTS % shards ? 1 : 0);
            ranges.add(new int[]{first, first + size - 1});
            first += size;
        }
        return ranges;
    }

    /**
     * The address the other shards reach this node's cluster bus at: its IP on the network the
     * shards share (CLUSTER MEET takes an IP, not a name). Every shard is created on the same
     * network, so the first network by name that the node is on is that one.
     */
    private String busAddress(String name) {
        InspectContainerResponse inspect = lifecycleManager.inspect(name)
                .orElseThrow(() -> new IllegalStateException("Container " + name + " is gone"));
        Map<String, ContainerNetwork> networks = inspect.getNetworkSettings().getNetworks();
        if (networks != null) {
            for (String network : new TreeSet<>(networks.keySet())) {
                String ip = networks.get(network).getIpAddress();
                if (ip != null && !ip.isBlank()) {
                    return ip;
                }
            }
        }
        return inspect.getNetworkSettings().getIpAddress();
    }

    private static void logRefusal(String name, ExecResult result) {
        String stdout = result.stdout() != null ? result.stdout().strip() : "";
        if (!result.succeeded() || stdout.startsWith("ERR") || stdout.contains("(error)")) {
            LOG.debugv("OCI Cache shard {0} refused a formation step: {1} {2}", name, stdout, result.stderr());
        }
    }

    /** One CLI command against the node's own TLS port, verifying it with the CA it was given. */
    private ExecResult cli(Engine engine, String name, String... arguments) {
        List<String> command = new ArrayList<>(List.of(engine.cli(), "--tls", "--cacert", TLS_DIR + "/ca.crt",
                "-h", "127.0.0.1", "-p", String.valueOf(REDIS_PORT)));
        command.addAll(List.of(arguments));
        return lifecycleManager.exec(name, List.of(), command, PROBE_TIMEOUT);
    }

    /**
     * Removes every container of the cluster and releases its ports. A container that is already
     * gone counts as removed; any other Docker error propagates and the ports stay reserved.
     */
    public void stop(StoredRedisCluster cluster) {
        for (String name : containerNames(cluster)) {
            lifecycleManager.forceRemove(name);
        }
        if (cluster.getHostPort() > 0) {
            portAllocator.release(cluster.getHostPort());
        }
        for (int port : cluster.getShardHostPorts()) {
            if (port > 0) {
                portAllocator.release(port);
            }
        }
    }

    /**
     * The port the cluster had before, when nothing else holds it, so its endpoint survives a
     * restart; otherwise the first free one from {@code base-port}.
     */
    private int claimPort(int previous) {
        if (previous > 0 && portAllocator.allocateIfFree(previous).isPresent()) {
            return previous;
        }
        return portAllocator.allocate(config.services().redis().basePort(), config.services().redis().maxPort());
    }
}
