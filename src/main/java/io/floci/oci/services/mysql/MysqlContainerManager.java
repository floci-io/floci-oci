package io.floci.oci.services.mysql;

import io.floci.core.docker.PortAllocator;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.docker.ContainerBuilder;
import io.floci.oci.core.common.docker.ContainerLifecycleManager;
import io.floci.oci.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.oci.core.common.docker.ContainerLifecycleManager.ExecResult;
import io.floci.oci.core.common.docker.ContainerSpec;
import io.floci.oci.core.common.docker.ContainerStorageHelper;
import io.floci.oci.core.common.docker.ImageCacheService;
import io.floci.oci.services.mysql.model.StoredMysqlDbSystem;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Runs one MySQL container per DB system. It owns only the mechanics: it never reads the
 * {@code mock} flag (the service gates every call) and knows nothing about lifecycle states or
 * work requests.
 */
@ApplicationScoped
public class MysqlContainerManager {

    private static final Logger LOG = Logger.getLogger(MysqlContainerManager.class);

    static final int MYSQL_PORT = 3306;
    static final String ROOT = "root";
    private static final int SHORT_ID_LENGTH = 16;
    private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(5);
    private static final String INIT_FILE = "/docker-entrypoint-initdb.d/floci-admin.sql";

    /**
     * Writes the statement that creates the admin user, received in the environment, where the
     * image runs it on the first initialisation of the data directory, then hands over to the
     * image's own entrypoint. The image's {@code MYSQL_USER} cannot be used: it gets no
     * privileges without a database of its own, while the admin of a DB system has them all.
     */
    static final String ENTRYPOINT = String.join("\n",
            "set -e",
            "if [ -n \"$FLOCI_INIT_SQL\" ]; then printf '%s\\n' \"$FLOCI_INIT_SQL\" > " + INIT_FILE + "; fi",
            "unset FLOCI_INIT_SQL",
            "exec docker-entrypoint.sh mysqld");

    private static final String COPY_SOURCE = "/floci-source";
    private static final String COPY_TARGET = "/floci-target";
    private static final Duration COPY_TIMEOUT = Duration.ofMinutes(10);
    /** Longer than a copy may take; the container is removed as soon as the copy is done. */
    private static final String COPY_CONTAINER_LIFETIME_SECONDS = "900";
    /**
     * Copies a data directory and prints the kibibytes it takes. Docker creates a volume that is missing, so an
     * empty source means the data is gone: without the check MySQL would start on it as a new, empty server.
     * {@code auto.cnf} holds the UUID of the server, which a restored one must not share.
     */
    static final String COPY = String.join("\n",
            "set -e",
            "test -d " + COPY_SOURCE + "/mysql || { echo 'the data is gone' >&2; exit 1; }",
            "cp -a " + COPY_SOURCE + "/. " + COPY_TARGET + "/",
            "rm -f " + COPY_TARGET + "/auto.cnf",
            "du -sk " + COPY_TARGET + " | cut -f1");

    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final ImageCacheService imageCacheService;
    private final PortAllocator portAllocator;
    private final EmulatorConfig config;

    @Inject
    public MysqlContainerManager(ContainerBuilder containerBuilder,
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

    /** The container's name: the end of the OCID's unique part, since a name must fit a DNS label. */
    public String containerName(String dbSystemId) {
        return ContainerStorageHelper.dockerName(config, "mysql-" + shortId(dbSystemId));
    }

    public String volumeName(String dbSystemId) {
        return ContainerStorageHelper.dockerName(config, "mysql-vol-" + shortId(dbSystemId));
    }

    public String backupVolumeName(String backupId) {
        return ContainerStorageHelper.dockerName(config, "mysql-backup-" + shortId(backupId));
    }

    private static String shortId(String ocid) {
        return ocid.substring(Math.max(0, ocid.length() - SHORT_ID_LENGTH));
    }

    /** The address clients are given for this DB system's MySQL port. */
    public EndpointInfo clientEndpoint(StoredMysqlDbSystem system) {
        return lifecycleManager.clientEndpoint(system.getContainerName(), MYSQL_PORT, system.getHostPort());
    }

    /**
     * Starts the DB system's container and records its host port on {@code system}. The image is
     * pulled before a port is claimed, so a slow first pull holds nothing. On failure the
     * container is removed and the port released before the exception is rethrown.
     *
     * @param adminPassword the admin's password for a first boot; null when the data volume is
     *                      expected to be initialised already, in which case MySQL ignores it anyway
     */
    public void start(StoredMysqlDbSystem system, String adminPassword) {
        String image = image(system.getMysqlVersion());
        imageCacheService.ensureImageExists(containerBuilder.newContainer(image).build().image());

        String name = system.getContainerName();
        lifecycleManager.removeIfExists(name);
        int hostPort = claimPort(system.getHostPort());
        try {
            lifecycleManager.ensureVolume(system.getVolumeName());
            boolean adminIsRoot = ROOT.equals(system.getAdminUsername());
            String rootPassword = adminIsRoot && adminPassword != null ? adminPassword : UUID.randomUUID().toString();
            String initSql = adminPassword != null && !adminIsRoot
                    ? createAdminSql(system.getAdminUsername(), adminPassword) : "";
            ContainerSpec spec = containerBuilder.newContainer(image)
                    .withName(name)
                    .withEnv("MYSQL_ROOT_PASSWORD", rootPassword)
                    .withEnv("FLOCI_INIT_SQL", initSql)
                    .withEntrypoint(List.of("sh", "-c", ENTRYPOINT))
                    .withPortBinding(MYSQL_PORT, hostPort)
                    .withNamedVolume(system.getVolumeName(), "/var/lib/mysql")
                    .withDockerNetwork(Optional.empty())
                    .withEmbeddedDns()
                    .withLogRotation()
                    .withLabels(ContainerStorageHelper.resourceIdentityLabels(
                            "mysql", system.getId(), system.getCompartmentId(), system.getRegion()))
                    .build();
            lifecycleManager.createAndStart(spec);
            system.setHostPort(hostPort);
            LOG.infov("Started MySQL {0} for DB system {1} on host port {2}", system.getMysqlVersion(),
                    system.getId(), hostPort);
        } catch (RuntimeException e) {
            lifecycleManager.removeIfExists(name);
            portAllocator.release(hostPort);
            throw e;
        }
    }

    String image(String mysqlVersion) {
        return config.services().mysql().image().replace("{version}", mysqlVersion);
    }

    /**
     * The statement that creates the admin with every privilege. Both values are SQL string
     * literals, so backslashes and quotes are escaped; nothing else in a literal is special.
     */
    static String createAdminSql(String username, String password) {
        String user = "'" + literal(username) + "'@'%'";
        return "CREATE USER " + user + " IDENTIFIED BY '" + literal(password) + "';\n"
                + "GRANT ALL PRIVILEGES ON *.* TO " + user + " WITH GRANT OPTION;";
    }

    private static String literal(String value) {
        return value.replace("\\", "\\\\").replace("'", "''");
    }

    public boolean isRunning(StoredMysqlDbSystem system) {
        return lifecycleManager.isContainerRunning(system.getContainerName());
    }

    /**
     * Whether MySQL accepts connections. Probes over TCP on purpose: during a first boot the image
     * runs a temporary server without networking while the init scripts run.
     */
    public boolean probeReady(StoredMysqlDbSystem system) {
        return lifecycleManager.exec(system.getContainerName(), List.of(),
                List.of("mysqladmin", "ping", "-h", "127.0.0.1", "-P", String.valueOf(MYSQL_PORT), "--silent"),
                PROBE_TIMEOUT).succeeded();
    }

    /**
     * Removes the container, with one that was filling its data volume from a backup, and releases its
     * port. The data volume stays. A container that is already gone counts as removed. Any other Docker
     * error propagates and the port stays reserved, since the container may still hold it.
     */
    public void stop(StoredMysqlDbSystem system) {
        lifecycleManager.forceRemove(system.getContainerName());
        lifecycleManager.removeIfExists(copyContainerName(system.getVolumeName()));
        if (system.getHostPort() > 0) {
            portAllocator.release(system.getHostPort());
        }
    }

    /**
     * Stops the container and removes its data volume, under the same policy as the other
     * sidecars: in {@code memory} storage mode, or when {@code prune-volumes-on-delete} is set.
     */
    public void remove(StoredMysqlDbSystem system) {
        stop(system);
        if ("memory".equalsIgnoreCase(config.storage().mode()) || config.storage().pruneVolumesOnDelete()) {
            lifecycleManager.removeVolume(system.getVolumeName());
        }
    }

    /** Stops the container and always removes its data volume: for a state reset. */
    public void purge(StoredMysqlDbSystem system) {
        stop(system);
        lifecycleManager.removeVolume(system.getVolumeName());
    }

    /**
     * Copies the system's data volume into {@code backupVolume} and returns its size in bytes. A running server
     * is paused for the copy, not stopped: clients wait and keep their connections, and the files are the
     * ones of a single moment, which InnoDB recovers from as it does after a crash. The copy carries the users
     * and their passwords, which the emulator does not know and a logical dump would need. A server that Docker
     * does not let run again is left to the caller, which asks {@link #isPaused}.
     *
     * @param running whether the system has a container; a stopped one has only its volume
     * @throws IllegalStateException when the data is missing or the copy fails
     */
    public long backup(StoredMysqlDbSystem system, String backupVolume, boolean running) {
        String copier = startCopier(system, system.getVolumeName(), backupVolume);
        try {
            if (!running) {
                return copy(copier);
            }
            try {
                lifecycleManager.pause(system.getContainerName());
                return copy(copier);
            } finally {
                unpauseQuietly(system);
            }
        } finally {
            lifecycleManager.removeIfExists(copier);
        }
    }

    private void unpauseQuietly(StoredMysqlDbSystem system) {
        try {
            lifecycleManager.unpause(system.getContainerName());
        } catch (RuntimeException e) {
            LOG.warnv("Could not unpause the sidecar of DB system {0}: {1}", system.getId(), e.getMessage());
        }
    }

    /** Whether the server is paused. Docker not answering counts as paused, so the caller does not rely on it. */
    public boolean isPaused(StoredMysqlDbSystem system) {
        try {
            return lifecycleManager.inspect(system.getContainerName())
                    .map(container -> Boolean.TRUE.equals(container.getState().getPaused())).orElse(false);
        } catch (RuntimeException e) {
            LOG.warnv("Could not inspect the sidecar of DB system {0}: {1}", system.getId(), e.getMessage());
            return true;
        }
    }

    /**
     * Fills the system's data volume from {@code backupVolume}, before its first start. A newer version than the
     * backup's can start on it: every version of the catalog reads the redo log of the ones before it.
     *
     * @throws IllegalStateException when the backup's data is missing or the copy fails
     */
    public void restore(StoredMysqlDbSystem system, String backupVolume) {
        String copier = startCopier(system, backupVolume, system.getVolumeName());
        try {
            copy(copier);
        } finally {
            lifecycleManager.removeIfExists(copier);
        }
    }

    /**
     * Removes a backup's data volume. One that is already gone counts as removed; any other Docker error
     * propagates.
     */
    public void removeBackup(String backupVolume) {
        lifecycleManager.removeIfExists(copyContainerName(backupVolume));
        lifecycleManager.deleteVolume(backupVolume);
    }

    private static String copyContainerName(String targetVolume) {
        return targetVolume + "-copy";
    }

    /** Starts the container that copies {@code source} into {@code target}: nothing runs in a paused one. */
    private String startCopier(StoredMysqlDbSystem system, String source, String target) {
        String copier = copyContainerName(target);
        lifecycleManager.removeIfExists(copier);
        lifecycleManager.ensureVolume(target);
        ContainerSpec spec = containerBuilder.newContainer(image(system.getMysqlVersion()))
                .withName(copier)
                .withEntrypoint(List.of("sleep", COPY_CONTAINER_LIFETIME_SECONDS))
                .withNamedVolume(source, COPY_SOURCE, true)
                .withNamedVolume(target, COPY_TARGET)
                .withLogRotation()
                .withLabels(ContainerStorageHelper.resourceIdentityLabels(
                        "mysql", system.getId(), system.getCompartmentId(), system.getRegion()))
                .build();
        try {
            lifecycleManager.createAndStart(spec);
        } catch (RuntimeException e) {
            lifecycleManager.removeIfExists(copier);
            throw e;
        }
        return copier;
    }

    /** Copies the data in {@code copier} and returns its size in bytes. */
    private long copy(String copier) {
        ExecResult result = lifecycleManager.exec(copier, List.of(), List.of("sh", "-c", COPY), COPY_TIMEOUT);
        if (!result.succeeded()) {
            throw new IllegalStateException("Could not copy the data (exit " + result.exitCode() + "): "
                    + result.stderr().strip());
        }
        return Long.parseLong(result.stdout().strip()) * 1024;
    }

    /**
     * The port the system had before, when nothing else holds it (this process, a container
     * Docker publishes it for, or a local listener), so its endpoint survives a restart.
     */
    private int claimPort(int previous) {
        if (previous > 0 && portAllocator.allocateIfFree(previous).isPresent()) {
            return previous;
        }
        return portAllocator.allocate(config.services().mysql().basePort(), config.services().mysql().maxPort());
    }
}
