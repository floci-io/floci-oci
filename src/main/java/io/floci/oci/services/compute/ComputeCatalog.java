package io.floci.oci.services.compute;

import io.floci.oci.core.common.OciException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The platform images and shapes floci-oci offers. The image families and their default users
 * ({@code opc} on Oracle Linux, {@code ubuntu} on Ubuntu) come from Oracle's Platform Images page
 * (local/oracle/oci-docs/compute-images.md); the display names follow its
 * {@code Oracle-Linux-9.x-date-number} pattern. The shape series come from the Compute service
 * limits (oci-docs/service-limits.md); their processor descriptions and OCPU and memory bounds
 * are inferred. Each image runs as the Docker image its family maps to (config
 * {@code oracle-linux-image} and {@code ubuntu-image}).
 */
final class ComputeCatalog {

    enum Family {
        ORACLE_LINUX, UBUNTU
    }

    /** A platform image; its OCID is derived from the region and the name, so it never changes. */
    record Image(String displayName, String operatingSystem, String operatingSystemVersion, Family family,
                 String version, String defaultUser, long sizeInMBs, String timeCreated) {

        String id(String realm, String regionCode) {
            return "ocid1.image." + realm + "." + regionCode + "." + unique(displayName);
        }
    }

    /**
     * A shape. A flexible shape takes OCPUs and memory within its bounds; a fixed one has exactly
     * {@code maxOcpus} and {@code maxMemoryInGBs}.
     */
    record Shape(String name, String processorDescription, boolean flexible, double maxOcpus, double maxMemoryInGBs,
                 double defaultMemoryPerOcpuInGBs, double bandwidthPerOcpuInGbps, double maxBandwidthInGbps,
                 int vcpusPerOcpu, int maxVnicAttachments) {

        Map<String, Object> toWire() {
            Map<String, Object> json = new LinkedHashMap<>();
            json.put("shape", name);
            json.put("processorDescription", processorDescription);
            json.put("isFlexible", flexible);
            json.put("gpus", 0);
            json.put("localDisks", 0);
            json.put("networkPorts", 1);
            json.put("rdmaPorts", 0);
            json.put("isLiveMigrationSupported", true);
            json.put("billingType", "PAID");
            if (flexible) {
                json.put("ocpus", 1.0);
                json.put("memoryInGBs", defaultMemoryPerOcpuInGBs);
                json.put("networkingBandwidthInGbps", bandwidthPerOcpuInGbps);
                json.put("maxVnicAttachments", 2);
                json.put("ocpuOptions", Map.of("min", 1.0, "max", maxOcpus));
                Map<String, Object> memory = new LinkedHashMap<>();
                memory.put("minInGBs", 1.0);
                memory.put("maxInGBs", maxMemoryInGBs);
                memory.put("defaultPerOcpuInGBs", defaultMemoryPerOcpuInGBs);
                memory.put("minPerOcpuInGBs", 1.0);
                memory.put("maxPerOcpuInGBs", 64.0);
                json.put("memoryOptions", memory);
                Map<String, Object> bandwidth = new LinkedHashMap<>();
                bandwidth.put("minInGbps", 1.0);
                bandwidth.put("maxInGbps", maxBandwidthInGbps);
                bandwidth.put("defaultPerOcpuInGbps", bandwidthPerOcpuInGbps);
                json.put("networkingBandwidthOptions", bandwidth);
                json.put("maxVnicAttachmentOptions", Map.of("min", 2, "max", (double) maxVnicAttachments,
                        "defaultPerOcpu", 1.0));
            } else {
                json.put("ocpus", maxOcpus);
                json.put("memoryInGBs", maxMemoryInGBs);
                json.put("networkingBandwidthInGbps", maxBandwidthInGbps);
                json.put("maxVnicAttachments", maxVnicAttachments);
            }
            return json;
        }
    }

    static final List<Image> IMAGES = List.of(
            new Image("Oracle-Linux-9.5-2025.01.31-0", "Oracle Linux", "9", Family.ORACLE_LINUX, "9", "opc",
                    47694L, "2025-01-31T00:00:00.000Z"),
            new Image("Oracle-Linux-8.10-2025.01.31-0", "Oracle Linux", "8", Family.ORACLE_LINUX, "8", "opc",
                    47694L, "2025-01-31T00:00:00.000Z"),
            new Image("Canonical-Ubuntu-24.04-2025.01.31-0", "Canonical Ubuntu", "24.04", Family.UBUNTU, "24.04",
                    "ubuntu", 47694L, "2025-01-31T00:00:00.000Z"),
            new Image("Canonical-Ubuntu-22.04-2025.01.31-0", "Canonical Ubuntu", "22.04", Family.UBUNTU, "22.04",
                    "ubuntu", 47694L, "2025-01-31T00:00:00.000Z"));

    static final List<Shape> SHAPES = List.of(
            new Shape("VM.Standard.E4.Flex", "2.55 GHz AMD EPYC 7J13 (Milan)", true, 64, 1024, 16, 1, 40, 2, 24),
            new Shape("VM.Standard.E5.Flex", "2.6 GHz AMD EPYC 9J14 (Genoa)", true, 94, 1049, 12, 1, 40, 2, 24),
            new Shape("VM.Standard.A1.Flex", "3.0 GHz Ampere Altra", true, 80, 512, 6, 1, 40, 1, 24),
            new Shape("VM.Standard3.Flex", "2.6 GHz Intel Xeon Platinum 8358 (Ice Lake)", true, 32, 512, 16, 1, 32, 2,
                    24),
            new Shape("VM.Standard.E2.1.Micro", "2.0 GHz AMD EPYC 7551 (Naples)", false, 1, 1, 1, 0.48, 0.48, 2, 1),
            new Shape("VM.Standard2.1", "2.0 GHz Intel Xeon Platinum 8167M (Skylake)", false, 1, 15, 15, 1, 1, 2, 2));

    /** The size of a boot volume when the launch does not ask for one (inferred). */
    static final long DEFAULT_BOOT_VOLUME_GBS = 47;

    private ComputeCatalog() {
    }

    static Optional<Image> image(String id, String realm, String regionCode) {
        return IMAGES.stream().filter(image -> image.id(realm, regionCode).equals(id)).findFirst();
    }

    static Optional<Shape> shape(String name) {
        return SHAPES.stream().filter(shape -> shape.name().equals(name)).findFirst();
    }

    /**
     * The InstanceShapeConfig a launch or an update resolves to. A flexible shape takes the
     * requested OCPUs (1 when absent, inferred) and memory (the shape's per-OCPU default when
     * absent); a fixed shape refuses OCPUs or memory other than its own.
     */
    static Map<String, Object> shapeConfig(Shape shape, Map<String, Object> requested) {
        Map<String, Object> r = requested != null ? requested : Map.of();
        double ocpus = number(r, "ocpus", shape.flexible() ? 1 : shape.maxOcpus());
        double memory = number(r, "memoryInGBs", shape.flexible()
                ? Math.min(ocpus * shape.defaultMemoryPerOcpuInGBs(), shape.maxMemoryInGBs())
                : shape.maxMemoryInGBs());
        if (!shape.flexible()) {
            if (ocpus != shape.maxOcpus() || memory != shape.maxMemoryInGBs()) {
                throw OciException.invalidParameter("Shape " + shape.name() + " is not flexible: it has "
                        + shape.maxOcpus() + " OCPUs and " + shape.maxMemoryInGBs() + " GB of memory");
            }
        } else {
            if (ocpus < 1 || ocpus > shape.maxOcpus()) {
                throw OciException.invalidParameter("shapeConfig.ocpus must be between 1 and " + shape.maxOcpus()
                        + " for " + shape.name() + ": " + ocpus);
            }
            double maxMemory = Math.min(ocpus * 64, shape.maxMemoryInGBs());
            if (memory < Math.max(1, ocpus) || memory > maxMemory) {
                throw OciException.invalidParameter("shapeConfig.memoryInGBs must be between "
                        + Math.max(1, ocpus) + " and " + maxMemory + " for " + ocpus + " OCPUs of " + shape.name()
                        + ": " + memory);
            }
        }
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("ocpus", ocpus);
        config.put("memoryInGBs", memory);
        config.put("processorDescription", shape.processorDescription());
        config.put("networkingBandwidthInGbps", Math.min(ocpus * shape.bandwidthPerOcpuInGbps(),
                shape.maxBandwidthInGbps()));
        config.put("maxVnicAttachments", shape.flexible()
                ? (int) Math.min(Math.max(2, ocpus), shape.maxVnicAttachments()) : shape.maxVnicAttachments());
        config.put("gpus", 0);
        config.put("localDisks", 0);
        config.put("vcpus", (int) Math.ceil(ocpus * shape.vcpusPerOcpu()));
        return config;
    }

    private static double number(Map<String, Object> map, String key, double fallback) {
        Object value = map.get(key);
        if (value == null) {
            return fallback;
        }
        if (value instanceof Number n) {
            return n.doubleValue();
        }
        throw OciException.invalidParameter("shapeConfig." + key + " must be a number: " + value);
    }

    /** 60 base32 characters derived from {@code seed}, the length of a generated OCID's unique part. */
    private static String unique(String seed) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(seed.getBytes(StandardCharsets.UTF_8));
            String alphabet = "abcdefghijklmnopqrstuvwxyz234567";
            StringBuilder out = new StringBuilder("aaaaaaaa");
            int i = 0;
            while (out.length() < 60) {
                out.append(alphabet.charAt((digest[i % digest.length] & 0xFF) % 32));
                i++;
            }
            return out.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is always available", e);
        }
    }
}
