package io.floci.oci.services.containerinstances;

import io.floci.oci.core.common.OciException;

import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Reads the polymorphic parts of CreateContainerInstanceDetails
 * (oci-go-sdk/containerinstances/create_container_instance_details.go) into their read shapes:
 * volumes by {@code volumeType}, image pull secrets by {@code secretType}, health checks by
 * {@code healthCheckType}, security contexts by {@code securityContextType}. Everything a client
 * sends is checked before anything is stored.
 */
final class ContainerInstancesRequests {

    static final Set<String> RESTART_POLICIES = Set.of("ALWAYS", "NEVER", "ON_FAILURE");
    private static final Set<String> BACKING_STORES = Set.of("EPHEMERAL_STORAGE", "MEMORY");
    private static final Set<String> FAILURE_ACTIONS = Set.of("KILL", "NONE");
    private static final Set<String> FS_GROUP_CHANGE_POLICIES = Set.of("ALWAYS", "ON_ROOT_MISMATCH");
    /** ContainerCapabilityTypeEnum, oci-go-sdk/containerinstances/container_capability_type.go. */
    static final Set<String> CAPABILITIES = Set.of("CAP_CHOWN", "CAP_DAC_OVERRIDE", "CAP_FSETID", "CAP_FOWNER",
            "CAP_MKNOD", "CAP_NET_RAW", "CAP_SETGID", "CAP_SETUID", "CAP_SETFCAP", "CAP_SETPCAP",
            "CAP_NET_BIND_SERVICE", "CAP_SYS_CHROOT", "CAP_KILL", "CAP_AUDIT_WRITE", "ALL");
    private static final long MAX_ID = 4_294_967_294L;
    private static final Pattern IPV4 = Pattern.compile(
            "((25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)\\.){3}(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)");
    private static final Pattern IPV6 = Pattern.compile("[0-9A-Fa-f:.]*:[0-9A-Fa-f:.]*");

    /** A container to create, its read-shape attributes already built. */
    record ContainerRequest(String displayName, String imageUrl, Map<String, Object> attributes,
                            Map<String, String> freeformTags, Map<String, Map<String, Object>> definedTags) {
    }

    private ContainerInstancesRequests() {
    }

    static String string(Map<String, Object> body, String key) {
        Object value = body == null ? null : body.get(key);
        if (value == null) {
            return null;
        }
        if (!(value instanceof String text)) {
            throw OciException.invalidParameter(key + " must be a string: " + value);
        }
        return text;
    }

    static String requireString(Map<String, Object> body, String key, String path) {
        String value = string(body, key);
        if (value == null || value.isBlank()) {
            throw OciException.missingParameter("Missing required parameter: " + path);
        }
        return value;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> map(Map<String, Object> body, String key) {
        Object value = body == null ? null : body.get(key);
        if (value == null) {
            return null;
        }
        if (!(value instanceof Map<?, ?>)) {
            throw OciException.invalidParameter(key + " must be an object");
        }
        return (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> objects(Map<String, Object> body, String key) {
        Object value = body == null ? null : body.get(key);
        if (value == null) {
            return List.of();
        }
        if (!(value instanceof List<?> items)) {
            throw OciException.invalidParameter(key + " must be a list");
        }
        List<Map<String, Object>> objects = new ArrayList<>();
        for (Object item : items) {
            if (!(item instanceof Map<?, ?>)) {
                throw OciException.invalidParameter(key + " must be a list of objects");
            }
            objects.add((Map<String, Object>) item);
        }
        return objects;
    }

    static List<String> strings(Map<String, Object> body, String key) {
        Object value = body == null ? null : body.get(key);
        if (value == null) {
            return null;
        }
        if (!(value instanceof List<?> items)) {
            throw OciException.invalidParameter(key + " must be a list of strings");
        }
        List<String> strings = new ArrayList<>();
        for (Object item : items) {
            if (!(item instanceof String text)) {
                throw OciException.invalidParameter(key + " must be a list of strings");
            }
            strings.add(text);
        }
        return strings;
    }

    static Map<String, String> stringMap(Map<String, Object> body, String key) {
        Map<String, Object> value = map(body, key);
        if (value == null) {
            return null;
        }
        Map<String, String> strings = new LinkedHashMap<>();
        value.forEach((k, v) -> {
            if (!(v instanceof String text)) {
                throw OciException.invalidParameter(key + "." + k + " must be a string");
            }
            strings.put(k, text);
        });
        return strings;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Map<String, Object>> definedTags(Map<String, Object> body) {
        Map<String, Object> value = map(body, "definedTags");
        if (value == null) {
            return null;
        }
        Map<String, Map<String, Object>> tags = new LinkedHashMap<>();
        value.forEach((namespace, keys) -> {
            if (!(keys instanceof Map<?, ?>)) {
                throw OciException.invalidParameter("definedTags." + namespace + " must be an object");
            }
            tags.put(namespace, new LinkedHashMap<>((Map<String, Object>) keys));
        });
        return tags;
    }

    static void requireEnum(String value, Set<String> allowed, String field) {
        if (value != null && !allowed.contains(value)) {
            throw OciException.invalidParameter("Invalid " + field + ": " + value);
        }
    }

    /** CreateContainerVolumeDetails, read as ContainerVolume: EMPTYDIR, CONFIGFILE and OCI_FSS_FILE_SYSTEM. */
    static List<Map<String, Object>> volumes(List<Map<String, Object>> requested) {
        List<Map<String, Object>> volumes = new ArrayList<>();
        Set<String> names = new LinkedHashSet<>();
        for (Map<String, Object> volume : requested) {
            String name = requireString(volume, "name", "volumes.name");
            if (!names.add(name)) {
                throw OciException.invalidParameter("Duplicate volume name: " + name);
            }
            String type = requireString(volume, "volumeType", "volumes.volumeType");
            Map<String, Object> read = new LinkedHashMap<>();
            read.put("volumeType", type);
            read.put("name", name);
            switch (type) {
                case "EMPTYDIR" -> {
                    String backingStore = string(volume, "backingStore");
                    requireEnum(backingStore, BACKING_STORES, "volumes.backingStore");
                    read.put("backingStore", backingStore != null ? backingStore : "EPHEMERAL_STORAGE");
                }
                case "CONFIGFILE" -> {
                    List<Map<String, Object>> configs = new ArrayList<>();
                    for (Map<String, Object> config : objects(volume, "configs")) {
                        Map<String, Object> file = new LinkedHashMap<>();
                        String fileName = requireString(config, "fileName", "volumes.configs.fileName");
                        if (fileName.contains("/")) {
                            throw OciException.invalidParameter("volumes.configs.fileName must not contain '/': "
                                    + fileName);
                        }
                        String data = requireString(config, "data", "volumes.configs.data");
                        try {
                            Base64.getDecoder().decode(data);
                        } catch (IllegalArgumentException e) {
                            throw OciException.invalidParameter("volumes.configs.data must be base64: " + fileName);
                        }
                        file.put("fileName", fileName);
                        file.put("data", data);
                        String path = string(config, "path");
                        if (path != null) {
                            file.put("path", path);
                        }
                        configs.add(file);
                    }
                    read.put("configs", configs);
                }
                case "OCI_FSS_FILE_SYSTEM" -> fssVolume(volume, read);
                default -> throw OciException.invalidParameter("Invalid volumes.volumeType: " + type);
            }
            volumes.add(read);
        }
        return volumes;
    }

    /**
     * CreateContainerOciFssVolumeDetails (oci-go-sdk/containerinstances/create_container_oci_fss_volume_details.go),
     * read as ContainerOciFssVolume: the mount target and the export by OCID (the one
     * {@code ociFssMountTargetType} and {@code ociFssExportType}), the optional {@code SYS}
     * security, mount options and subnet.
     */
    private static void fssVolume(Map<String, Object> volume, Map<String, Object> read) {
        read.put("mountTarget", byOcid(volume, "mountTarget", "ociFssMountTargetType"));
        read.put("export", byOcid(volume, "export", "ociFssExportType"));
        Map<String, Object> security = map(volume, "security");
        if (security != null) {
            String auth = requireString(security, "auth", "volumes.security.auth");
            requireEnum(auth, Set.of("SYS"), "volumes.security.auth");
            Map<String, Object> readSecurity = new LinkedHashMap<>();
            readSecurity.put("auth", auth);
            Object encrypted = security.get("isEncryptedInTransit");
            if (encrypted != null) {
                if (!(encrypted instanceof Boolean)) {
                    throw OciException.invalidParameter("volumes.security.isEncryptedInTransit must be a boolean");
                }
                readSecurity.put("isEncryptedInTransit", encrypted);
            }
            read.put("security", readSecurity);
        }
        Map<String, Object> mountCommand = map(volume, "mountCommand");
        if (mountCommand != null) {
            List<Map<String, Object>> options = new ArrayList<>();
            for (Map<String, Object> option : objects(mountCommand, "mountOptions")) {
                Map<String, Object> readOption = new LinkedHashMap<>();
                readOption.put("option", requireString(option, "option", "volumes.mountCommand.mountOptions.option"));
                String value = string(option, "value");
                if (value != null) {
                    readOption.put("value", value);
                }
                options.add(readOption);
            }
            read.put("mountCommand", new LinkedHashMap<>(Map.of("mountOptions", options)));
        }
        String subnetId = string(volume, "subnetId");
        if (subnetId != null) {
            read.put("subnetId", subnetId);
        }
    }

    private static Map<String, Object> byOcid(Map<String, Object> volume, String key, String discriminator) {
        Map<String, Object> reference = map(volume, key);
        if (reference == null) {
            throw OciException.missingParameter("Missing required parameter: volumes." + key);
        }
        String type = requireString(reference, discriminator, "volumes." + key + "." + discriminator);
        requireEnum(type, Set.of("OCID"), "volumes." + key + "." + discriminator);
        Map<String, Object> read = new LinkedHashMap<>();
        read.put(discriminator, type);
        read.put("id", requireString(reference, "id", "volumes." + key + ".id"));
        return read;
    }

    /**
     * CreateContainerDetails, read as Container: the command, arguments and environment as sent,
     * volume mounts against the instance's volumes, the resource limits and health checks.
     */
    static ContainerRequest container(Map<String, Object> requested, Set<String> volumeNames) {
        String imageUrl = requireString(requested, "imageUrl", "containers.imageUrl");
        Map<String, Object> attributes = new LinkedHashMap<>();
        List<String> command = strings(requested, "command");
        if (command != null) {
            attributes.put("command", command);
        }
        List<String> arguments = strings(requested, "arguments");
        if (arguments != null) {
            attributes.put("arguments", arguments);
        }
        String workingDirectory = string(requested, "workingDirectory");
        if (workingDirectory != null) {
            attributes.put("workingDirectory", workingDirectory);
        }
        Map<String, String> environment = stringMap(requested, "environmentVariables");
        if (environment != null) {
            attributes.put("environmentVariables", environment);
        }
        List<Map<String, Object>> mounts = new ArrayList<>();
        for (Map<String, Object> mount : objects(requested, "volumeMounts")) {
            String volumeName = requireString(mount, "volumeName", "containers.volumeMounts.volumeName");
            if (!volumeNames.contains(volumeName)) {
                throw OciException.invalidParameter("containers.volumeMounts.volumeName " + volumeName
                        + " is not one of the container instance's volumes");
            }
            Map<String, Object> read = new LinkedHashMap<>();
            read.put("mountPath", requireString(mount, "mountPath", "containers.volumeMounts.mountPath"));
            read.put("volumeName", volumeName);
            copyIfPresent(mount, read, "subPath");
            copyIfPresent(mount, read, "isReadOnly");
            copyIfPresent(mount, read, "partition");
            mounts.add(read);
        }
        if (!mounts.isEmpty()) {
            attributes.put("volumeMounts", mounts);
        }
        Object principalDisabled = requested.get("isResourcePrincipalDisabled");
        if (principalDisabled != null && !(principalDisabled instanceof Boolean)) {
            throw OciException.invalidParameter("isResourcePrincipalDisabled must be a boolean");
        }
        attributes.put("isResourcePrincipalDisabled", Boolean.TRUE.equals(principalDisabled));
        Map<String, Object> resourceConfig = map(requested, "resourceConfig");
        if (resourceConfig != null) {
            Map<String, Object> read = new LinkedHashMap<>();
            for (String key : List.of("vcpusLimit", "memoryLimitInGBs")) {
                Object value = resourceConfig.get(key);
                if (value != null) {
                    if (!(value instanceof Number number) || number.doubleValue() <= 0) {
                        throw OciException.invalidParameter("resourceConfig." + key + " must be a positive number");
                    }
                    read.put(key, number.doubleValue());
                }
            }
            attributes.put("resourceConfig", read);
        }
        List<Map<String, Object>> healthChecks = new ArrayList<>();
        for (Map<String, Object> check : objects(requested, "healthChecks")) {
            healthChecks.add(healthCheck(check));
        }
        if (!healthChecks.isEmpty()) {
            attributes.put("healthChecks", healthChecks);
        }
        Map<String, Object> securityContext = securityContext(map(requested, "securityContext"));
        if (securityContext != null) {
            attributes.put("securityContext", securityContext);
        }
        return new ContainerRequest(string(requested, "displayName"), imageUrl, attributes,
                stringMap(requested, "freeformTags"), definedTags(requested));
    }

    /**
     * CreateContainerHealthCheckDetails by {@code healthCheckType} (HTTP or TCP, the only two in
     * oci-go-sdk/containerinstances/create_container_health_check_details.go), read as
     * ContainerHealthCheck without the status, which the container's read adds.
     */
    private static Map<String, Object> healthCheck(Map<String, Object> check) {
        String type = requireString(check, "healthCheckType", "containers.healthChecks.healthCheckType");
        Map<String, Object> read = new LinkedHashMap<>();
        read.put("healthCheckType", type);
        String name = string(check, "name");
        if (name != null) {
            read.put("name", name);
        }
        switch (type) {
            case "HTTP" -> {
                read.put("path", requireString(check, "path", "containers.healthChecks.path"));
                read.put("port", requirePort(check));
                List<Map<String, Object>> headers = new ArrayList<>();
                for (Map<String, Object> header : objects(check, "headers")) {
                    String headerName = requireString(header, "name", "containers.healthChecks.headers.name");
                    String value = string(header, "value");
                    if (value == null) {
                        throw OciException.missingParameter("Missing required parameter: containers.healthChecks.headers.value");
                    }
                    if (!headerName.matches("[!#$%&'*+.^_`|~0-9A-Za-z-]+") || value.contains("\r") || value.contains("\n")) {
                        throw OciException.invalidParameter("Invalid containers.healthChecks.headers entry: " + headerName);
                    }
                    headers.add(new LinkedHashMap<>(Map.of("name", headerName, "value", value)));
                }
                if (!headers.isEmpty()) {
                    read.put("headers", headers);
                }
            }
            case "TCP" -> read.put("port", requirePort(check));
            default -> throw OciException.invalidParameter("Invalid containers.healthChecks.healthCheckType: " + type);
        }
        healthCheckNumber(check, read, "initialDelayInSeconds", 0);
        healthCheckNumber(check, read, "intervalInSeconds", 1);
        healthCheckNumber(check, read, "timeoutInSeconds", 1);
        healthCheckNumber(check, read, "successThreshold", 1);
        healthCheckNumber(check, read, "failureThreshold", 1);
        String failureAction = string(check, "failureAction");
        requireEnum(failureAction, FAILURE_ACTIONS, "containers.healthChecks.failureAction");
        read.put("failureAction", failureAction != null ? failureAction : "KILL");
        return read;
    }

    private static void healthCheckNumber(Map<String, Object> check, Map<String, Object> read, String key, int min) {
        Object value = check.get(key);
        if (value == null) {
            return;
        }
        if (!(value instanceof Integer number) || number < min) {
            throw OciException.invalidParameter("containers.healthChecks." + key + " must be a whole number of at least "
                    + min + ": " + value);
        }
        read.put(key, number);
    }

    private static int requirePort(Map<String, Object> check) {
        if (!(check.get("port") instanceof Number port) || port.intValue() < 1 || port.intValue() > 65535) {
            throw OciException.missingParameter("Missing required parameter: containers.healthChecks.port");
        }
        return port.intValue();
    }

    /**
     * CreateLinuxSecurityContextDetails (oci-go-sdk/containerinstances/create_linux_security_context_details.go),
     * the one {@code securityContextType} of a container, read as LinuxSecurityContext. The SDK
     * says runAsUser "must be provided if runAsGroup is provided".
     */
    static Map<String, Object> securityContext(Map<String, Object> requested) {
        if (requested == null) {
            return null;
        }
        requireLinux(requested, "containers.securityContext");
        Map<String, Object> read = new LinkedHashMap<>();
        read.put("securityContextType", "LINUX");
        Long user = id(requested, "runAsUser", "containers.securityContext.runAsUser");
        Long group = id(requested, "runAsGroup", "containers.securityContext.runAsGroup");
        if (group != null && user == null) {
            throw OciException.invalidParameter(
                    "containers.securityContext.runAsUser must be provided if runAsGroup is provided");
        }
        if (user != null) {
            read.put("runAsUser", user);
        }
        if (group != null) {
            read.put("runAsGroup", group);
        }
        for (String flag : List.of("isNonRootUserCheckEnabled", "isRootFileSystemReadonly")) {
            Object value = requested.get(flag);
            if (value != null) {
                if (!(value instanceof Boolean)) {
                    throw OciException.invalidParameter("containers.securityContext." + flag + " must be a boolean");
                }
                read.put(flag, value);
            }
        }
        Map<String, Object> capabilities = map(requested, "capabilities");
        if (capabilities != null) {
            Map<String, Object> readCapabilities = new LinkedHashMap<>();
            for (String key : List.of("addCapabilities", "dropCapabilities")) {
                List<String> names = strings(capabilities, key);
                if (names != null) {
                    for (String name : names) {
                        requireEnum(name, CAPABILITIES, "containers.securityContext.capabilities." + key);
                    }
                    readCapabilities.put(key, names);
                }
            }
            read.put("capabilities", readCapabilities);
        }
        return read;
    }

    /**
     * CreateLinuxContainerInstanceSecurityContextDetails
     * (oci-go-sdk/containerinstances/create_linux_container_instance_security_context_details.go),
     * the instance's {@code securityContext}: {@code fsGroup} and {@code fsGroupChangePolicy}.
     */
    static Map<String, Object> instanceSecurityContext(Map<String, Object> requested) {
        if (requested == null) {
            return null;
        }
        requireLinux(requested, "securityContext");
        Map<String, Object> read = new LinkedHashMap<>();
        read.put("securityContextType", "LINUX");
        Long fsGroup = id(requested, "fsGroup", "securityContext.fsGroup");
        if (fsGroup != null) {
            read.put("fsGroup", fsGroup);
        }
        String policy = string(requested, "fsGroupChangePolicy");
        requireEnum(policy, FS_GROUP_CHANGE_POLICIES, "securityContext.fsGroupChangePolicy");
        if (policy != null) {
            read.put("fsGroupChangePolicy", policy);
        }
        return read;
    }

    private static void requireLinux(Map<String, Object> requested, String path) {
        String type = requireString(requested, "securityContextType", path + ".securityContextType");
        if (!"LINUX".equals(type)) {
            throw OciException.invalidParameter("Invalid " + path + ".securityContextType: " + type);
        }
    }

    /** A user or group id: a whole number from 0 up. */
    private static Long id(Map<String, Object> body, String key, String path) {
        Object value = body.get(key);
        if (value == null) {
            return null;
        }
        if (!(value instanceof Integer || value instanceof Long) || ((Number) value).longValue() < 0
                || ((Number) value).longValue() > MAX_ID) {
            throw OciException.invalidParameter(path + " must be a whole number from 0 to " + MAX_ID + ": " + value);
        }
        return ((Number) value).longValue();
    }

    /**
     * CreateContainerDnsConfigDetails (oci-go-sdk/containerinstances/create_container_dns_config_details.go):
     * {@code nameservers} are IPv4 or IPv6 addresses, {@code searches} and {@code options} are
     * resolv.conf entries.
     */
    static Map<String, Object> dnsConfig(Map<String, Object> requested) {
        if (requested == null) {
            return null;
        }
        Map<String, Object> read = new LinkedHashMap<>();
        List<String> nameservers = strings(requested, "nameservers");
        if (nameservers != null) {
            for (String nameserver : nameservers) {
                if (!IPV4.matcher(nameserver).matches() && !IPV6.matcher(nameserver).matches()) {
                    throw OciException.invalidParameter("dnsConfig.nameservers must be IP addresses: " + nameserver);
                }
            }
            read.put("nameservers", nameservers);
        }
        for (String key : List.of("searches", "options")) {
            List<String> values = strings(requested, key);
            if (values != null) {
                for (String value : values) {
                    if (value.isBlank() || value.chars().anyMatch(Character::isWhitespace)) {
                        throw OciException.invalidParameter("dnsConfig." + key + " entries must be single words: '"
                                + value + "'");
                    }
                }
                read.put(key, values);
            }
        }
        return read;
    }

    private static void copyIfPresent(Map<String, Object> from, Map<String, Object> to, String key) {
        if (from.get(key) != null) {
            to.put(key, from.get(key));
        }
    }
}
