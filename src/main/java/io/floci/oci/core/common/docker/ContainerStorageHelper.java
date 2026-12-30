package io.floci.oci.core.common.docker;

import io.floci.core.docker.FlociLabels;
import io.floci.core.docker.LabelAliases;
import io.floci.oci.config.EmulatorConfig;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Central helper for naming and labelling emulator-managed Docker containers and volumes,
 * and for child-container volume management.
 *
 * <p>Every emulator-created resource is named {@code floci-oci-[<namespace>-]<service>[-<id>]}
 * and labelled {@code floci=true} plus {@code floci_emulator=floci-oci} so it is attributable
 * to this emulator by name and by label. The prefix is owned here — call sites pass bare
 * service tokens, never the prefix.
 *
 * <p>Volume storage modes:
 * <ul>
 *   <li>Named-volume (default) — Floci manages per-resource Docker named volumes.
 *       Active when {@code FLOCI_STORAGE_HOST_PERSISTENT_PATH} is not set.</li>
 *   <li>Host-path (legacy) — active when {@code FLOCI_STORAGE_HOST_PERSISTENT_PATH} is set;
 *       callers fall through to their existing bind-mount logic.</li>
 * </ul>
 *
 * <p>Shared code: other Floci emulators have their own copy. Replace this one when floci-core has it, see
 * <a href="https://github.com/floci-io/floci-core/issues/48">floci-core#48</a>.
 */
public final class ContainerStorageHelper {

    private static final Logger LOG = Logger.getLogger(ContainerStorageHelper.class);

    static final String CLOUD = "oci";
    static final String CONTAINER_PREFIX = FlociLabels.emulatorName(CLOUD) + "-";
    static final String LEGACY_PREFIX = "floci-";

    public static final String CLOUD_LABEL = FlociLabels.CLOUD;
    public static final String SERVICE_LABEL = FlociLabels.SERVICE;
    public static final String RESOURCE_ID_LABEL = FlociLabels.RESOURCE_ID;
    public static final String COMPARTMENT_LABEL = FlociLabels.key("compartment");
    public static final String REGION_LABEL = FlociLabels.REGION;

    /**
     * Legacy label aliases, keyed by the {@code io.floci.*} key that replaces them. This is the
     * only place a legacy key is spelled: call sites set the new key, and {@link #withLegacyAliases}
     * stamps the alias with the same value at container creation.
     */
    static final Map<String, String> LEGACY_LABEL_ALIASES = Map.of(
            SERVICE_LABEL, "floci_service");

    private static final LabelAliases LABEL_ALIASES = new LabelAliases(LEGACY_LABEL_ALIASES, List.of());

    private ContainerStorageHelper() {}

    /**
     * Canonical container/volume name for a resource. Uses {@code volumeId} when set;
     * falls back to {@code fallbackId} (the resource name) for resources created before
     * this change.
     */
    public static String resourceName(String service, String volumeId, String fallbackId) {
        return resourceName(null, service, volumeId, fallbackId);
    }

    public static String resourceName(EmulatorConfig config, String service, String volumeId, String fallbackId) {
        return dockerName(config, service + "-" + (volumeId != null ? volumeId : fallbackId));
    }

    /**
     * Prefixes {@code baseName} with {@code floci-oci-} and the configured resource namespace.
     * Accepts already-prefixed names (current or legacy {@code floci-} prefix) and normalises
     * them, so the namespace always lands between the cloud token and the service token.
     */
    public static String dockerName(EmulatorConfig config, String baseName) {
        String base = stripPrefix(baseName);
        String namespace = resourceNamespace(config);
        if (namespace.isBlank()) {
            return CONTAINER_PREFIX + base;
        }
        return CONTAINER_PREFIX + namespace + "-" + base;
    }

    /**
     * Labels applied to every emulator-created container and volume:
     * {@code floci=true} (umbrella across all Floci emulators),
     * {@code floci_emulator=floci-oci} (per-emulator discriminator), and
     * {@code floci_namespace} when a resource namespace is configured.
     */
    public static Map<String, String> defaultLabels(EmulatorConfig config) {
        return FlociLabels.defaultLabels(CLOUD, resourceNamespace(config));
    }

    /**
     * Labels tying a container to the emulated OCI resource it backs. Merged into a spec's own
     * labels, never into {@link #defaultLabels}. A blank or null value omits its key: the shared
     * fnserver has no single resource id.
     */
    public static Map<String, String> resourceIdentityLabels(
            String service, String resourceId, String compartmentId, String region) {
        Map<String, String> scope = new LinkedHashMap<>();
        scope.put(COMPARTMENT_LABEL, compartmentId);
        scope.put(REGION_LABEL, region);
        return FlociLabels.identityLabels(CLOUD, service, resourceId, scope);
    }

    /**
     * Returns a copy of {@code labels} with every legacy alias from {@link #LEGACY_LABEL_ALIASES}
     * added next to its new key, carrying the same value so the two never drift.
     */
    public static Map<String, String> withLegacyAliases(Map<String, String> labels) {
        return LABEL_ALIASES.withLegacyAliases(labels);
    }

    private static String stripPrefix(String baseName) {
        if (baseName.startsWith(CONTAINER_PREFIX)) {
            return baseName.substring(CONTAINER_PREFIX.length());
        }
        if (baseName.startsWith(LEGACY_PREFIX)) {
            return baseName.substring(LEGACY_PREFIX.length());
        }
        return baseName;
    }

    public static Path hostResourcePath(EmulatorConfig config, String service, String resourceId) {
        String namespace = resourceNamespace(config);
        Path base = Path.of(config.storage().hostPersistentPath());
        if (namespace.isBlank()) {
            return base.resolve(service).resolve(resourceId);
        }
        return base.resolve(namespace).resolve(service).resolve(resourceId);
    }

    private static String resourceNamespace(EmulatorConfig config) {
        if (config == null || config.docker() == null || config.docker().resourceNamespace() == null) {
            return "";
        }
        return sanitizeNamePart(config.docker().resourceNamespace().orElse(""));
    }

    private static String sanitizeNamePart(String value) {
        String cleaned = value.trim().replaceAll("[^A-Za-z0-9_.-]+", "-");
        while (cleaned.startsWith("-")) {
            cleaned = cleaned.substring(1);
        }
        while (cleaned.endsWith("-")) {
            cleaned = cleaned.substring(0, cleaned.length() - 1);
        }
        if (cleaned.equals(".") || cleaned.equals("..")) {
            return "";
        }
        return cleaned;
    }

    /**
     * Returns {@code true} when named-volume mode is active.
     * Returns {@code false} only when {@code FLOCI_STORAGE_HOST_PERSISTENT_PATH} is set to
     * an absolute path, indicating the caller should use a host bind-mount instead.
     * Volume names and relative paths are not supported in {@code host-persistent-path} —
     * they are treated as named-volume mode.
     */
    public static boolean isNamedVolumeMode(EmulatorConfig config) {
        return !config.storage().hostPersistentPath().startsWith("/");
    }

    /**
     * Ensures the named volume exists and mounts it to {@code internalMount} in the container.
     * Must only be called when {@link #isNamedVolumeMode} returns {@code true}.
     */
    public static void applyStorage(
            ContainerBuilder.Builder builder,
            ContainerLifecycleManager lifecycleManager,
            EmulatorConfig config,
            String service,
            String volumeId,
            String fallbackId,
            String internalMount) {
        String volumeName = resourceName(config, service, volumeId, fallbackId);
        lifecycleManager.ensureVolume(volumeName);
        builder.withNamedVolume(volumeName, internalMount);
    }

    /**
     * Removes the named volume on resource delete, honouring the configured prune policy.
     *
     * <ul>
     *   <li>In {@code memory} storage mode: always removes (data cannot survive a restart anyway).</li>
     *   <li>In persistent modes: removes only when {@code prune-volumes-on-delete: true}.</li>
     * </ul>
     */
    public static void removeStorage(
            EmulatorConfig config,
            ContainerLifecycleManager lifecycleManager,
            String service,
            String volumeId,
            String fallbackId) {
        String volumeName = resourceName(config, service, volumeId, fallbackId);
        boolean isMemory = "memory".equals(config.storage().mode());
        if (isMemory || config.storage().pruneVolumesOnDelete()) {
            lifecycleManager.removeVolume(volumeName);
        } else {
            LOG.infov("Retained Docker volume {0}. Remove manually: docker volume rm {0}", volumeName);
        }
    }

    /**
     * Ensures the host data directory exists for host-path mode (absolute paths only).
     * Called by managers in their legacy host-path code paths.
     */
    public static void ensureHostDir(String hostDataPath) {
        try {
            Files.createDirectories(Path.of(hostDataPath));
        } catch (IOException e) {
            LOG.errorv("Failed to create data directory {0}: {1}", hostDataPath, e.getMessage());
        }
    }
}
