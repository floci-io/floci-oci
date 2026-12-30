package io.floci.oci.core.common.docker;

import com.github.dockerjava.api.model.Bind;
import com.github.dockerjava.api.model.LogConfig;
import com.github.dockerjava.api.model.Mount;

import java.util.List;
import java.util.Map;

/**
 * Immutable specification for a Docker container to be created.
 * Use {@link ContainerBuilder} to construct instances of this record.
 *
 * <p>Shared code: other Floci emulators have their own copy. Replace this one when floci-core has it, see
 * <a href="https://github.com/floci-io/floci-core/issues/48">floci-core#48</a>.
 *
 * @param image Docker image name (required)
 * @param name Container name (optional, Docker generates one if null)
 * @param env Environment variables as "KEY=value" strings
 * @param cmd Command to run (overrides image CMD)
 * @param entrypoint Entrypoint to use (overrides image ENTRYPOINT)
 * @param memoryBytes Memory limit in bytes (null = no limit)
 * @param portBindings Map of container port to host port (0 = dynamic allocation)
 * @param exposedPorts Ports to expose (required for port bindings)
 * @param networkMode Docker network name or mode (null = default bridge)
 * @param mounts Volume mounts (named volumes, bind mounts, tmpfs)
 * @param binds Legacy bind mounts (prefer mounts for new code)
 * @param extraHosts Extra /etc/hosts entries as "hostname:ip" strings
 * @param logConfig Docker log driver configuration (null = daemon default)
 * @param privileged Whether to run the container in privileged mode (required for k3s)
 * @param cgroupnsMode Docker cgroup namespace mode (for example, "host")
 * @param dnsServers DNS server IPs to inject into the container (e.g. Floci's embedded DNS)
 * @param workingDir Working directory inside the container (overrides image WORKDIR)
 * @param user User the container process runs as, formatted "uid[:gid]" (null = image USER)
 * @param groupAdd Supplementary group IDs added to the container process
 * @param capAdd Linux capabilities added to the container (Docker {@code --cap-add}), by Docker's
 *               name without the {@code CAP_} prefix, such as {@code SYS_ADMIN}
 * @param devices Host device paths made available in the container at the same path (Docker
 *                {@code --device}), with read, write and mknod permission
 * @param labels Docker labels applied to the container, merged over the emulator defaults
 * @param nanoCpus CPU limit in billionths of a CPU (null = no limit)
 * @param loopbackPorts Container ports in {@code portBindings} whose host port listens on
 *                      {@code 127.0.0.1} only, instead of every interface of the Docker host
 * @param capDrop Linux capabilities dropped from the container (Docker {@code --cap-drop}), by
 *                Docker's name, or {@code ALL}
 * @param readonlyRootfs Whether the container's root filesystem is mounted read-only (Docker
 *                       {@code --read-only})
 * @param dnsSearch DNS search domains of the container (Docker {@code --dns-search})
 * @param dnsOptions resolv.conf options of the container (Docker {@code --dns-option}), such as
 *                   {@code ndots:2}
 */
public record ContainerSpec(
        String image,
        String name,
        List<String> env,
        List<String> cmd,
        List<String> entrypoint,
        Long memoryBytes,
        Map<Integer, Integer> portBindings,
        List<Integer> exposedPorts,
        String networkMode,
        List<Mount> mounts,
        List<Bind> binds,
        List<String> extraHosts,
        LogConfig logConfig,
        boolean privileged,
        String cgroupnsMode,
        List<String> dnsServers,
        String workingDir,
        String user,
        List<String> groupAdd,
        List<String> capAdd,
        List<String> devices,
        Map<String, String> labels,
        Long nanoCpus,
        List<Integer> loopbackPorts,
        List<String> capDrop,
        boolean readonlyRootfs,
        List<String> dnsSearch,
        List<String> dnsOptions
) {
    /**
     * Creates a minimal spec with just the image name.
     * All other fields will be null or empty lists.
     */
    public ContainerSpec(String image) {
        this(image, null, List.of(), null, null, null, Map.of(), List.of(), null, List.of(), List.of(), List.of(), null, false, null, List.of(), null, null, List.of(), List.of(), List.of(), Map.of(), null, List.of(), List.of(), false, List.of(), List.of());
    }

    /**
     * Returns true if this spec has any port bindings configured.
     */
    public boolean hasPortBindings() {
        return portBindings != null && !portBindings.isEmpty();
    }

    /**
     * Returns true if this spec has a memory limit configured.
     */
    public boolean hasMemoryLimit() {
        return memoryBytes != null && memoryBytes > 0;
    }

    /**
     * Returns true if log rotation is configured.
     */
    public boolean hasLogConfig() {
        return logConfig != null;
    }
}
