package io.floci.oci.services.database;

import io.floci.oci.core.common.OciException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The shapes, database versions and storage sizes a DB system can have, as OCI listed them on 2027-01-01. */
final class DbSystemCatalog {

    /** The only virtual machine shape ListDbSystemShapes returns, and the only one OCI launched when recorded. */
    static final String BASE_SHAPE = "VM.BaseDB.x86";
    static final String LVM = "LVM";
    private static final int ECPU_STEP = 4;
    private static final int MAX_ECPUS = 256;

    /** The shapes that count OCPUs, from Oracle's documentation. A fixed shape ends in its number of OCPUs. */
    private static final Pattern OCPU_SHAPE = Pattern.compile("VM\\.Standard[\\w.]*?\\.(?:Flex|([1-9]\\d?))");
    private static final Pattern VM_OR_BM = Pattern.compile("(?:VM|BM)\\..+");
    private static final List<Integer> LVM_SIZES =
            List.of(256, 512, 1024, 2048, 4096, 8192, 16384, 24576, 32768, 40960);

    /** What ListDbVersions returns without a shape, and the release it stands for where that was recorded. */
    private static final Map<String, String> MAJOR_VERSIONS = majorVersions();
    private static final List<String> LVM_VERSIONS =
            List.of("12.2.0.1", "19.0.0.0", "21.0.0.0", "26.0.0.0", "26.0.0.0.0");
    private static final List<String> SHAPE_VERSIONS = List.of("19.0.0.0", "19.31.0.0.0", "19.32.0.0.0",
            "19.33.0.0.0", "26.0.0.0.0", "23.26.2.0.0", "23.26.3.0.0", "23.26.4.0.0");
    private static final Set<String> SUPERSEDED =
            Set.of("19.31.0.0.0", "19.32.0.0.0", "23.26.2.0.0", "23.26.3.0.0");
    /** A release update of a version OCI offers, for a configuration that pins an older one. */
    private static final Pattern RELEASE_UPDATE = Pattern.compile("(?:18|19|21)\\.\\d{1,2}\\.0\\.0(?:\\.0)?"
            + "|23\\.\\d{1,2}\\.\\d{1,2}\\.0\\.0");

    private DbSystemCatalog() {
    }

    private static Map<String, String> majorVersions() {
        Map<String, String> versions = new LinkedHashMap<>();
        for (String version : List.of("11.2.0.4", "12.1.0.2", "12.2.0.1", "18.0.0.0")) {
            versions.put(version, version);
        }
        versions.put("19.0.0.0", "19.33.0.0.0");
        versions.put("21.0.0.0", "21.0.0.0");
        versions.put("26.0.0.0", "23.26.4.0.0");
        versions.put("26.0.0.0.0", "23.26.4.0.0");
        return versions;
    }

    // ── Shapes ─────────────────────────────────────────────────────────────────

    static boolean countsEcpus(String shape) {
        return BASE_SHAPE.equals(shape);
    }

    static void requireShape(String shape) {
        if (countsEcpus(shape) || OCPU_SHAPE.matcher(shape).matches()) {
            return;
        }
        if (VM_OR_BM.matcher(shape).matches() || shape.startsWith("Exadata") || shape.startsWith("ExaDb")) {
            throw OciException.invalidParameter("shape Invalid db system shape " + shape);
        }
        throw OciException.invalidParameter("Failed to locate db-sys-shape with customer visible name: " + shape);
    }

    /** The OCPUs of a fixed shape, such as 2 for VM.Standard2.2, or null for a flexible one. */
    static Integer fixedOcpus(String shape) {
        Matcher matcher = OCPU_SHAPE.matcher(shape);
        return matcher.matches() && matcher.group(1) != null ? Integer.valueOf(matcher.group(1)) : null;
    }

    static void requireEcpuCount(int count) {
        if (count % ECPU_STEP != 0) {
            throw OciException.invalidParameter(
                    "request.computeCount The compute count should be in multiples of " + ECPU_STEP + ".");
        }
        if (count > MAX_ECPUS) {
            throw OciException.invalidParameter(
                    "request.computeCount The compute count cannot be greater than " + MAX_ECPUS + ".");
        }
    }

    static Map<String, Object> shapeWire() {
        Map<String, Object> wire = new LinkedHashMap<>();
        wire.put("name", BASE_SHAPE);
        wire.put("shape", BASE_SHAPE);
        wire.put("shapeFamily", "VIRTUALMACHINE");
        wire.put("shapeType", "STANDARD_X86");
        wire.put("computeModel", "ECPU");
        wire.put("availableCoreCount", MAX_ECPUS);
        wire.put("availableCoreCountPerNode", MAX_ECPUS);
        wire.put("minimumCoreCount", ECPU_STEP);
        wire.put("minCoreCountPerNode", ECPU_STEP);
        wire.put("runtimeMinimumCoreCount", ECPU_STEP);
        wire.put("coreCountIncrement", ECPU_STEP);
        wire.put("minimumNodeCount", 1);
        wire.put("maximumNodeCount", 1);
        return wire;
    }

    // ── Storage ────────────────────────────────────────────────────────────────

    static void requireInitialSize(int sizeInGb, String storageManagement) {
        if (!LVM_SIZES.contains(sizeInGb)) {
            throw OciException.invalidParameter("Initial data storage size for DB options with StorageManagement"
                    + " having value of " + storageManagement + " must be one of " + LVM_SIZES);
        }
    }

    static void requireScaledSize(int sizeInGb, String storageManagement) {
        if (!LVM_SIZES.contains(sizeInGb)) {
            throw OciException.invalidParameter("Scale Data Size with StorageManagement DB options having value of "
                    + storageManagement + " must be one of " + LVM_SIZES + ".");
        }
    }

    /** The recovery storage that comes with {@code dataInGb}: recorded for 256, from Oracle's table otherwise. */
    static int recoverySize(int dataInGb) {
        return Math.max(LVM_SIZES.getFirst(), dataInGb / 4);
    }

    // ── Versions ───────────────────────────────────────────────────────────────

    /** The full version a DB home gets for the version a request asks for. */
    static String resolveVersion(String version) {
        String release = MAJOR_VERSIONS.get(version);
        if (release != null) {
            return release;
        }
        if (RELEASE_UPDATE.matcher(version).matches()) {
            return version;
        }
        throw OciException.invalidParameter("dbHome.dbVersion Invalid BaseDB version: " + version);
    }

    static List<Map<String, Object>> versionWires(boolean forShape, String storageManagement) {
        List<String> versions = forShape ? SHAPE_VERSIONS
                : LVM.equals(storageManagement) ? LVM_VERSIONS : List.copyOf(MAJOR_VERSIONS.keySet());
        List<Map<String, Object>> wires = new ArrayList<>();
        for (String version : versions) {
            Map<String, Object> wire = new LinkedHashMap<>();
            wire.put("version", version);
            wire.put("isLatestForMajorVersion", !SUPERSEDED.contains(version));
            wire.put("supportsPdb", !version.startsWith("11."));
            if (forShape) {
                wire.put("isOlderVersionAcknowledgmentRequired", SUPERSEDED.contains(version));
                wire.put("isPreviewDbVersion", false);
                wire.put("isUpgradeSupported", !MAJOR_VERSIONS.containsKey(version));
            }
            wires.add(wire);
        }
        return wires;
    }
}
