package io.floci.oci.services.compute;

import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.docker.ContainerBuilder;
import io.floci.oci.core.common.docker.ContainerLifecycleManager;
import io.floci.oci.core.common.docker.ContainerLifecycleManager.ExecResult;
import io.floci.oci.core.common.docker.ContainerSpec;
import io.floci.oci.core.common.docker.ContainerStorageHelper;
import io.floci.oci.core.common.docker.ImageCacheService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.time.Duration;
import java.util.List;
import java.util.function.Consumer;

/**
 * Copies the files of a block volume into the Docker named volume of a backup and back. The copy runs in a short
 * lived container of the Oracle Linux image, whose {@code cp} keeps owners, modes and extended attributes.
 */
@ApplicationScoped
public class VolumeBackupCopier {

    private static final String SOURCE = "/floci-source";
    private static final String TARGET = "/floci-target";
    private static final Duration TIMEOUT = Duration.ofMinutes(10);
    /** Longer than a copy may take; the container is removed as soon as the copy is done. */
    private static final String CONTAINER_LIFETIME_SECONDS = "900";
    /** Copies everything and prints the kibibytes it takes. */
    static final String COPY = "set -e\ncp -a " + SOURCE + "/. " + TARGET + "/\ndu -sk " + TARGET + " | cut -f1";

    private final EmulatorConfig config;
    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycle;
    private final ImageCacheService images;
    private final ComputeInstanceManager instances;

    @Inject
    public VolumeBackupCopier(EmulatorConfig config, ContainerBuilder containerBuilder,
                              ContainerLifecycleManager lifecycle, ImageCacheService images,
                              ComputeInstanceManager instances) {
        this.config = config;
        this.containerBuilder = containerBuilder;
        this.lifecycle = lifecycle;
        this.images = images;
        this.instances = instances;
    }

    /** The Docker named volume with the files of the backup {@code backupId}. */
    String backupName(String backupId) {
        return ContainerStorageHelper.dockerName(config, "compute-volume-backup-" + backupId);
    }

    /**
     * Copies the volume's files into the backup and returns what they take in bytes. The volume's own Docker volume
     * is never created here: without one, the backup of a volume that had none yet is empty.
     *
     * @param hasFiles    whether the volume has had a Docker volume, so that a missing one means lost files
     * @param whileFrozen runs the copy while nothing writes to the volume; the container that copies is up before,
     *                    so that an image pull freezes nobody
     * @throws IllegalStateException when the files of the volume are gone or the copy fails
     */
    long backUp(String volumeId, boolean hasFiles, String backupId, Consumer<Runnable> whileFrozen) {
        String source = instances.volumeName(volumeId);
        if (lifecycle.volumeConfirmedAbsent(source)) {
            if (hasFiles) {
                throw new IllegalStateException("The Docker volume " + source + " of the volume is gone");
            }
            lifecycle.ensureVolume(backupName(backupId));
            return 0;
        }
        String copier = start(source, backupName(backupId), backupId);
        long[] bytes = new long[1];
        try {
            whileFrozen.accept(() -> bytes[0] = copy(copier));
        } finally {
            lifecycle.removeIfExists(copier);
        }
        return bytes[0];
    }

    /**
     * Copies the backup's files into the new volume {@code volumeId}.
     *
     * @throws IllegalStateException when the files of the backup are gone or the copy fails
     */
    void restore(String backupId, String volumeId) {
        String source = backupName(backupId);
        if (lifecycle.volumeConfirmedAbsent(source)) {
            throw new IllegalStateException("The Docker volume " + source + " of the backup is gone");
        }
        String copier = start(source, instances.volumeName(volumeId), volumeId);
        try {
            copy(copier);
        } finally {
            lifecycle.removeIfExists(copier);
        }
    }

    /** Ends the copy into the volume {@code volumeId} that an earlier process left running. */
    void abandonRestore(String volumeId) {
        lifecycle.removeIfExists(copierName(instances.volumeName(volumeId)));
    }

    /** Removes the files of a backup, and a copy into it that an earlier process left running. */
    void remove(String backupId) {
        String name = backupName(backupId);
        lifecycle.removeIfExists(copierName(name));
        lifecycle.deleteVolume(name);
    }

    private static String copierName(String target) {
        return target + "-copy";
    }

    private String start(String source, String target, String resourceId) {
        String image = containerBuilder.resolveImage(instances.dockerImage(ComputeCatalog.IMAGES.getFirst()));
        images.ensureImageExists(image);
        String copier = copierName(target);
        lifecycle.removeIfExists(copier);
        lifecycle.ensureVolume(target);
        ContainerSpec spec = containerBuilder.newContainer(image)
                .withName(copier)
                .withEntrypoint(List.of("sleep", CONTAINER_LIFETIME_SECONDS))
                .withNamedVolume(source, SOURCE, true)
                .withNamedVolume(target, TARGET)
                .withLogRotation()
                .withLabels(ContainerStorageHelper.resourceIdentityLabels("compute", resourceId, null, null))
                .build();
        try {
            lifecycle.createAndStart(spec);
        } catch (RuntimeException e) {
            lifecycle.removeIfExists(copier);
            throw e;
        }
        return copier;
    }

    private long copy(String copier) {
        ExecResult result = lifecycle.exec(copier, List.of(), List.of("sh", "-c", COPY), TIMEOUT);
        if (!result.succeeded()) {
            throw new IllegalStateException("Could not copy the files (exit " + result.exitCode() + "): "
                    + result.stderr().strip());
        }
        return Long.parseLong(result.stdout().strip()) * 1024;
    }
}
