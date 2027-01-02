package io.floci.oci.services.database;

import io.floci.oci.core.common.Etags;
import io.floci.oci.core.common.NetworkClaims;
import io.floci.oci.core.common.NetworkReferences;
import io.floci.oci.core.common.OciException;
import io.floci.oci.services.database.model.StoredDataGuardAssociation;
import io.floci.oci.services.database.model.StoredDbSystem;
import io.floci.oci.services.database.model.StoredDbSystemPart;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Data Guard associations of Base Database databases (oci-go-sdk/database DatabaseClient). Creating one launches a
 * DB system with the standby database; a switchover, a failover and a reinstate change the roles. Nothing is
 * replicated, as no database runs. Each system stores its database's side, so every change stores both systems.
 *
 * <p>What a create needs and how it is refused was recorded from OCI, up to the standby's launch. The other rules
 * come from Oracle's Base Database guide and API reference, and their messages are inferred.
 */
@ApplicationScoped
public class DataGuardService {

    private static final String PRIMARY = "PRIMARY";
    private static final String STANDBY = "STANDBY";
    private static final String DISABLED_STANDBY = "DISABLED_STANDBY";
    private static final String ENTITY = "Data Guard Association";
    private static final String NEW_DB_SYSTEM = "NewDbSystem";
    private static final List<String> OTHER_CREATION_TYPES = List.of("ExistingDbSystem", "ExistingVmCluster");
    private static final List<String> PROTECTION_MODES =
            List.of("MAXIMUM_AVAILABILITY", "MAXIMUM_PERFORMANCE", "MAXIMUM_PROTECTION");
    private static final List<String> TRANSPORT_TYPES = List.of("SYNC", "ASYNC", "FASTSYNC");
    private static final Map<String, List<String>> TRANSPORTS = Map.of(
            "MAXIMUM_PERFORMANCE", List.of("ASYNC"),
            "MAXIMUM_AVAILABILITY", List.of("SYNC", "FASTSYNC"));
    private static final String ARM_SHAPE_PREFIX = "VM.Standard.A";

    private final DbSystemService systems;
    private final NetworkReferences networks;

    /** What an operation returns: the association as one database sees it, its etag and its work request. */
    public record Result(Map<String, Object> wire, String etag, String workRequestId) {
    }

    /** Both systems of an association. {@code own} is the one the request names. */
    private record Pair(StoredDbSystem own, StoredDbSystem peer) {
    }

    @Inject
    public DataGuardService(DbSystemService systems, Instance<NetworkReferences> networks) {
        this(systems, NetworkReferences.of(networks));
    }

    /** Constructor for tests. */
    DataGuardService(DbSystemService systems, NetworkReferences networks) {
        this.systems = systems;
        this.networks = networks;
    }

    // ── Create ─────────────────────────────────────────────────────────────────

    /** The subnet and NSGs are claimed from their check until the standby is stored. */
    public Result create(String databaseId, Map<String, Object> details) {
        try (NetworkClaims.Claim ignored = NetworkClaims.claim(DbSystemService.networkIds(details))) {
            return systems.exclusively(() -> createStandby(databaseId, details));
        }
    }

    private Result createStandby(String databaseId, Map<String, Object> details) {
        StoredDbSystem primary = systems.byDatabase(databaseId);
        requireCreationType(details);
        DbSystemService.requireState(primary.getDatabase().getLifecycleState(), DbSystemService.AVAILABLE,
                "Database", databaseId);
        String edition = (String) primary.getAttributes().get("databaseEdition");
        if ("STANDARD_EDITION".equals(edition)) {
            throw OciException.invalidParameter("Data Guard is not supported for databaseEdition STANDARD_EDITION.");
        }
        if (isLive(primary.getDataGuard())) {
            throw OciException.conflict("The Database with ID " + databaseId
                    + " already has a Data Guard association: " + primary.getDataGuard().getId());
        }
        DbSystemRequests.require(details, "databaseAdminPassword", "The database admin password");
        String mode = requiredChoice(details, "protectionMode", "The protection mode", PROTECTION_MODES);
        String transport = requiredChoice(details, "transportType", "The transport type", TRANSPORT_TYPES);
        boolean active = Boolean.TRUE.equals(flag(details, "isActiveDataGuardEnabled"));
        requireActiveEdition(active, edition);
        requireComputeModel(primary, details);
        requireTransport(mode, transport);
        for (String key : List.of("databaseSoftwareImageId", "sourceEncryptionKeyLocationDetails")) {
            if (details.get(key) != null) {
                throw OciException.notImplemented("floci-oci does not create a standby database with " + key);
            }
        }
        requireSameVcn(primary, DbSystemRequests.require(details, "subnetId", "subnetId"));

        StoredDbSystem standby = systems.build(standbyDetails(primary, details));
        String now = standby.getTimeCreated();
        primary.setDataGuard(side(standby.getId(), mode, transport, active, now));
        standby.setDataGuard(side(primary.getId(), mode, transport, active, now));
        primary.getDataGuard().setPeerAssociationId(standby.getDataGuard().getId());
        standby.getDataGuard().setPeerAssociationId(primary.getDataGuard().getId());
        setRoles(new Pair(primary, standby), PRIMARY, STANDBY);
        systems.save(primary);
        systems.save(standby);
        return result(new Pair(primary, standby), systems.record("Create Data Guard", "CREATED", primary, List.of(
                List.of("primaryDBSystem", "dbSystems", primary.getId()),
                entity(primary),
                List.of("standbyDBSystem", "standbyDBSystems", standby.getId()))));
    }

    private static void requireCreationType(Map<String, Object> details) {
        String creationType = DbSystemRequests.text(details, "creationType");
        if (creationType != null && OTHER_CREATION_TYPES.contains(creationType)) {
            throw OciException.notImplemented("floci-oci creates a standby database in a new DB system only, not with "
                    + "creationType " + creationType);
        }
        if (!NEW_DB_SYSTEM.equals(creationType)) {
            throw OciException.invalidParameter(
                    "Invalid typeId provided " + Objects.requireNonNullElse(creationType, ""));
        }
    }

    /** A launch can leave the model of an ECPU shape out, but a standby does not take it from its primary. */
    private static void requireComputeModel(StoredDbSystem primary, Map<String, Object> details) {
        String shape = shape(primary, details);
        if (DbSystemCatalog.countsEcpus(shape) && DbSystemRequests.text(details, "computeModel") == null) {
            throw OciException.invalidParameter("Invalid computeModel null for shape " + shape);
        }
    }

    private static String shape(StoredDbSystem primary, Map<String, Object> details) {
        String shape = DbSystemRequests.text(details, "shape");
        return shape == null ? (String) primary.getAttributes().get("shape") : shape;
    }

    private void requireSameVcn(StoredDbSystem primary, String subnetId) {
        String primaryVcn = networks.subnetVcnId((String) primary.getAttributes().get("subnetId"));
        String standbyVcn = networks.subnetVcnId(subnetId);
        if (primaryVcn != null && standbyVcn != null && !primaryVcn.equals(standbyVcn)) {
            throw OciException.invalidParameter(
                    "subnetId must be in the same VCN as the DB system of the primary database.");
        }
    }

    /** The launch of the standby: what the request names, and the rest as the primary has it. */
    private static Map<String, Object> standbyDetails(StoredDbSystem primary, Map<String, Object> request) {
        Map<String, Object> from = primary.getAttributes();
        Map<String, Object> details = new HashMap<>();
        for (String key : List.of("displayName", "subnetId", "nsgIds", "backupNetworkNsgIds", "hostname", "domain",
                "timeZone", "faultDomains", "privateIp", "dataCollectionOptions", "clusterPlacementGroupId",
                "subscriptionId", "computeModel", "computeCount", "cpuCoreCount")) {
            details.put(key, request.get(key));
        }
        details.put("availabilityDomain",
                DbSystemRequests.require(request, "availabilityDomain", "availabilityDomain"));
        details.put("compartmentId", primary.getCompartmentId());
        for (String key : List.of("nodeCount", "licenseModel", "storageVolumePerformanceMode")) {
            details.put(key, Objects.requireNonNullElse(request.get(key), from.get(key)));
        }
        for (String key : List.of("databaseEdition", "sshPublicKeys", "dbSystemOptions", "diskRedundancy",
                "dataStoragePercentage")) {
            details.put(key, from.get(key));
        }
        details.put("initialDataStorageSizeInGB", from.get("dataStorageSizeInGBs"));
        addShape(details, request, primary);
        details.put("freeformTags", request.get("dbSystemFreeformTags"));
        details.put("definedTags", request.get("dbSystemDefinedTags"));
        details.put("securityAttributes", request.get("dbSystemSecurityAttributes"));
        details.put("dbHome", dbHomeDetails(primary, request));
        return details;
    }

    /** The primary's shape when the request names none, with the primary's size when it names no size either. */
    private static void addShape(Map<String, Object> details, Map<String, Object> request, StoredDbSystem primary) {
        Map<String, Object> from = primary.getAttributes();
        String primaryShape = (String) from.get("shape");
        String shape = shape(primary, request);
        requireShapePair(shape, primaryShape);
        details.put("shape", shape);
        if (shape.equals(primaryShape) && request.get("computeCount") == null && request.get("cpuCoreCount") == null) {
            details.put("computeCount", from.get("computeCount"));
            details.put("cpuCoreCount", from.get("cpuCoreCount"));
        }
    }

    /** The two DB systems of an association are both of an Arm shape, or neither is. */
    static void requireShapePair(String shape, String peerShape) {
        if (shape.startsWith(ARM_SHAPE_PREFIX) != peerShape.startsWith(ARM_SHAPE_PREFIX)) {
            throw OciException.invalidParameter("shape " + shape + " does not support Data Guard with a DB system of "
                    + "shape " + peerShape);
        }
    }

    private static Map<String, Object> dbHomeDetails(StoredDbSystem primary, Map<String, Object> request) {
        Map<String, Object> from = primary.getDatabase().getAttributes();
        Map<String, Object> database = new LinkedHashMap<>();
        for (String key : List.of("dbName", "pdbName", "characterSet", "ncharacterSet", "dbWorkload", "kmsKeyId",
                "kmsKeyVersionId", "vaultId", "keyStoreId")) {
            database.put(key, from.get(key));
        }
        String uniqueName = DbSystemRequests.text(request, "peerDbUniqueName");
        if (uniqueName != null && uniqueName.equalsIgnoreCase((String) from.get("dbUniqueName"))) {
            throw OciException.invalidParameter("peerDbUniqueName must differ from the dbUniqueName of the primary "
                    + "database: " + uniqueName);
        }
        database.put("dbUniqueName", uniqueName);
        database.put("sidPrefix", Objects.requireNonNullElse(
                DbSystemRequests.text(request, "peerSidPrefix"), from.get("sidPrefix")));
        database.put("adminPassword", request.get("databaseAdminPassword"));
        database.put("freeformTags", request.get("databaseFreeformTags"));
        database.put("definedTags", request.get("databaseDefinedTags"));
        Map<String, Object> home = new LinkedHashMap<>();
        home.put("dbVersion", primary.getDbHome().getAttributes().get("dbVersion"));
        home.put("database", database);
        return home;
    }

    private StoredDataGuardAssociation side(String peerDbSystemId, String mode, String transport, boolean active,
                                            String now) {
        StoredDataGuardAssociation side = new StoredDataGuardAssociation();
        side.setId(systems.ocid("dgassociation"));
        side.setLifecycleState(DbSystemService.AVAILABLE);
        side.setPeerDbSystemId(peerDbSystemId);
        side.setProtectionMode(mode);
        side.setTransportType(transport);
        side.setActiveDataGuardEnabled(active);
        side.setTimeCreated(now);
        side.setEtag(Etags.newEtag());
        return side;
    }

    // ── Reads ──────────────────────────────────────────────────────────────────

    /** A terminated association is still returned, as TERMINATED, like the DB system that ended it. */
    public Result get(String databaseId, String associationId) {
        return systems.exclusively(() -> result(find(databaseId, associationId), null));
    }

    public List<Map<String, Object>> list(String databaseId) {
        return systems.exclusively(() -> {
            StoredDbSystem own = systems.byDatabase(databaseId);
            return own.getDataGuard() == null ? List.of() : List.of(result(pair(own), null).wire());
        });
    }

    // ── Changes ────────────────────────────────────────────────────────────────

    public Result update(String databaseId, String associationId, Map<String, Object> details, String ifMatch) {
        return systems.exclusively(() -> {
            Pair pair = changeable(databaseId, associationId, ifMatch);
            String password = DbSystemRequests.text(details, "databaseAdminPassword");
            if (password != null) {
                DbSystemRequests.requirePassword(password);
            }
            StoredDataGuardAssociation side = pair.own().getDataGuard();
            String mode = Objects.requireNonNullElse(
                    DbSystemRequests.choice(details, "protectionMode", PROTECTION_MODES), side.getProtectionMode());
            String transport = Objects.requireNonNullElse(
                    DbSystemRequests.choice(details, "transportType", TRANSPORT_TYPES), side.getTransportType());
            requireTransport(mode, transport);
            boolean active = Objects.requireNonNullElse(
                    flag(details, "isActiveDataGuardEnabled"), side.isActiveDataGuardEnabled());
            requireActiveEdition(active, (String) pair.own().getAttributes().get("databaseEdition"));
            return change(pair, "Update Data Guard Association", () -> {
                for (StoredDataGuardAssociation changed
                        : List.of(pair.own().getDataGuard(), pair.peer().getDataGuard())) {
                    changed.setProtectionMode(mode);
                    changed.setTransportType(transport);
                    changed.setActiveDataGuardEnabled(active);
                }
            });
        });
    }

    /**
     * Reverses the roles. Oracle's API reference describes the request on the primary and the guide on the standby,
     * so either database can be named.
     */
    public Result switchover(String databaseId, String associationId, Map<String, Object> details, String ifMatch) {
        return systems.exclusively(() -> {
            Pair pair = changeable(databaseId, associationId, ifMatch);
            requireAdminPassword(details);
            if (hasRole(pair.own(), DISABLED_STANDBY)
                    || DISABLED_STANDBY.equals(pair.own().getDataGuard().getPeerRole())) {
                throw OciException.incorrectState("A switchover needs a standby database that is not disabled. "
                        + "Reinstate the standby database first.");
            }
            return change(pair, "Switchover Data Guard Association",
                    () -> setRoles(pair, pair.peer().getDataGuard().getRole(), pair.own().getDataGuard().getRole()));
        });
    }

    /** The standby named by {@code databaseId} becomes the primary, and the old primary a disabled standby. */
    public Result failover(String databaseId, String associationId, Map<String, Object> details, String ifMatch) {
        return systems.exclusively(() -> {
            Pair pair = changeable(databaseId, associationId, ifMatch);
            requireAdminPassword(details);
            requireRole(pair.own(), STANDBY, "failover");
            return change(pair, "Failover Data Guard Association",
                    () -> setRoles(pair, PRIMARY, DISABLED_STANDBY));
        });
    }

    /** The disabled standby named by {@code databaseId} becomes a standby again. */
    public Result reinstate(String databaseId, String associationId, Map<String, Object> details, String ifMatch) {
        return systems.exclusively(() -> {
            Pair pair = changeable(databaseId, associationId, ifMatch);
            requireAdminPassword(details);
            requireRole(pair.own(), DISABLED_STANDBY, "reinstate");
            return change(pair, "Reinstate Data Guard Association", () -> setRoles(pair, STANDBY, PRIMARY));
        });
    }

    private static void setRoles(Pair pair, String own, String peer) {
        pair.own().getDataGuard().setRole(own);
        pair.own().getDataGuard().setPeerRole(peer);
        pair.peer().getDataGuard().setRole(peer);
        pair.peer().getDataGuard().setPeerRole(own);
    }

    private Result change(Pair pair, String operation, Runnable change) {
        change.run();
        for (StoredDbSystem system : List.of(pair.own(), pair.peer())) {
            system.getDataGuard().setEtag(Etags.newEtag());
            systems.save(system);
        }
        return result(pair, systems.record(operation, "UPDATED", pair.own(),
                List.of(entity(pair.own()), entity(pair.peer()))));
    }

    // ── Termination ────────────────────────────────────────────────────────────

    static boolean isLive(StoredDataGuardAssociation side) {
        return side != null && DbSystemService.AVAILABLE.equals(side.getLifecycleState());
    }

    /** Oracle: the DB system with the standby is terminated first, which ends the association. */
    static void requireNoStandby(StoredDbSystem system) {
        if (isLive(system.getDataGuard()) && hasRole(system, PRIMARY)) {
            throw OciException.conflict("The DB System with ID " + system.getId() + " has the primary database of a "
                    + "Data Guard association. Terminate the DB System with the standby database first: "
                    + system.getDataGuard().getPeerDbSystemId());
        }
    }

    // ── Helpers ────────────────────────────────────────────────────────────────

    private Pair find(String databaseId, String associationId) {
        StoredDbSystem own = systems.byDatabase(databaseId);
        if (own.getDataGuard() == null || !own.getDataGuard().getId().equals(associationId)) {
            throw OciException.notAuthorizedOrNotFound(
                    "Authorization failed or requested resource not found: " + associationId);
        }
        return pair(own);
    }

    private Pair pair(StoredDbSystem own) {
        return new Pair(own, systems.get(own.getDataGuard().getPeerDbSystemId()));
    }

    private Pair changeable(String databaseId, String associationId, String ifMatch) {
        Pair pair = find(databaseId, associationId);
        StoredDataGuardAssociation side = pair.own().getDataGuard();
        DbSystemService.requireEtag(ifMatch, side.getEtag(), ENTITY, associationId);
        DbSystemService.requireState(side.getLifecycleState(), DbSystemService.AVAILABLE, ENTITY, associationId);
        return pair;
    }

    private static Result result(Pair pair, String workRequestId) {
        return new Result(StoredDataGuardAssociation.toWire(pair.own(), pair.peer()),
                pair.own().getDataGuard().getEtag(), workRequestId);
    }

    private static boolean hasRole(StoredDbSystem system, String role) {
        return role.equals(system.getDataGuard().getRole());
    }

    private static void requireRole(StoredDbSystem system, String role, String operation) {
        if (!hasRole(system, role)) {
            throw OciException.incorrectState("A " + operation + " needs a database with the role " + role
                    + ". The Database with ID " + system.getDatabase().getId() + " has the role "
                    + system.getDataGuard().getRole() + ".");
        }
    }

    private static void requireTransport(String mode, String transport) {
        List<String> allowed = TRANSPORTS.get(mode);
        if (allowed == null) {
            throw OciException.invalidParameter("protectionMode " + mode + " is not supported.");
        }
        if (!allowed.contains(transport)) {
            throw OciException.invalidParameter("transportType " + transport + " is not valid for protectionMode "
                    + mode + ". It must be one of " + allowed + ".");
        }
    }

    private static void requireActiveEdition(boolean active, String edition) {
        if (active && !DbSystemService.EXTREME_PERFORMANCE.equals(edition)) {
            throw OciException.invalidParameter("You are attempting to use a feature not currently enabled for the "
                    + "shape category VIRTUALMACHINE.");
        }
    }

    private static void requireAdminPassword(Map<String, Object> details) {
        DbSystemRequests.requirePassword(
                DbSystemRequests.require(details, "databaseAdminPassword", "The database admin password"));
    }

    private static String requiredChoice(Map<String, Object> details, String key, String subject,
                                         List<String> allowed) {
        DbSystemRequests.require(details, key, subject);
        return DbSystemRequests.choice(details, key, allowed);
    }

    private static Boolean flag(Map<String, Object> details, String key) {
        Object value = details.get(key);
        if (value != null && !(value instanceof Boolean)) {
            throw DbSystemRequests.badJson();
        }
        return (Boolean) value;
    }

    private static List<String> entity(StoredDbSystem system) {
        String databaseId = system.getDatabase().getId();
        return List.of("dataGuardAssociation", "databases/" + databaseId + "/dataGuardAssociations",
                system.getDataGuard().getId());
    }
}
