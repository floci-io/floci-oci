package io.floci.oci.services.compute;

import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.exception.NotModifiedException;
import com.github.dockerjava.api.model.ContainerNetwork;
import io.floci.core.docker.RetryingTarCopier;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.docker.ContainerBuilder;
import io.floci.oci.core.common.docker.ContainerLifecycleManager;
import io.floci.oci.core.common.docker.ContainerLifecycleManager.ExecResult;
import io.floci.oci.core.common.docker.ContainerReachableEndpoint;
import io.floci.oci.core.common.docker.ContainerSpec;
import io.floci.oci.core.common.docker.ContainerStorageHelper;
import io.floci.oci.core.common.docker.ImageCacheService;
import io.floci.oci.core.common.docker.PortAllocator;
import io.floci.oci.services.compute.model.StoredInstance;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Runs a Compute instance as one long-lived container on the shared Docker network: the image of
 * its platform image family, {@code tail -f /dev/null} as PID 1, CPU and memory limits from its
 * shape config, and port 22 published on a host port from {@code ssh-base-port}..{@code ssh-max-port}.
 * Once it runs, {@link #provision} installs and starts sshd, creates the image's default user with
 * passwordless sudo and the instance's {@code ssh_authorized_keys}, and, with {@code metadata-proxy},
 * puts 169.254.169.254 on the loopback interface with a socat relay to floci-oci's metadata
 * endpoint (the container gets {@code NET_ADMIN} for that, never privileged mode). Flag-free
 * mechanics only: the service decides when any of this runs.
 */
@ApplicationScoped
public class ComputeInstanceManager {

    private static final Logger LOG = Logger.getLogger(ComputeInstanceManager.class);
    private static final String SERVICE = "compute";
    private static final int SSH_PORT = 22;
    private static final int STOP_TIMEOUT_SECONDS = 10;
    private static final long BYTES_PER_GB = 1024L * 1024L * 1024L;
    static final String METADATA_ADDRESS = "169.254.169.254";
    static final String USER_DATA_PATH = "/var/lib/floci/user-data";
    static final String USER_DATA_LOG = "/var/log/cloud-init-output.log";
    static final int USER_DATA_KILL_AFTER_SECONDS = 5;
    static final int INSTALL_TIMEOUT_SECONDS = 300;
    /** Long enough for a package transaction that has already begun to finish. */
    static final int INSTALL_KILL_AFTER_SECONDS = 30;
    /**
     * What {@code ip addr add} on the loopback interface needs; socat binds port 80 with Docker's
     * default {@code NET_BIND_SERVICE}.
     */
    static final String METADATA_RELAY_CAPABILITY = "NET_ADMIN";
    private static final String BOOT_IMAGE_TAG = "latest";
    /** Longer than {@link VolumeBackupCopier} takes for a copy at most. */
    private static final Duration FREEZE_LIMIT = Duration.ofMinutes(11);
    private static final Duration FREEZE_POLL = Duration.ofMillis(200);

    /** What a started container reports: its address on the Docker network and its SSH host port. */
    record Started(String privateIp, int sshHostPort) {
    }

    /** A block volume's Docker named volume, mounted at {@code path} in the instance container. */
    record VolumeMount(String volumeId, String path, boolean readOnly) {
    }

    private final EmulatorConfig config;
    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycle;
    private final ImageCacheService images;
    private final PortAllocator portAllocator;
    private final ContainerReachableEndpoint reachableEndpoint;
    private final Map<Integer, String> portOwners = new ConcurrentHashMap<>();

    @Inject
    public ComputeInstanceManager(EmulatorConfig config, ContainerBuilder containerBuilder,
                                  ContainerLifecycleManager lifecycle, ImageCacheService images,
                                  PortAllocator portAllocator, ContainerReachableEndpoint reachableEndpoint) {
        this.config = config;
        this.containerBuilder = containerBuilder;
        this.lifecycle = lifecycle;
        this.images = images;
        this.portAllocator = portAllocator;
        this.reachableEndpoint = reachableEndpoint;
    }

    String containerName(StoredInstance instance) {
        return ContainerStorageHelper.dockerName(config, "compute-" + instance.getId());
    }

    /** The Docker named volume that backs the block volume {@code volumeId}. */
    String volumeName(String volumeId) {
        return ContainerStorageHelper.dockerName(config, "compute-volume-" + volumeId);
    }

    /**
     * The local image that holds the filesystem of boot volume {@code bootVolumeId}, committed from
     * its instance's container whenever that container is created again or terminated with its boot
     * volume preserved.
     */
    String bootImage(String bootVolumeId) {
        return ContainerStorageHelper.dockerName(config, "compute-boot-" + bootVolumeId).toLowerCase(Locale.ROOT)
                + ":" + BOOT_IMAGE_TAG;
    }

    /** The Docker image an instance of {@code image} runs. */
    String dockerImage(ComputeCatalog.Image image) {
        String template = image.family() == ComputeCatalog.Family.UBUNTU
                ? config.services().compute().ubuntuImage()
                : config.services().compute().oracleLinuxImage();
        return template.replace("{version}", image.version());
    }

    /**
     * Starts the instance's container from its boot volume's committed image when there is one, or
     * else from the platform image, pulled first, with {@code volumes} mounted. The image is pulled
     * before a port is claimed, so a slow first pull holds nothing. On failure the container is
     * removed and the port released before the exception propagates.
     */
    Started start(StoredInstance instance, ComputeCatalog.Image image, Map<String, Object> shapeConfig,
                  List<VolumeMount> volumes) {
        String bootImage = bootImage(instance.getBootVolumeId());
        String dockerImage;
        if (lifecycle.imageExists(bootImage)) {
            dockerImage = bootImage;
        } else {
            dockerImage = containerBuilder.resolveImage(dockerImage(image));
            images.ensureImageExists(dockerImage);
        }
        for (VolumeMount volume : volumes) {
            lifecycle.ensureVolume(volumeName(volume.volumeId()));
        }
        String name = containerName(instance);
        lifecycle.removeIfExists(name);
        int hostPort = claimPort(instance.getSshHostPort(), instance.getId());
        try {
            ContainerBuilder.Builder builder = containerBuilder.newContainer(dockerImage)
                    .withName(name)
                    .withDockerNetwork(Optional.empty())
                    .withEmbeddedDns()
                    .withHostDockerInternalOnLinux()
                    .withLogRotation()
                    .withLabels(ContainerStorageHelper.resourceIdentityLabels(SERVICE, instance.getId(),
                            instance.getCompartmentId(), instance.getRegion()))
                    .withEnv("OCI_METADATA_BASE_URL", metadataBaseUrl())
                    .withEnv("OCI_SDK_AUTH_CLIENT_REGION_URL", reachableEndpoint.baseUrl())
                    .withCmd(List.of("tail", "-f", "/dev/null"))
                    .withPortBinding(SSH_PORT, hostPort);
            if (config.services().compute().metadataProxy()) {
                builder.withCapAdd(METADATA_RELAY_CAPABILITY);
            }
            for (VolumeMount volume : volumes) {
                builder.withNamedVolume(volumeName(volume.volumeId()), volume.path(), volume.readOnly());
            }
            if (shapeConfig.get("memoryInGBs") instanceof Number memory) {
                builder.withMemoryBytes((long) (memory.doubleValue() * BYTES_PER_GB));
            }
            if (shapeConfig.get("vcpus") instanceof Number vcpus) {
                int cpus = Math.min(vcpus.intValue(), daemonCpus());
                if (cpus > 0) {
                    builder.withNanoCpus(cpus * 1_000_000_000L);
                }
            }
            ContainerSpec spec = builder.build();
            lifecycle.createAndStart(spec);
            String ip = containerIp(name, spec.networkMode());
            LOG.infov("Compute instance {0} runs in container {1}: SSH as {2} on host port {3}",
                    instance.getId(), name, image.defaultUser(), String.valueOf(hostPort));
            return new Started(ip, hostPort);
        } catch (RuntimeException e) {
            try {
                lifecycle.removeIfExists(name);
            } catch (RuntimeException cleanup) {
                e.addSuppressed(cleanup);
            }
            releaseOwned(hostPort, instance.getId());
            throw e;
        }
    }

    /**
     * The CPUs of the Docker daemon's host: Docker refuses a CPU limit above it, so a shape's vCPUs
     * are capped there. Zero when the daemon does not say, which leaves the container unlimited.
     */
    private int daemonCpus() {
        try {
            Integer cpus = lifecycle.getDockerClient().infoCmd().exec().getNCPU();
            return cpus != null ? cpus : 0;
        } catch (RuntimeException e) {
            LOG.debugv("Could not read the Docker host's CPU count: {0}", e.getMessage());
            return 0;
        }
    }

    /** The metadata endpoint as the container reaches it, for {@code OCI_METADATA_BASE_URL}. */
    String metadataBaseUrl() {
        return reachableEndpoint.baseUrl() + "/opc/v2";
    }

    /**
     * Installs what the guest lacks (sshd, sudo and, with the metadata proxy, iproute and socat),
     * creates {@code user} with passwordless sudo and {@code authorizedKeys}, then starts sshd and
     * the metadata relay. A failure is logged, never thrown: an instance without sshd still runs.
     */
    void provision(StoredInstance instance, String user, String authorizedKeys) {
        boolean proxy = config.services().compute().metadataProxy();
        ExecResult install = exec(instance, List.of("FLOCI_USER=" + user,
                "FLOCI_SSH_KEYS=" + (authorizedKeys != null ? authorizedKeys : ""),
                "FLOCI_IMDS=" + (proxy ? "1" : "0")), provisionScript(),
                Duration.ofSeconds(INSTALL_TIMEOUT_SECONDS + INSTALL_KILL_AFTER_SECONDS + 30L));
        if (!install.succeeded()) {
            LOG.warnv("Could not prepare compute instance {0} for SSH (exit {1}): {2}", instance.getId(),
                    String.valueOf(install.exitCode()), summary(install));
        }
        startServices(instance);
    }

    /** Starts sshd and the metadata relay again, after a start or a reset of the container. */
    void startServices(StoredInstance instance) {
        ExecResult sshd = exec(instance, List.of(), startSshdScript(), Duration.ofSeconds(30));
        if (!sshd.succeeded()) {
            LOG.warnv("Could not start sshd in compute instance {0}: {1}", instance.getId(), summary(sshd));
        }
        if (config.services().compute().metadataProxy()) {
            URI target = URI.create(reachableEndpoint.baseUrl());
            ExecResult relay = exec(instance, List.of("FLOCI_HOST=" + target.getHost(),
                    "FLOCI_PORT=" + target.getPort()), metadataRelayScript(), Duration.ofSeconds(30));
            if (!relay.succeeded()) {
                LOG.warnv("Could not start the metadata relay in compute instance {0}: {1}", instance.getId(),
                        summary(relay));
            }
        }
    }

    /**
     * Copies {@code script} into the guest at {@link #USER_DATA_PATH}, byte for byte and whatever its
     * size (an environment string would stop at the kernel's 128 KiB limit), and runs it as root,
     * its output appended to {@link #USER_DATA_LOG}. The guest's {@code timeout} enforces {@code user-data-timeout-seconds}:
     * it signals the script's whole process group with TERM, then KILL after
     * {@link #USER_DATA_KILL_AFTER_SECONDS}, so the script and its children stop (exit 124 or 137).
     * Returns the exit code, or -1 when even that did not end it in time or the calling thread was
     * interrupted because the instance stops.
     */
    int runUserData(StoredInstance instance, byte[] script) {
        int limit = config.services().compute().userDataTimeoutSeconds();
        try {
            copyUserData(instance, script);
        } catch (RuntimeException e) {
            LOG.warnv("Could not copy the user_data into compute instance {0}: {1}; it was not run",
                    instance.getId(), e.getMessage());
            return -1;
        }
        ExecResult result = exec(instance, List.of(), userDataScript(limit),
                Duration.ofSeconds(limit + USER_DATA_KILL_AFTER_SECONDS + 10L));
        if (Thread.currentThread().isInterrupted()) {
            LOG.infov("Stopped waiting for the user_data of compute instance {0}: the instance stops", instance.getId());
        } else if (!result.succeeded()) {
            LOG.warnv("The user_data of compute instance {0} exited with {1}; its output is in {2}",
                    instance.getId(), String.valueOf(result.exitCode()), USER_DATA_LOG);
        } else {
            LOG.infov("Ran the user_data of compute instance {0}", instance.getId());
        }
        return result.exitCode();
    }

    private void copyUserData(StoredInstance instance, byte[] script) {
        RetryingTarCopier.copyBytes(lifecycle.getDockerClient(), containerName(instance), "/",
                USER_DATA_PATH.substring(1), script, 0700);
    }

    /** Stops the container; one that is gone or already stopped is fine. */
    void stop(StoredInstance instance) {
        try {
            lifecycle.stop(containerName(instance), STOP_TIMEOUT_SECONDS);
        } catch (NotFoundException e) {
            LOG.debugv("Container of compute instance {0} is already gone", instance.getId());
        } catch (NotModifiedException e) {
            LOG.debugv("Container of compute instance {0} is already stopped", instance.getId());
        }
    }

    /**
     * Starts the stopped container again, then sshd and the relay, and returns its address. Empty
     * when the container is gone, so the caller can create it again. One a volume backup left paused, because
     * floci-oci was killed during the copy, runs again first.
     */
    Optional<String> resume(StoredInstance instance) {
        String name = containerName(instance);
        if (lifecycle.findByName(name).isEmpty()) {
            return Optional.empty();
        }
        if (isPaused(name)) {
            unfreeze(instance);
        }
        try {
            lifecycle.start(name);
        } catch (NotModifiedException e) {
            LOG.debugv("Container of compute instance {0} is already running", instance.getId());
        }
        reservePort(instance.getSshHostPort(), instance.getId());
        startServices(instance);
        return Optional.ofNullable(containerIp(name, null));
    }

    /**
     * Sets the memory and CPU limits of {@code shapeConfig} on the instance's existing container, in
     * place: the processes keep running. A container that is gone is fine; the next one is created
     * with them.
     */
    void resize(StoredInstance instance, Map<String, Object> shapeConfig) {
        Long memory = shapeConfig.get("memoryInGBs") instanceof Number gbs
                ? (long) (gbs.doubleValue() * BYTES_PER_GB) : null;
        Long nanoCpus = null;
        if (shapeConfig.get("vcpus") instanceof Number vcpus) {
            int cpus = Math.min(vcpus.intValue(), daemonCpus());
            if (cpus > 0) {
                nanoCpus = cpus * 1_000_000_000L;
            }
        }
        try {
            lifecycle.updateResources(containerName(instance), memory, nanoCpus);
        } catch (NotFoundException e) {
            LOG.debugv("Compute instance {0} has no container to resize", instance.getId());
        }
    }

    /** Restarts the running container (RESET, SOFTRESET), then sshd and the relay. */
    String restart(StoredInstance instance) {
        lifecycle.restart(containerName(instance), STOP_TIMEOUT_SECONDS);
        startServices(instance);
        return containerIp(containerName(instance), null);
    }

    /**
     * Commits the container's filesystem to its boot volume's image, so the next container of that
     * boot volume starts from it. A container that is gone leaves the image as it was.
     */
    void commitBootVolume(StoredInstance instance) {
        String name = containerName(instance);
        if (lifecycle.findByName(name).isEmpty()) {
            LOG.debugv("Compute instance {0} has no container to commit", instance.getId());
            return;
        }
        String image = bootImage(instance.getBootVolumeId());
        int colon = image.lastIndexOf(':');
        lifecycle.commit(name, image.substring(0, colon), image.substring(colon + 1));
    }

    /**
     * The local image that holds custom image {@code imageId}, committed from an instance's container
     * by CreateImage.
     */
    String customImage(String imageId) {
        return ContainerStorageHelper.dockerName(config, "compute-image-" + imageId).toLowerCase(Locale.ROOT)
                + ":" + BOOT_IMAGE_TAG;
    }

    /**
     * Commits the instance's filesystem to custom image {@code imageId}: its container, running or
     * stopped, or else its boot volume's committed image. The container keeps running (Docker pauses
     * it while the commit is taken).
     *
     * @throws IllegalStateException when the instance has neither
     */
    void commitImage(StoredInstance instance, String imageId) {
        String image = customImage(imageId);
        int colon = image.lastIndexOf(':');
        String name = containerName(instance);
        if (lifecycle.findByName(name).isPresent()) {
            lifecycle.commit(name, image.substring(0, colon), image.substring(colon + 1));
            return;
        }
        String bootImage = bootImage(instance.getBootVolumeId());
        if (!lifecycle.imageExists(bootImage)) {
            throw new IllegalStateException("Compute instance " + instance.getId()
                    + " has no container and no boot volume image to take the image from");
        }
        lifecycle.tag(bootImage, image.substring(0, colon), image.substring(colon + 1));
    }

    /**
     * Makes custom image {@code imageId} the starting filesystem of boot volume
     * {@code bootVolumeId}, so the instance launched from it, and every container created again for
     * it, keeps the image's files even after the custom image is deleted.
     *
     * @throws IllegalStateException when the custom image's Docker image is gone
     */
    void seedBootVolume(String bootVolumeId, String imageId) {
        String image = customImage(imageId);
        if (!lifecycle.imageExists(image)) {
            throw new IllegalStateException("The Docker image " + image + " of custom image " + imageId + " is gone");
        }
        String bootImage = bootImage(bootVolumeId);
        int colon = bootImage.lastIndexOf(':');
        lifecycle.tag(image, bootImage.substring(0, colon), bootImage.substring(colon + 1));
    }

    /** Removes the Docker image of custom image {@code imageId}, if any. */
    void removeCustomImage(String imageId) {
        lifecycle.removeImage(customImage(imageId));
    }

    /** Removes the committed image of a boot volume, if any. */
    void removeBootVolume(String bootVolumeId) {
        lifecycle.removeImage(bootImage(bootVolumeId));
    }

    /** Removes the Docker named volume of a block volume, failing when Docker still uses it. */
    void removeVolume(String volumeId) {
        lifecycle.deleteVolume(volumeName(volumeId));
    }

    /**
     * Pauses the instance's container, so that the files of its volumes stop changing, and returns whether it was
     * running: a stopped one writes nothing.
     */
    boolean freeze(StoredInstance instance) {
        String name = containerName(instance);
        boolean running = lifecycle.inspect(name)
                .map(container -> Boolean.TRUE.equals(container.getState().getRunning())).orElse(false);
        if (running) {
            lifecycle.pause(name);
        }
        return running;
    }

    /** Lets a frozen container run again. One that was stopped or removed meanwhile needs nothing. */
    void unfreeze(StoredInstance instance) {
        try {
            lifecycle.unpause(containerName(instance));
        } catch (RuntimeException e) {
            LOG.warnv("Could not unpause compute instance {0}; a RESET lets it run again: {1}", instance.getId(),
                    e.getMessage());
        }
    }

    private boolean isPaused(String name) {
        return lifecycle.inspect(name).map(InspectContainerResponse::getState)
                .map(state -> Boolean.TRUE.equals(state.getPaused())).orElse(false);
    }

    /** Removes the container and releases its SSH port. */
    void remove(StoredInstance instance) {
        lifecycle.forceRemove(containerName(instance));
        releaseOwned(instance.getSshHostPort(), instance.getId());
    }

    /** Docker starts nothing in a paused container, so a command that meets a volume backup waits for its end. */
    private ExecResult exec(StoredInstance instance, List<String> env, List<String> command, Duration timeout) {
        long deadline = System.nanoTime() + FREEZE_LIMIT.toNanos();
        while (true) {
            try {
                return lifecycle.exec(containerName(instance), env, command, timeout);
            } catch (RuntimeException e) {
                boolean paused = String.valueOf(e.getMessage()).contains("is paused");
                if (!paused || System.nanoTime() > deadline || !sleep(FREEZE_POLL)) {
                    return new ExecResult(-1, "", String.valueOf(e.getMessage()));
                }
            }
        }
    }

    private static boolean sleep(Duration time) {
        try {
            Thread.sleep(time);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * Holds {@code port} for {@code instanceId} without probing it: after a restart of floci-oci,
     * for an instance whose container is stopped or gone, so no other launch takes its port.
     */
    void reservePort(int port, String instanceId) {
        if (port > 0) {
            portAllocator.markReserved(port);
            portOwners.put(port, instanceId);
        }
    }

    /**
     * The instance's previous port when this process already holds it for the instance, or when
     * nothing else holds it; otherwise a new one.
     */
    private int claimPort(int previous, String instanceId) {
        if (previous > 0 && instanceId.equals(portOwners.get(previous))) {
            return previous;
        }
        int port = previous > 0 && portAllocator.reclaim(previous) ? previous
                : portAllocator.allocate(config.services().compute().sshBasePort(),
                config.services().compute().sshMaxPort());
        portOwners.put(port, instanceId);
        return port;
    }

    private void releaseOwned(int port, String instanceId) {
        if (port > 0 && portOwners.remove(port, instanceId)) {
            portAllocator.release(port);
        }
    }

    /** The container's address on {@code network}, or on any network it is attached to. */
    private String containerIp(String name, String network) {
        Optional<InspectContainerResponse> found = lifecycle.inspect(name);
        if (found.isEmpty() || found.get().getNetworkSettings() == null
                || found.get().getNetworkSettings().getNetworks() == null) {
            return null;
        }
        Map<String, ContainerNetwork> networks = found.get().getNetworkSettings().getNetworks();
        ContainerNetwork preferred = network != null ? networks.get(network) : null;
        if (preferred != null && preferred.getIpAddress() != null && !preferred.getIpAddress().isBlank()) {
            return preferred.getIpAddress();
        }
        return networks.values().stream()
                .map(ContainerNetwork::getIpAddress)
                .filter(ip -> ip != null && !ip.isBlank())
                .findFirst()
                .orElse(null);
    }

    private static String summary(ExecResult result) {
        String text = (result.stderr() + " " + result.stdout()).strip();
        return text.length() > 500 ? text.substring(text.length() - 500) : text;
    }

    /**
     * Installs the missing packages with the image's package manager, then creates the default
     * user. The guest's environment is cleared of library and Python paths first, as floci-aws does
     * for its EC2 guests, so dnf and apt start with their own.
     */
    static List<String> provisionScript() {
        List<String> lines = new ArrayList<>(List.of(
                "set -u",
                "unset LD_LIBRARY_PATH PYTHONPATH PYTHONHOME",
                "need=",
                "[ -x /usr/sbin/sshd ] || need=1",
                "command -v sudo >/dev/null 2>&1 || need=1",
                "command -v useradd >/dev/null 2>&1 || need=1",
                "if [ \"$FLOCI_IMDS\" = 1 ]; then",
                "  { command -v socat >/dev/null 2>&1 && command -v ip >/dev/null 2>&1; } || need=1",
                "fi",
                "if [ -n \"$need\" ]; then",
                "  if command -v timeout >/dev/null 2>&1; then",
                "    timeout -k " + INSTALL_KILL_AFTER_SECONDS + " " + INSTALL_TIMEOUT_SECONDS + " sh -c '"
                        + installScript() + "'",
                "  else",
                "    sh -c '" + installScript() + "'",
                "  fi >/tmp/floci-provision.log 2>&1",
                "fi",
                "id \"$FLOCI_USER\" >/dev/null 2>&1 || useradd -m -s /bin/bash \"$FLOCI_USER\" || exit 3",
                // A locked password ("!") makes sshd refuse even key logins when PAM is off.
                "usermod -p '*' \"$FLOCI_USER\" 2>/dev/null || true",
                "mkdir -p /etc/sudoers.d",
                "printf '%s ALL=(ALL) NOPASSWD:ALL\\n' \"$FLOCI_USER\" > /etc/sudoers.d/90-floci-users",
                "chmod 440 /etc/sudoers.d/90-floci-users",
                "home=$(getent passwd \"$FLOCI_USER\" | cut -d: -f6)"));
        lines.addAll(authorizedKeysLines());
        lines.addAll(List.of(
                "chown -R \"$FLOCI_USER\" \"$home/.ssh\"",
                "[ -x /usr/sbin/sshd ] || exit 4"));
        return List.of("sh", "-c", String.join("\n", lines));
    }

    /**
     * Installs the packages with dnf, yum or apt-get. Mirrors sometimes serve one connection at tens
     * of KB/s while a new one is fast, and by default a package manager stays on the slow one.
     * {@code minrate} makes dnf and yum drop it. A guest whose connections are all slower than that
     * could not download what an install needs (about 280 MB, mostly metadata) within the limit
     * anyway. apt-get has no such setting, so its downloads are stopped after a minute and tried
     * again, up to four times: it resumes the files it has in part. Only downloads are stopped that
     * way, never the installation, which uses only what was downloaded. Holds no single quote, because
     * {@link #provisionScript} passes it to {@code sh -c} in single quotes.
     */
    static String installScript() {
        String rpmInstall = " install -y --setopt=timeout=10 --setopt=minrate=200k"
                + " openssh-server openssh-clients sudo shadow-utils iproute socat";
        String aptInstall = " install -y --no-install-recommends"
                + " openssh-server openssh-client sudo passwd iproute2 socat ca-certificates";
        return String.join("\n",
                "if command -v dnf >/dev/null 2>&1; then",
                "  dnf" + rpmInstall + " || dnf" + rpmInstall,
                "elif command -v yum >/dev/null 2>&1; then",
                "  yum" + rpmInstall + " || yum" + rpmInstall,
                "elif command -v apt-get >/dev/null 2>&1; then",
                "  export DEBIAN_FRONTEND=noninteractive",
                "  download() { timeout -k 5 60 apt-get -o Acquire::http::Timeout=10 -o Acquire::https::Timeout=10 \"$@\"; }",
                "  for attempt in 1 2 3 4; do",
                "    download -o APT::Update::Error-Mode=any update -qq && download --download-only" + aptInstall
                        + " && break",
                "  done",
                "  apt-get --no-download" + aptInstall,
                "fi");
    }

    /**
     * Adds each of {@code $FLOCI_SSH_KEYS} that {@code $home/.ssh/authorized_keys} lacks, keeping the
     * keys already there: provisioning runs again whenever the container is created again from its
     * committed filesystem, and must not drop keys that cloud-config or the guest's users added.
     */
    static List<String> authorizedKeysLines() {
        return List.of(
                "mkdir -p \"$home/.ssh\"",
                "touch \"$home/.ssh/authorized_keys\"",
                "printf '%s\\n' \"$FLOCI_SSH_KEYS\" | while IFS= read -r key; do",
                "  [ -z \"$key\" ] || grep -qxF \"$key\" \"$home/.ssh/authorized_keys\""
                        + " || printf '%s\\n' \"$key\" >> \"$home/.ssh/authorized_keys\"",
                "done",
                "chmod 700 \"$home/.ssh\" && chmod 600 \"$home/.ssh/authorized_keys\"");
    }

    static List<String> userDataScript(int timeoutSeconds) {
        String run = "timeout -k " + USER_DATA_KILL_AFTER_SECONDS + " " + timeoutSeconds + " " + USER_DATA_PATH;
        return List.of("sh", "-c", String.join("\n",
                "set -e",
                "chmod 700 " + USER_DATA_PATH,
                "if command -v timeout >/dev/null 2>&1; then",
                "  exec " + run + " >> " + USER_DATA_LOG + " 2>&1",
                "fi",
                "echo 'floci-oci: timeout(1) is missing; user_data runs without a time limit' >> " + USER_DATA_LOG,
                "exec " + USER_DATA_PATH + " >> " + USER_DATA_LOG + " 2>&1"));
    }

    static List<String> startSshdScript() {
        return List.of("sh", "-c", String.join("\n",
                "set -e",
                "[ -x /usr/sbin/sshd ] || exit 4",
                "ssh-keygen -A >/dev/null",
                "mkdir -p /run/sshd",
                "if [ -f /run/sshd.pid ] && kill -0 \"$(cat /run/sshd.pid)\" 2>/dev/null; then exit 0; fi",
                "/usr/sbin/sshd"));
    }

    /**
     * Gives the loopback interface 169.254.169.254 and relays its port 80 to floci-oci, so OCI SDKs
     * in the guest reach the metadata service at its real address.
     */
    static List<String> metadataRelayScript() {
        return List.of("sh", "-c", String.join("\n",
                "set -e",
                "ip addr show dev lo | grep -q '" + METADATA_ADDRESS + "/32' || ip addr add " + METADATA_ADDRESS + "/32 dev lo",
                "if [ -f /run/floci-imds.pid ] && kill -0 \"$(cat /run/floci-imds.pid)\" 2>/dev/null; then exit 0; fi",
                "nohup socat TCP-LISTEN:80,bind=" + METADATA_ADDRESS + ",fork,reuseaddr TCP:\"$FLOCI_HOST\":\"$FLOCI_PORT\""
                        + " >/tmp/floci-imds.log 2>&1 &",
                "echo $! > /run/floci-imds.pid"));
    }
}
