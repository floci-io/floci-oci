package io.floci.oci.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.CreateContainerCmd;
import com.github.dockerjava.api.command.CreateContainerResponse;
import com.github.dockerjava.api.command.CreateVolumeCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.InspectImageResponse;
import com.github.dockerjava.api.command.UpdateContainerCmd;
import com.github.dockerjava.api.exception.DockerException;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Bind;
import com.github.dockerjava.api.model.Capability;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ContainerConfig;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.Device;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.Mount;
import com.github.dockerjava.api.model.MountType;
import com.github.dockerjava.api.model.Ports;
import com.github.dockerjava.api.model.StreamType;
import com.github.dockerjava.core.command.WaitContainerResultCallback;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.ContainerExec;
import io.floci.core.docker.RetryingTarCopier;
import io.floci.oci.config.EmulatorConfig;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Manages Docker container lifecycle operations including create, start, stop, and remove.
 * Consolidates common container management patterns used across Floci services.
 *
 * <p>Shared code: other Floci emulators have their own copy. Replace this one when floci-core has it, see
 * <a href="https://github.com/floci-io/floci-core/issues/48">floci-core#48</a>.
 */
@ApplicationScoped
public class ContainerLifecycleManager {

    private static final Logger LOG = Logger.getLogger(ContainerLifecycleManager.class);
    private static final String LOOPBACK = "127.0.0.1";

    private final DockerClient dockerClient;
    private final ImageCacheService imageCacheService;
    private final ContainerDetector containerDetector;
    private final EmulatorConfig config;

    /** Volumes whose shared-ownership root has already been initialised this process (run-once guard). */
    private final ConcurrentHashMap<String, Boolean> initializedSharedVolumes = new ConcurrentHashMap<>();

    @Inject
    public ContainerLifecycleManager(DockerClient dockerClient,
                                     ImageCacheService imageCacheService,
                                     ContainerDetector containerDetector,
                                     EmulatorConfig config) {
        this.dockerClient = dockerClient;
        this.imageCacheService = imageCacheService;
        this.containerDetector = containerDetector;
        this.config = config;
    }

    /**
     * Creates and immediately starts a container. Delegates to
     * {@link #create} and {@link #startCreated}. Suitable when no
     * filesystem modifications are needed between creation and start.
     *
     * @param spec the container specification
     * @return information about the created container including resolved endpoints
     */
    public ContainerInfo createAndStart(ContainerSpec spec) {
        String containerId = create(spec);
        try {
            return startCreated(containerId, spec);
        } catch (Exception e) {
            // A failed start (e.g. host-port conflict) must not leak the created
            // container: retrying callers would accumulate Created containers and
            // fixed-name callers would hit name conflicts on the next attempt.
            removeIfExists(containerId);
            throw e;
        }
    }

    /**
     * Creates a container without starting it. Use {@link #startCreated} to
     * start it after any pre-start setup (e.g. copying files into the
     * container filesystem).
     *
     * @param spec the container specification
     * @return the container ID
     */
    public String create(ContainerSpec spec) {
        LOG.debugv("Creating container from spec: image={0}, name={1}", spec.image(), spec.name());

        imageCacheService.ensureImageExists(spec.image());

        HostConfig hostConfig = buildHostConfig(spec);

        CreateContainerCmd createCmd = dockerClient.createContainerCmd(spec.image())
                .withHostConfig(hostConfig);

        if (spec.name() != null) {
            createCmd.withName(spec.name());
        }
        createCmd.withLabels(mergedLabels(spec.labels()));
        if (spec.user() != null && !spec.user().isBlank()) {
            createCmd.withUser(spec.user());
        }
        if (spec.env() != null && !spec.env().isEmpty()) {
            createCmd.withEnv(spec.env());
        }
        if (spec.cmd() != null && !spec.cmd().isEmpty()) {
            createCmd.withCmd(spec.cmd());
        }
        if (spec.entrypoint() != null && !spec.entrypoint().isEmpty()) {
            createCmd.withEntrypoint(spec.entrypoint());
        }
        if (spec.workingDir() != null && !spec.workingDir().isBlank()) {
            createCmd.withWorkingDir(spec.workingDir());
        }
        if (spec.exposedPorts() != null && !spec.exposedPorts().isEmpty()) {
            ExposedPort[] exposed = spec.exposedPorts().stream()
                    .map(ExposedPort::tcp)
                    .toArray(ExposedPort[]::new);
            createCmd.withExposedPorts(exposed);
        }

        CreateContainerResponse response = createCmd.exec();
        String containerId = response.getId();
        LOG.infov("Created container {0} (name={1}, not yet started)", containerId, spec.name());
        return containerId;
    }

    /**
     * Starts a previously created container and resolves its endpoints.
     *
     * @param containerId the container ID returned by {@link #create}
     * @param spec the original spec (needed for network and endpoint resolution)
     * @return information about the running container including resolved endpoints
     */
    public ContainerInfo startCreated(String containerId, ContainerSpec spec) {
        dockerClient.startContainerCmd(containerId).exec();
        LOG.infov("Started container {0}", containerId);

        if (spec.networkMode() != null && !spec.networkMode().isBlank() && spec.hasPortBindings()) {
            try {
                dockerClient.connectToNetworkCmd()
                        .withContainerId(containerId)
                        .withNetworkId(spec.networkMode())
                        .exec();
                LOG.debugv("Connected container {0} to network {1}", containerId, spec.networkMode());
            } catch (Exception e) {
                LOG.warnv("Could not connect container {0} to network {1}: {2}",
                        containerId, spec.networkMode(), e.getMessage());
            }
        }

        Map<Integer, EndpointInfo> endpoints = resolveEndpoints(containerId, spec);
        return new ContainerInfo(containerId, endpoints);
    }

    /**
     * Stops and removes a container, closing any associated log stream.
     *
     * @param containerId the container ID to stop and remove
     * @param logStream optional log stream to close (may be null)
     */
    public void stopAndRemove(String containerId, Closeable logStream) {
        LOG.infov("Stopping container {0}", containerId);

        // Close log stream first
        if (logStream != null) {
            try {
                logStream.close();
            } catch (Exception e) {
                LOG.debugv("Error closing log stream: {0}", e.getMessage());
            }
        }

        // Stop container
        try {
            dockerClient.stopContainerCmd(containerId).withTimeout(5).exec();
        } catch (NotFoundException e) {
            LOG.debugv("Container {0} not found (already removed)", containerId);
            return;
        } catch (Exception e) {
            LOG.warnv("Error stopping container {0}: {1}", containerId, e.getMessage());
        }

        // Remove container
        try {
            dockerClient.removeContainerCmd(containerId).withForce(true).exec();
            LOG.debugv("Removed container {0}", containerId);
        } catch (NotFoundException e) {
            // Already gone
        } catch (Exception e) {
            LOG.warnv("Error removing container {0}: {1}", containerId, e.getMessage());
        }
    }

    /**
     * Creates a named volume if it does not already exist. Idempotent — safe to call on every
     * container start. Labels the volume {@code floci=true} and
     * {@code floci_emulator=floci-oci} so both
     * {@code docker volume prune --filter label=floci=true} (all emulators) and
     * {@code --filter label=floci_emulator=floci-oci} (this emulator only) work.
     */
    public void ensureVolume(String volumeName) {
        ensureVolume(volumeName, Map.of());
    }

    /**
     * Like {@link #ensureVolume(String)}, creating the volume with the local driver's
     * {@code driverOpts} (for example {@code type=tmpfs, device=tmpfs} for a memory-backed volume
     * that every container mounting it shares). An existing volume is left as it is.
     */
    public void ensureVolume(String volumeName, Map<String, String> driverOpts) {
        if (!volumeExists(volumeName)) {
            CreateVolumeCmd create = dockerClient.createVolumeCmd()
                    .withName(volumeName)
                    .withLabels(ContainerStorageHelper.defaultLabels(config));
            if (!driverOpts.isEmpty()) {
                create.withDriverOpts(driverOpts);
            }
            create.exec();
            LOG.debugv("Created volume {0}", volumeName);
        }
    }

    private Map<String, String> mergedLabels(Map<String, String> specLabels) {
        Map<String, String> labels = ContainerStorageHelper.defaultLabels(config);
        if (specLabels != null) {
            labels.putAll(specLabels);
        }
        return ContainerStorageHelper.withLegacyAliases(labels);
    }

    /**
     * Ensures the named volume exists (see {@link #ensureVolume}) and, when POSIX ownership is
     * requested, initialises the volume root once to emulate an Amazon EFS access point's
     * {@code RootDirectory.CreationInfo}. A Docker named volume is created {@code root:root 0755},
     * so a container whose image runs as a non-root {@code USER} (as ECS tasks and
     * access-point-mounted workloads typically do) cannot create files on it. This chowns/chmods
     * the mount root inside a short-lived helper container. A 4-digit octal
     * {@code rootPermissions} (e.g. {@code "2775"}) carries the setgid bit, so subdirectories
     * inherit the owner gid — matching {@code CreationInfo.Permissions} exactly.
     *
     * <p>The initialisation runs at most once per volume name per process. When no ownership is
     * configured (all of {@code ownerUid}/{@code ownerGid}/{@code rootPermissions} empty) this
     * degrades to a plain {@link #ensureVolume}, so the default behaviour is unchanged.
     *
     * @param volumeName      the named volume
     * @param ownerUid        owner uid for the volume root (EFS {@code CreationInfo.OwnerUid})
     * @param ownerGid        owner gid for the volume root (EFS {@code CreationInfo.OwnerGid})
     * @param rootPermissions octal permissions for the volume root (e.g. {@code "0777"}); empty skips init
     * @param initImage       lightweight image used for the one-off chown/chmod helper
     */
    public void ensureSharedVolume(String volumeName, OptionalLong ownerUid, OptionalLong ownerGid,
                                   Optional<String> rootPermissions, String initImage) {
        ensureVolume(volumeName);
        if (rootPermissions.isEmpty() && ownerUid.isEmpty() && ownerGid.isEmpty()) {
            return;
        }
        // An EFS access point's CreationInfo requires OwnerUid and OwnerGid together; reject a
        // partial ownership config rather than emitting a malformed `chown uid:` (whose trailing
        // colon makes chown resolve the login group and fail in busybox for an unknown uid).
        if (ownerUid.isPresent() != ownerGid.isPresent()) {
            throw new IllegalArgumentException(
                    "floci.storage.efs owner-uid and owner-gid must be set together");
        }
        // Validate before splicing into the helper's `sh -c`, matching CreationInfo.Permissions
        // (^[0-7]{3,4}$), so a typo can't produce a mangled script that soft-fails.
        rootPermissions.ifPresent(p -> {
            if (!p.matches("^[0-7]{3,4}$")) {
                throw new IllegalArgumentException(
                        "floci.storage.efs root-permissions must be 3-4 octal digits (e.g. \"0777\","
                                + " or \"2775\" for setgid): " + p);
            }
        });
        // computeIfAbsent runs the one-off init under a per-volume lock, so a concurrent launch for
        // the same volume waits for it to finish rather than mounting a still root:root 0755 root.
        // Returning null on failure leaves the volume unmemoised, so the next launch retries.
        initializedSharedVolumes.computeIfAbsent(volumeName, k -> {
            try {
                initSharedVolumeRoot(volumeName, ownerUid, ownerGid, rootPermissions, initImage);
                return Boolean.TRUE;
            } catch (RuntimeException e) {
                LOG.warnv("Failed to initialise shared volume {0} ownership: {1}", volumeName, e.getMessage());
                return null;
            }
        });
    }

    private void initSharedVolumeRoot(String volumeName, OptionalLong ownerUid, OptionalLong ownerGid,
                                      Optional<String> rootPermissions, String initImage) {
        String mount = "/floci-shared-volume";
        StringBuilder script = new StringBuilder();
        // ownerUid and ownerGid are validated to be present together by the caller, so the chown
        // always has both operands (no trailing colon). setgid is expressed via a 4-digit octal
        // rootPermissions (e.g. "2775"), matching CreationInfo.Permissions.
        if (ownerUid.isPresent() && ownerGid.isPresent()) {
            script.append("chown ").append(ownerUid.getAsLong()).append(':').append(ownerGid.getAsLong())
                    .append(' ').append(mount).append(" && ");
        }
        rootPermissions.ifPresent(p -> script.append("chmod ").append(p).append(' ').append(mount).append(" && "));
        script.append("true");

        String image = (initImage != null && !initImage.isBlank()) ? initImage : "busybox:stable";
        imageCacheService.ensureImageExists(image);

        HostConfig hostConfig = HostConfig.newHostConfig().withMounts(List.of(
                new Mount().withType(MountType.VOLUME).withSource(volumeName).withTarget(mount)));
        CreateContainerResponse created = dockerClient.createContainerCmd(image)
                .withHostConfig(hostConfig)
                .withCmd("sh", "-c", script.toString())
                .withLabels(ContainerStorageHelper.defaultLabels(config))
                .exec();
        String helperId = created.getId();
        try {
            dockerClient.startContainerCmd(helperId).exec();
            Integer status = dockerClient.waitContainerCmd(helperId)
                    .exec(new WaitContainerResultCallback())
                    .awaitStatusCode(60, TimeUnit.SECONDS);
            if (status == null || status != 0) {
                // Throw so the caller leaves the volume unmemoised and retries on the next launch,
                // rather than leaving it root:root 0755 with no further attempt.
                throw new IllegalStateException("shared-volume init for " + volumeName
                        + " exited with status " + status + " (cmd: " + script + ")");
            }
            LOG.infov("Initialised shared volume {0} root (cmd: {1})", volumeName, script);
        } finally {
            try {
                dockerClient.removeContainerCmd(helperId).withForce(true).exec();
            } catch (Exception ignore) {
                // best-effort cleanup of the one-off helper
            }
        }
    }

    /**
     * Removes a named Docker volume, ignoring errors if it does not exist or is still in use.
     */
    public void removeVolume(String volumeName) {
        try {
            dockerClient.removeVolumeCmd(volumeName).exec();
            initializedSharedVolumes.remove(volumeName);
            LOG.debugv("Removed volume {0}", volumeName);
        } catch (NotFoundException e) {
            initializedSharedVolumes.remove(volumeName);
            // Already gone — nothing to do
        } catch (Exception e) {
            LOG.warnv("Error removing volume {0}: {1}", volumeName, e.getMessage());
        }
    }

    /**
     * Removes a named Docker volume. Unlike {@link #removeVolume}, only a volume that is already
     * gone is tolerated: any other failure (the volume is still in use, the daemon errors)
     * propagates, for callers that must report whether the removal really happened.
     */
    public void deleteVolume(String volumeName) {
        try {
            dockerClient.removeVolumeCmd(volumeName).exec();
            initializedSharedVolumes.remove(volumeName);
            LOG.debugv("Removed volume {0}", volumeName);
        } catch (NotFoundException e) {
            initializedSharedVolumes.remove(volumeName);
            LOG.debugv("Volume {0} is already gone", volumeName);
        }
    }

    /**
     * Finds an existing container by name.
     *
     * @param name the container name to search for
     * @return the container if found
     */
    public Optional<Container> findByName(String name) {
        try {
            List<Container> containers = dockerClient.listContainersCmd()
                    .withShowAll(true)
                    .exec();

            for (Container c : containers) {
                String[] names = c.getNames();
                if (names == null) {
                    continue;
                }
                for (String n : names) {
                    // Docker prefixes names with /
                    if (n.equals("/" + name) || n.equals(name)) {
                        return Optional.of(c);
                    }
                }
            }
        } catch (Exception e) {
            LOG.debugv("Error searching for container {0}: {1}", name, e.getMessage());
        }
        return Optional.empty();
    }

    /**
     * Adopts an existing container, starting it if stopped.
     * Useful for services like ECR that reuse containers across restarts.
     *
     * @param containerId the container ID to adopt
     * @param ports the container ports to resolve endpoints for
     * @return information about the adopted container
     */
    public ContainerInfo adopt(String containerId, List<Integer> ports) {
        LOG.infov("Adopting existing container {0}", containerId);

        InspectContainerResponse inspect = dockerClient.inspectContainerCmd(containerId).exec();
        boolean running = Boolean.TRUE.equals(inspect.getState().getRunning());

        if (!running) {
            dockerClient.startContainerCmd(containerId).exec();
            LOG.infov("Started adopted container {0}", containerId);
            inspect = dockerClient.inspectContainerCmd(containerId).exec();
        }

        Map<Integer, EndpointInfo> endpoints = new HashMap<>();
        Map<Integer, Integer> publishedHostPorts = new HashMap<>();
        for (int port : ports) {
            endpoints.put(port, resolveEndpoint(inspect, port));
            OptionalInt published = readPublishedHostPort(inspect, port);
            if (published.isPresent()) {
                publishedHostPorts.put(port, published.getAsInt());
            }
        }

        return new ContainerInfo(containerId, endpoints, publishedHostPorts);
    }

    /**
     * Reads the host port a container's internal port is published on, independent of
     * whether Floci itself runs inside a container. Unlike {@link #resolveEndpoint} —
     * which switches to container-IP + internal port in container mode — this always
     * reads the port binding, for URIs consumed by the host-side Docker daemon.
     */
    private static OptionalInt readPublishedHostPort(InspectContainerResponse inspect, int containerPort) {
        Ports ports = inspect.getNetworkSettings().getPorts();
        if (ports != null) {
            Ports.Binding[] binding = ports.getBindings().get(ExposedPort.tcp(containerPort));
            if (binding != null && binding.length > 0) {
                try {
                    return OptionalInt.of(Integer.parseInt(binding[0].getHostPortSpec()));
                } catch (NumberFormatException ignored) {
                    // Non-numeric host port spec: report no host port.
                }
            }
        }
        return OptionalInt.empty();
    }

    /**
     * Removes a container by name if it exists. Useful for cleaning up stale containers
     * from previous runs before creating a new one. The anonymous volumes the image declares
     * (k3s has several) go with it, since no other container can ever mount them; named
     * volumes are never touched, which is where sidecars keep the data they need to keep.
     *
     * @param name the container name to remove
     */
    public void removeIfExists(String name) {
        try {
            dockerClient.removeContainerCmd(name).withForce(true).withRemoveVolumes(true).exec();
            LOG.infov("Removed stale container {0}", name);
        } catch (NotFoundException e) {
            // Not found - normal case
        } catch (Exception e) {
            LOG.debugv("Could not remove container {0}: {1}", name, e.getMessage());
        }
    }

    /**
     * Force-removes a container and its anonymous volumes. Unlike {@link #removeIfExists}, only a
     * container that is already gone is tolerated: any other failure propagates.
     */
    public void forceRemove(String name) {
        try {
            dockerClient.removeContainerCmd(name).withForce(true).withRemoveVolumes(true).exec();
            LOG.debugv("Removed container {0}", name);
        } catch (NotFoundException e) {
            LOG.debugv("Container {0} is already gone", name);
        }
    }

    /**
     * Returns whether the container is currently running. A missing container is treated as
     * not-running; any other Docker error (e.g. an inspect timeout under daemon overload) is also
     * treated as not-running, so a hung/dead container is not reused from the warm pool — a false
     * negative merely triggers a clean cold-start, which is far cheaper than blocking until the
     * function timeout.
     *
     * @param containerId the container ID to inspect
     * @return true only if the container exists and is reported as running; false on any error
     */
    public boolean isContainerRunning(String containerId) {
        try {
            InspectContainerResponse inspect = dockerClient.inspectContainerCmd(containerId).exec();
            return Boolean.TRUE.equals(inspect.getState().getRunning());
        } catch (NotFoundException e) {
            return false;
        } catch (Exception e) {
            // Treat an inspect failure/timeout as NOT running. Under Docker-daemon overload,
            // returning true here caused the warm pool to "reuse" dead/hung containers, so the
            // invocation blocked until the function timeout (~20-30s) every time. A false
            // negative merely triggers a clean cold-start, which is far cheaper than a hang.
            LOG.warnv("Liveness check failed for container {0}; treating as not running: {1}",
                    containerId, e.getMessage());
            return false;
        }
    }

    /** Inspects a container, or returns empty when it does not exist. */
    public Optional<InspectContainerResponse> inspect(String containerId) {
        try {
            return Optional.of(dockerClient.inspectContainerCmd(containerId).exec());
        } catch (NotFoundException e) {
            return Optional.empty();
        }
    }

    /**
     * The {@code USER} of a local image's config, blank when the image sets none (it then runs as
     * root).
     *
     * @throws NotFoundException when the image has not been pulled
     */
    public String imageUser(String image) {
        InspectImageResponse inspect = dockerClient.inspectImageCmd(image).exec();
        ContainerConfig imageConfig = inspect.getConfig();
        return imageConfig == null || imageConfig.getUser() == null ? "" : imageConfig.getUser();
    }

    /**
     * Stops a running container, killing it after {@code timeoutSeconds}. The container is not
     * removed.
     *
     * @throws NotFoundException when the container does not exist
     */
    public void stop(String containerId, int timeoutSeconds) {
        dockerClient.stopContainerCmd(containerId).withTimeout(timeoutSeconds).exec();
    }

    /**
     * Starts an existing, stopped container.
     *
     * @throws NotFoundException when the container does not exist
     */
    public void start(String containerId) {
        dockerClient.startContainerCmd(containerId).exec();
    }

    /**
     * Restarts a container, killing it after {@code timeoutSeconds} if it does not stop.
     *
     * @throws NotFoundException when the container does not exist
     */
    public void restart(String containerId, int timeoutSeconds) {
        dockerClient.restartContainerCmd(containerId).withTimeout(timeoutSeconds).exec();
    }

    /**
     * Freezes every process of a running container, so its files stop changing until {@link #unpause}.
     *
     * @throws NotFoundException when the container does not exist
     */
    public void pause(String containerId) {
        dockerClient.pauseContainerCmd(containerId).exec();
    }

    /**
     * Lets a paused container run again.
     *
     * @throws NotFoundException when the container does not exist
     */
    public void unpause(String containerId) {
        dockerClient.unpauseContainerCmd(containerId).exec();
    }

    /**
     * A container's stdout and stderr, interleaved as Docker kept them, truncated at about
     * {@code limitBytes}. Empty when the container does not exist; whatever arrived so far when
     * {@code timeout} passes or the thread is interrupted.
     */
    public String logs(String containerId, int limitBytes, Duration timeout) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            dockerClient.logContainerCmd(containerId)
                    .withStdOut(true)
                    .withStdErr(true)
                    .exec(new ResultCallback.Adapter<Frame>() {
                        @Override
                        public void onNext(Frame frame) {
                            if (out.size() < limitBytes) {
                                out.writeBytes(frame.getPayload());
                            }
                        }
                    })
                    .awaitCompletion(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (NotFoundException e) {
            return "";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    /**
     * Passes each line of a container's stdout and stderr since the second of {@code since} to {@code line}, on a
     * thread of the Docker client. Nothing is kept, so the size of the log does not matter.
     *
     * @return whether the whole log was read before {@code timeout}
     */
    public boolean readLogLines(String containerId, Instant since, Duration timeout, Consumer<String> line) {
        try (LogLines lines = new LogLines(line)) {
            dockerClient.logContainerCmd(containerId)
                    .withStdOut(true)
                    .withStdErr(true)
                    .withSince((int) since.getEpochSecond())
                    .exec(lines);
            return lines.awaitCompletion(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (NotFoundException e) {
            return true;
        } catch (IOException e) {
            LOG.debugv("Could not close the log of container {0}: {1}", containerId, e.getMessage());
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** Joins the frames of each stream into lines: Docker splits a long line over several frames. */
    private static final class LogLines extends ResultCallback.Adapter<Frame> {

        private final Map<StreamType, ByteArrayOutputStream> unfinished = new EnumMap<>(StreamType.class);
        private final Consumer<String> line;

        private LogLines(Consumer<String> line) {
            this.line = line;
        }

        @Override
        public void onNext(Frame frame) {
            ByteArrayOutputStream current =
                    unfinished.computeIfAbsent(frame.getStreamType(), stream -> new ByteArrayOutputStream());
            for (byte b : frame.getPayload()) {
                if (b == '\n') {
                    line.accept(current.toString(StandardCharsets.UTF_8));
                    current.reset();
                } else {
                    current.write(b);
                }
            }
        }

        @Override
        public void onComplete() {
            unfinished.values().stream()
                    .filter(rest -> rest.size() > 0)
                    .forEach(rest -> line.accept(rest.toString(StandardCharsets.UTF_8)));
            super.onComplete();
        }
    }

    /** The {@code KEY=value} environment an existing container was created with. */
    public List<String> containerEnv(String containerId) {
        InspectContainerResponse inspect = dockerClient.inspectContainerCmd(containerId).exec();
        String[] env = inspect.getConfig() != null ? inspect.getConfig().getEnv() : null;
        return env != null ? List.of(env) : List.of();
    }

    /** The labels an existing container was created with. */
    public Map<String, String> containerLabels(String containerId) {
        InspectContainerResponse inspect = dockerClient.inspectContainerCmd(containerId).exec();
        Map<String, String> labels = inspect.getConfig() != null ? inspect.getConfig().getLabels() : null;
        return labels != null ? Map.copyOf(labels) : Map.of();
    }

    /**
     * Resolves the endpoint (host and port) to connect to a specific container port.
     *
     * @param containerId the container ID
     * @param containerPort the container port to resolve
     * @return the endpoint information
     */
    public EndpointInfo resolveEndpoint(String containerId, int containerPort) {
        InspectContainerResponse inspect = dockerClient.inspectContainerCmd(containerId).exec();
        return resolveEndpoint(inspect, containerPort);
    }

    /**
     * Like {@link #resolveEndpoint(String, int)}, but in container mode takes the container's IP on
     * {@code preferredNetwork} when it is attached there. A sidecar can sit on Docker's default
     * {@code bridge} as well as floci-oci's own network, and only the latter is reachable.
     */
    public EndpointInfo resolveEndpoint(String containerId, int containerPort, String preferredNetwork) {
        InspectContainerResponse inspect = dockerClient.inspectContainerCmd(containerId).exec();
        return resolveEndpoint(inspect, containerPort, preferredNetwork);
    }

    /**
     * The address a client uses for a sidecar port that is published on the host, following
     * {@code floci-oci.docker.endpoint-mode}. On the host, and always in {@code published} mode,
     * that is the Docker daemon's host and {@code hostPort}. In a container in {@code auto}
     * mode it is the sidecar's own name and {@code containerPort}, which other containers on
     * the shared network resolve.
     */
    public EndpointInfo clientEndpoint(String containerName, int containerPort, int hostPort) {
        boolean published = config.docker().endpointMode() == EmulatorConfig.DockerEndpointMode.PUBLISHED;
        if (published || !containerDetector.isRunningInContainer()) {
            return new EndpointInfo(daemonHost(), hostPort);
        }
        return new EndpointInfo(containerName, containerPort);
    }

    /**
     * The host published sidecar ports are reached at: the host of a {@code tcp://} Docker
     * daemon, or {@code localhost} for a local socket.
     */
    public String daemonHost() {
        return daemonHostname(DockerClientProducer.resolveEffectiveDockerHost(
                config.docker().dockerHost(), System.getenv("DOCKER_HOST")));
    }

    static String daemonHostname(String dockerHost) {
        if (dockerHost != null && !dockerHost.isBlank()) {
            try {
                URI uri = URI.create(dockerHost);
                String scheme = uri.getScheme();
                String host = uri.getHost();
                if (scheme != null && host != null && !host.isBlank()
                        && (scheme.equalsIgnoreCase("tcp") || scheme.equalsIgnoreCase("http")
                            || scheme.equalsIgnoreCase("https"))) {
                    return host;
                }
            } catch (IllegalArgumentException e) {
                LOG.debugv("Could not parse Docker host {0}: {1}", dockerHost, e.getMessage());
            }
        }
        return "localhost";
    }

    /**
     * Runs a command inside a running container and returns its exit code and output. Used to
     * drive in-container CLIs (for example {@code psql}) without opening a network connection
     * from the emulator to the sidecar. Gives up after {@code timeout} (rounded up to whole
     * seconds when positive, matching {@link ContainerExec}'s second resolution) with exit code -1,
     * and keeps exit code -1 if the calling thread is interrupted while waiting.
     */
    public ExecResult exec(String containerId, List<String> env, List<String> command, Duration timeout) {
        try {
            ContainerExec.Result result = ContainerExec.run(dockerClient, containerId,
                    command.toArray(new String[0]), env != null ? env : List.of(), timeoutSeconds(timeout));
            return new ExecResult((int) result.exitCode(), result.stdout(), result.stderr());
        } catch (IllegalStateException e) {
            if (e.getCause() instanceof InterruptedException) {
                return new ExecResult(-1, "", "interrupted while waiting for the command");
            }
            throw e;
        }
    }

    static int timeoutSeconds(Duration timeout) {
        if (timeout.compareTo(Duration.ZERO) <= 0) {
            return 0;
        }
        long seconds = timeout.getSeconds();
        if (timeout.getNano() > 0 && seconds < Integer.MAX_VALUE) {
            seconds++;
        }
        return (int) Math.min(Integer.MAX_VALUE, seconds);
    }

    /** The outcome of {@link #exec}: {@code exitCode} is -1 when the command did not finish. */
    public record ExecResult(int exitCode, String stdout, String stderr) {

        public boolean succeeded() {
            return exitCode == 0;
        }
    }

    /**
     * Saves {@code path} of a container as a tar archive at {@code archive}, which appears only
     * once it is complete.
     *
     * @throws IllegalStateException when the file cannot be read or saved
     */
    public void copyFromContainer(String containerId, String path, Path archive) {
        Path partial = archive.resolveSibling(archive.getFileName() + ".partial");
        try (InputStream tar = dockerClient.copyArchiveFromContainerCmd(containerId, path).exec()) {
            Files.createDirectories(archive.getParent());
            Files.copy(tar, partial, StandardCopyOption.REPLACE_EXISTING);
            Files.move(partial, archive, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new IllegalStateException("Could not copy " + path + " out of " + containerId + ": "
                    + e.getMessage(), e);
        }
    }

    /**
     * Unpacks the tar archive at {@code archive} into {@code directory} of a container, retrying
     * transient Docker transport failures by reopening {@code archive} on each attempt.
     */
    public void copyToContainer(String containerId, Path archive, String directory) {
        copyToContainer(containerId, archive, directory,
                RetryingTarCopier.DEFAULT_MAX_ATTEMPTS, RetryingTarCopier.DEFAULT_BACKOFF_MS);
    }

    void copyToContainer(String containerId, Path archive, String directory, int maxAttempts, long backoffMillis) {
        RetryingTarCopier.copyStreamed(dockerClient, containerId, directory, archive.toString(), out -> {
            try (InputStream tar = Files.newInputStream(archive)) {
                tar.transferTo(out);
            }
        }, maxAttempts, backoffMillis);
    }

    /**
     * Returns the underlying DockerClient for operations not covered by this manager.
     * Prefer using manager methods when available.
     */
    /**
     * Changes the memory limit (with swap at twice the memory, Docker's default for a container
     * created with only a memory limit) and the CPU limit of an existing container, running or not.
     * A null value leaves that limit as it is.
     *
     * @throws NotFoundException when the container does not exist
     */
    public void updateResources(String containerId, Long memoryBytes, Long nanoCpus) {
        UpdateContainerCmd update = dockerClient.updateContainerCmd(containerId);
        if (memoryBytes != null) {
            update.withMemory(memoryBytes).withMemorySwap(memoryBytes * 2);
        }
        if (nanoCpus != null) {
            update.withNanoCPUs(nanoCpus);
        }
        update.exec();
    }

    public DockerClient getDockerClient() {
        return dockerClient;
    }

    /**
     * Commits the filesystem of {@code containerId} (running or stopped) to the local image
     * {@code repository:tag}, replacing whatever that tag pointed at before. Returns the image id.
     */
    public String commit(String containerId, String repository, String tag) {
        String imageId = dockerClient.commitCmd(containerId)
                .withRepository(repository)
                .withTag(tag)
                .withLabels(ContainerStorageHelper.defaultLabels(config))
                .exec();
        LOG.debugv("Committed container {0} to {1}:{2}", containerId, repository, tag);
        return imageId;
    }

    /** Tags the local image {@code image} as {@code repository:tag}, moving that tag if it exists. */
    public void tag(String image, String repository, String tag) {
        dockerClient.tagImageCmd(image, repository, tag).withForce().exec();
        LOG.debugv("Tagged {0} as {1}:{2}", image, repository, tag);
    }

    /**
     * Whether the daemon has the image {@code image} locally. Only a definite not-found is absent: any
     * other inspection failure propagates, so a caller choosing between a committed image and a clean
     * one never mistakes a daemon error for a missing image.
     */
    public boolean imageExists(String image) {
        try {
            dockerClient.inspectImageCmd(image).exec();
            return true;
        } catch (NotFoundException e) {
            return false;
        }
    }

    /** Removes the local image {@code image}; one that is already gone is fine. */
    public void removeImage(String image) {
        try {
            dockerClient.removeImageCmd(image).withForce(true).exec();
            LOG.debugv("Removed image {0}", image);
        } catch (NotFoundException e) {
            LOG.debugv("Image {0} is already gone", image);
        }
    }

    /**
     * Returns {@code true} if the container runtime (Docker, Moby, or Podman) has a volume
     * with the given name. The volume does not need to be attached to the current container.
     * <p>
     * This method uses the Docker Engine API ({@code /volumes/{name}}) which is supported
     * by Docker, Moby, and Podman runtimes on all operating systems.
     *
     * @param name the volume name to look up
     * @return {@code true} if the volume exists, {@code false} otherwise
     */
    public boolean volumeExists(String name) {
        if (name == null || name.isBlank()) {
            return false;
        }
        // Is a Unix absolute or relative path (e.g. "/var/lib/data", "./data", "../data")
        if (name.startsWith("/") || name.startsWith(".")) {
            return false;
        }
        // Is a Windows absolute path (e.g. "C:\Users\data", "D:/sources/data")
        if (name.length() >= 3 && Character.isLetter(name.charAt(0))
                && name.charAt(1) == ':' && (name.charAt(2) == '\\' || name.charAt(2) == '/')) {
            return false;
        }
        try {
            dockerClient.inspectVolumeCmd(name).exec();
            LOG.debugv("Volume ''{0}'' exists in the container runtime", name);
            return true;
        } catch (NotFoundException e) {
            LOG.debugv("Volume ''{0}'' not found in the container runtime", name);
            return false;
        } catch (DockerException e) {
            LOG.warnv("Failed to inspect volume ''{0}'': {1}", name, e.getMessage());
            return false;
        }
    }

    /**
     * Whether the runtime confirms no volume named {@code name} exists. Unlike {@link #volumeExists},
     * which reads a failed inspection as absent, this is true only on a definite not-found, so a
     * caller deciding whether a volume is safe to delete never deletes one it could not inspect.
     */
    public boolean volumeConfirmedAbsent(String name) {
        try {
            dockerClient.inspectVolumeCmd(name).exec();
            return false;
        } catch (NotFoundException e) {
            return true;
        } catch (DockerException e) {
            LOG.warnv("Failed to inspect volume ''{0}'', treating it as present: {1}", name, e.getMessage());
            return false;
        }
    }

    private HostConfig buildHostConfig(ContainerSpec spec) {
        HostConfig hostConfig = HostConfig.newHostConfig();

        // Privileged mode (required for e.g. k3s containers)
        if (spec.privileged()) {
            hostConfig.withPrivileged(true);
        }

        if (spec.cgroupnsMode() != null && !spec.cgroupnsMode().isBlank()) {
            hostConfig.withCgroupnsMode(spec.cgroupnsMode());
        }

        // Supplementary groups (Docker --group-add), e.g. to give a process access to a
        // group-shared volume without changing its primary uid/gid.
        if (spec.groupAdd() != null && !spec.groupAdd().isEmpty()) {
            hostConfig.withGroupAdd(spec.groupAdd());
        }

        // Capabilities and devices (Docker --cap-add, --device): what a sidecar needs short of
        // privileged mode, e.g. SYS_ADMIN and /dev/fuse for FUSE mounts.
        if (spec.capAdd() != null && !spec.capAdd().isEmpty()) {
            hostConfig.withCapAdd(spec.capAdd().stream().map(Capability::valueOf).toArray(Capability[]::new));
        }
        if (spec.capDrop() != null && !spec.capDrop().isEmpty()) {
            hostConfig.withCapDrop(spec.capDrop().stream().map(Capability::valueOf).toArray(Capability[]::new));
        }
        if (spec.readonlyRootfs()) {
            hostConfig.withReadonlyRootfs(true);
        }
        if (spec.devices() != null && !spec.devices().isEmpty()) {
            hostConfig.withDevices(spec.devices().stream().map(path -> new Device("rwm", path, path)).toList());
        }

        // Memory limit
        if (spec.nanoCpus() != null && spec.nanoCpus() > 0) {
            hostConfig.withNanoCPUs(spec.nanoCpus());
        }
        if (spec.hasMemoryLimit()) {
            hostConfig.withMemory(spec.memoryBytes());
        }

        // Port bindings — services decide whether to request them based on their
        // own in-container-vs-native logic. When Floci runs inside Docker, most
        // backends are reached via the docker network IP, so services omit the
        // binding. ECR's sibling registry is the exception: it always publishes
        // its port because host-side docker clients (and CDK in compat tests)
        // connect via localhost:<hostPort>.
        if (spec.hasPortBindings()) {
            Ports ports = new Ports();
            for (Map.Entry<Integer, Integer> entry : spec.portBindings().entrySet()) {
                int containerPort = entry.getKey();
                int hostPort = entry.getValue();

                // 0 means any port. Docker picks one when it binds, atomically and on its own host;
                // a probe from here would say nothing about the host and reserve nothing.
                // resolveEndpoint reads the bound port back after the start.
                boolean loopback = spec.loopbackPorts() != null && spec.loopbackPorts().contains(containerPort);
                Ports.Binding binding;
                if (loopback) {
                    binding = hostPort == 0 ? Ports.Binding.bindIp(LOOPBACK)
                            : Ports.Binding.bindIpAndPort(LOOPBACK, hostPort);
                } else {
                    binding = hostPort == 0 ? Ports.Binding.empty() : Ports.Binding.bindPort(hostPort);
                }
                ports.bind(ExposedPort.tcp(containerPort), binding);
                LOG.debugv("Port binding: {0} -> {1}", String.valueOf(containerPort),
                        hostPort == 0 ? "any" : String.valueOf(hostPort));
            }
            hostConfig.withPortBindings(ports);
        }

        // Network mode: only set during creation when there are no host port bindings.
        // withNetworkMode() + port bindings suppresses port publishing on macOS Docker Desktop,
        // so containers with port bindings (e.g. ECR registry) connect to the network
        // after start via connectToNetworkCmd() instead.
        if (spec.networkMode() != null && !spec.networkMode().isBlank() && !spec.hasPortBindings()) {
            hostConfig.withNetworkMode(spec.networkMode());
        }

        // Mounts (named volumes, bind mounts)
        if (spec.mounts() != null && !spec.mounts().isEmpty()) {
            hostConfig.withMounts(spec.mounts());
        }

        // Legacy binds
        if (spec.binds() != null && !spec.binds().isEmpty()) {
            hostConfig.withBinds(spec.binds().toArray(new Bind[0]));
        }

        // Extra hosts (e.g., host.docker.internal on Linux)
        if (spec.extraHosts() != null && !spec.extraHosts().isEmpty()) {
            hostConfig.withExtraHosts(spec.extraHosts().toArray(new String[0]));
        }

        // Log configuration (log rotation)
        if (spec.hasLogConfig()) {
            hostConfig.withLogConfig(spec.logConfig());
        }

        // DNS servers — used to inject Floci's embedded DNS so spawned containers
        // can resolve *.localhost.floci.io to Floci's Docker network IP.
        if (spec.dnsServers() != null && !spec.dnsServers().isEmpty()) {
            hostConfig.withDns(spec.dnsServers().toArray(new String[0]));
        }
        if (spec.dnsSearch() != null && !spec.dnsSearch().isEmpty()) {
            hostConfig.withDnsSearch(spec.dnsSearch().toArray(new String[0]));
        }
        if (spec.dnsOptions() != null && !spec.dnsOptions().isEmpty()) {
            hostConfig.withDnsOptions(spec.dnsOptions());
        }

        return hostConfig;
    }

    private Map<Integer, EndpointInfo> resolveEndpoints(String containerId, ContainerSpec spec) {
        if (spec.exposedPorts() == null || spec.exposedPorts().isEmpty()) {
            return Map.of();
        }

        InspectContainerResponse inspect = dockerClient.inspectContainerCmd(containerId).exec();
        Map<Integer, EndpointInfo> endpoints = new HashMap<>();

        for (int containerPort : spec.exposedPorts()) {
            endpoints.put(containerPort, resolveEndpoint(inspect, containerPort, spec.networkMode()));
        }

        return endpoints;
    }

    private EndpointInfo resolveEndpoint(InspectContainerResponse inspect, int containerPort) {
        return resolveEndpoint(inspect, containerPort, null);
    }

    private EndpointInfo resolveEndpoint(InspectContainerResponse inspect, int containerPort, String preferredNetwork) {
        if (!containerDetector.isRunningInContainer()) {
            // Native mode: use localhost and the bound host port
            Map<ExposedPort, Ports.Binding[]> bindings = inspect.getNetworkSettings().getPorts().getBindings();
            Ports.Binding[] binding = bindings.get(ExposedPort.tcp(containerPort));

            if (binding != null && binding.length > 0) {
                int hostPort = Integer.parseInt(binding[0].getHostPortSpec());
                return new EndpointInfo("localhost", hostPort);
            }
            // Fallback to container port
            return new EndpointInfo("localhost", containerPort);
        } else {
            // Container mode: use container IP on the docker network.
            // Prefer the configured network's IP — the container may be on multiple
            // networks (bridge + the configured network) when connectToNetworkCmd()
            // is used instead of withNetworkMode() during creation.
            String containerIp = resolveContainerIp(inspect, preferredNetwork);
            return new EndpointInfo(containerIp, containerPort);
        }
    }

    private String resolveContainerIp(InspectContainerResponse inspect, String preferredNetwork) {
        Map<String, ContainerNetwork> networks = inspect.getNetworkSettings().getNetworks();
        if (networks != null) {
            // Prefer the configured network so that when the container is on both
            // bridge (default) and the service network, we return the right IP.
            if (preferredNetwork != null && networks.containsKey(preferredNetwork)) {
                String ip = addressOn(networks.get(preferredNetwork));
                if (ip != null) {
                    return ip;
                }
            }
            // Fall back to any network
            for (Map.Entry<String, ContainerNetwork> entry : networks.entrySet()) {
                String ip = addressOn(entry.getValue());
                if (ip != null) {
                    return ip;
                }
            }
        }
        // Fallback to the global IP
        return inspect.getNetworkSettings().getIpAddress();
    }

    /** The container's IPv4 address on a network, or its global IPv6 one on an IPv6-only network. */
    private static String addressOn(ContainerNetwork network) {
        String ipv4 = network.getIpAddress();
        if (ipv4 != null && !ipv4.isBlank()) {
            return ipv4;
        }
        String ipv6 = network.getGlobalIPv6Address();
        return ipv6 != null && !ipv6.isBlank() ? ipv6 : null;
    }

    /**
     * Information about a created or adopted container.
     *
     * @param containerId the Docker container ID
     * @param endpoints map of container port to resolved endpoint (host:port for connection)
     * @param publishedHostPorts map of container port to the host port it is published on;
     *                           a port without a binding is absent
     */
    public record ContainerInfo(
            String containerId,
            Map<Integer, EndpointInfo> endpoints,
            Map<Integer, Integer> publishedHostPorts
    ) {
        public ContainerInfo(String containerId, Map<Integer, EndpointInfo> endpoints) {
            this(containerId, endpoints, Map.of());
        }

        /**
         * Gets the endpoint for a specific container port.
         */
        public EndpointInfo getEndpoint(int containerPort) {
            return endpoints.get(containerPort);
        }

        /**
         * Gets the host port a container port is published on, regardless of whether
         * Floci itself runs inside a container. Empty when the port has no binding.
         */
        public OptionalInt publishedHostPort(int containerPort) {
            Integer published = publishedHostPorts.get(containerPort);
            return published != null ? OptionalInt.of(published) : OptionalInt.empty();
        }
    }

    /**
     * Network endpoint information for connecting to a container.
     *
     * @param host the host to connect to (localhost in native mode, container IP in Docker mode)
     * @param port the port to connect to
     */
    public record EndpointInfo(String host, int port) {
        @Override
        public String toString() {
            return host + ":" + port;
        }
    }
}
