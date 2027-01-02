package io.floci.oci.services.database;

import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageFactory;
import io.floci.oci.core.common.CompartmentUsage;
import io.floci.oci.core.common.Etags;
import io.floci.oci.core.common.NetworkClaims;
import io.floci.oci.core.common.NetworkReferences;
import io.floci.oci.core.common.NetworkUsage;
import io.floci.oci.core.common.OciContext;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.common.Ocids;
import io.floci.oci.core.common.Timestamps;
import io.floci.oci.core.storage.TenancyAwareStorageBackend;
import io.floci.oci.core.workrequest.StoredWorkRequest;
import io.floci.oci.core.workrequest.WorkRequestService;
import io.floci.oci.services.database.model.StoredDataGuardAssociation;
import io.floci.oci.services.database.model.StoredDbSystem;
import io.floci.oci.services.database.model.StoredDbSystemPart;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Base Database DB systems (oci-go-sdk/database DatabaseClient) with the DB home, database and nodes each is launched
 * with. Only the management plane: no Oracle Database runs, so nothing listens behind a connection string. Every
 * operation is complete when it answers, where OCI takes up to an hour. The answers were recorded from OCI on
 * 2027-01-01 unless a comment says otherwise.
 */
@ApplicationScoped
public class DbSystemService implements Resettable, CompartmentUsage, NetworkUsage {

    static final String AVAILABLE = "AVAILABLE";
    private static final String STOPPED = "STOPPED";
    private static final String TERMINATED = "TERMINATED";
    private static final int MAX_NODES = 2;
    static final String EXTREME_PERFORMANCE = "ENTERPRISE_EDITION_EXTREME_PERFORMANCE";
    private static final List<String> EDITIONS = List.of("STANDARD_EDITION", "ENTERPRISE_EDITION",
            "ENTERPRISE_EDITION_HIGH_PERFORMANCE", EXTREME_PERFORMANCE, "ENTERPRISE_EDITION_DEVELOPER");
    private static final List<String> LICENSE_MODELS = List.of("LICENSE_INCLUDED", "BRING_YOUR_OWN_LICENSE");
    private static final List<String> COMPUTE_MODELS = List.of("ECPU", "OCPU");
    private static final List<String> STORAGE_MANAGEMENT = List.of("ASM", DbSystemCatalog.LVM);
    private static final List<String> VOLUME_PERFORMANCE = List.of("BALANCED", "HIGH_PERFORMANCE");
    private static final Set<String> OTHER_SOURCES = Set.of("DATABASE", "DB_BACKUP", "DB_SYSTEM", "DATAGUARD");
    private static final Set<String> SYSTEM_STATES = Set.of("PROVISIONING", AVAILABLE, "UPDATING", "TERMINATING",
            TERMINATED, "FAILED", "MIGRATED", "MAINTENANCE_IN_PROGRESS", "NEEDS_ATTENTION", "UPGRADING");
    private static final Set<String> SORT_ORDERS = Set.of("ASC", "DESC");
    private static final Set<String> NODE_ACTIONS = Set.of("start", "stop", "reset", "softreset");
    private static final int LISTENER_PORT = 1521;
    private static final DateTimeFormatter NAME_STAMP =
            DateTimeFormatter.ofPattern("yyyyMMddHHmmss").withZone(ZoneOffset.UTC);

    private final StorageBackend<String, StoredDbSystem> systems;
    private final WorkRequestService workRequests;
    private final OciContext ociContext;
    private final NetworkReferences networks;
    private final Clock clock;

    /** What a mutation returns: the system, and its work request or null when OCI starts none. */
    public record Result(StoredDbSystem system, String workRequestId) {
    }

    /** The filters and order the list operations share. {@code sortBy} is the one the caller allows. */
    public record ListFilter(String lifecycleState, String name, String sortBy, String sortOrder) {
    }

    @Inject
    public DbSystemService(StorageFactory storageFactory, WorkRequestService workRequests, OciContext ociContext,
                           Instance<NetworkReferences> networks) {
        this(storageFactory.create(AutonomousDatabaseService.SERVICE, "database-db-systems.json",
                        new TypeReference<Map<String, StoredDbSystem>>() {}),
                workRequests, ociContext, NetworkReferences.of(networks), Clock.systemUTC());
    }

    /** Storage-injecting constructor for tests. */
    DbSystemService(StorageBackend<String, StoredDbSystem> systems, WorkRequestService workRequests,
                    OciContext ociContext, NetworkReferences networks, Clock clock) {
        this.systems = systems;
        this.workRequests = workRequests;
        this.ociContext = ociContext;
        this.networks = networks;
        this.clock = clock;
    }

    @Override
    public synchronized void clear() {
        systems.clear();
    }

    @Override
    public List<String> resourcesIn(String tenancyId, String compartmentId) {
        return TenancyAwareStorageBackend.scanTenancy(systems, tenancyId).stream()
                .filter(system -> compartmentId.equals(system.getCompartmentId()))
                .filter(system -> !TERMINATED.equals(system.getLifecycleState()))
                .map(system -> "DB system " + system.getId())
                .toList();
    }

    @Override
    public List<String> resourcesUsing(String networkId) {
        return NetworkUsage.using(systems.scan(k -> true), networkId, StoredDbSystem::getLifecycleState,
                system -> networkIds(system.getAttributes()), system -> "DB system " + system.getId()).toList();
    }

    static Set<String> networkIds(Map<String, Object> body) {
        return NetworkUsage.ids(body.get("subnetId"), body.get("backupSubnetId"), body.get("nsgIds"),
                body.get("backupNetworkNsgIds"));
    }

    // ── Launch ─────────────────────────────────────────────────────────────────

    /** The subnets and NSGs are claimed from their check until the system is stored. */
    public Result launch(Map<String, Object> details) {
        try (NetworkClaims.Claim ignored = NetworkClaims.claim(networkIds(details))) {
            return launchSystem(details);
        }
    }

    private synchronized Result launchSystem(Map<String, Object> details) {
        StoredDbSystem system = build(details);
        save(system);
        return new Result(new StoredDbSystem(system), record("Create DB System", "CREATED", system, everything(system)));
    }

    /** A new system with everything in it, its VNICs attached. The caller stores it. */
    synchronized StoredDbSystem build(Map<String, Object> details) {
        // OCI ignores a source it does not know and launches a new system.
        if (OTHER_SOURCES.contains(String.valueOf(details.get("source")))) {
            throw OciException.notImplemented("floci-oci launches DB systems with a new database only, not from source "
                    + details.get("source"));
        }
        String subnetId = DbSystemRequests.require(details, "subnetId", "subnetId");
        String shape = DbSystemRequests.require(details, "shape", "shape");
        String hostname = DbSystemRequests.hostname(details);
        String edition = edition(details);
        DbSystemCatalog.requireShape(shape);
        Map<String, Object> attributes = new LinkedHashMap<>();
        attributes.put("availabilityDomain", DbSystemRequests.text(details, "availabilityDomain"));
        attributes.put("subnetId", subnetId);
        attributes.put("shape", shape);
        attributes.put("hostname", hostname);
        attributes.put("databaseEdition", edition);
        attributes.put("sshPublicKeys", DbSystemRequests.sshPublicKeys(details));
        int nodeCount = orDefault(DbSystemRequests.count(details, "nodeCount"), 1);
        if (nodeCount > 1 && !EXTREME_PERFORMANCE.equals(edition)) {
            throw OciException.invalidParameter(
                    "The database software edition must be Enterprise Edition - Extreme Performance.");
        }
        if (nodeCount > MAX_NODES) {
            throw OciException.invalidParameter("nodeCount must be 1 or 2.");
        }
        attributes.put("nodeCount", nodeCount);
        addCompute(attributes, details);
        addStorage(attributes, details);
        addOptions(attributes, details, nodeCount);

        Map<String, Object> homeDetails = DbSystemRequests.object(details, "dbHome");
        if (homeDetails == null) {
            throw OciException.invalidParameter("The database home cannot be null.");
        }
        Map<String, Object> databaseDetails = DbSystemRequests.object(homeDetails, "database");
        if (databaseDetails == null) {
            throw OciException.invalidParameter("The database cannot be null.");
        }
        Instant now = clock.instant();
        StoredDbSystemPart home = dbHome(homeDetails, now);
        StoredDbSystemPart database = database(databaseDetails, now);

        networks.requireSubnet(subnetId);
        networks.requireSubnet(DbSystemRequests.text(details, "backupSubnetId"));
        networks.requireNsgs(DbSystemRequests.texts(details, "nsgIds"));
        networks.requireNsgs(DbSystemRequests.texts(details, "backupNetworkNsgIds"));
        String subnetDomain = networks.subnetDomainName(subnetId);
        attributes.put("domain", subnetDomain != null ? subnetDomain : DbSystemRequests.text(details, "domain"));

        StoredDbSystem system = new StoredDbSystem();
        system.setId(ocid("dbsystem"));
        system.setCompartmentId(DbSystemRequests.text(details, "compartmentId"));
        system.setDisplayName(orDefault(DbSystemRequests.text(details, "displayName"),
                "dbsystem" + NAME_STAMP.format(now)));
        system.setLifecycleState(AVAILABLE);
        system.setTimeCreated(now.toString());
        system.setEtag(Etags.newEtag());
        system.setAttributes(attributes);
        system.setDbHome(home);
        system.setDatabase(database);
        addNodes(system, details, now);
        addConnectionStrings(system);
        return system;
    }

    /** OCI answers 500 InternalError when the edition is missing; this names the field instead. */
    private static String edition(Map<String, Object> details) {
        String edition = DbSystemRequests.require(details, "databaseEdition", "databaseEdition");
        if (!EDITIONS.contains(edition)) {
            throw OciException.invalidParameter("databaseEdition must be one of " + EDITIONS + ".");
        }
        return edition;
    }

    private static void addCompute(Map<String, Object> attributes, Map<String, Object> details) {
        String shape = (String) attributes.get("shape");
        String model = DbSystemRequests.choice(details, "computeModel", COMPUTE_MODELS);
        Integer computeCount = DbSystemRequests.count(details, "computeCount");
        Integer cores = DbSystemRequests.count(details, "cpuCoreCount");
        if (DbSystemCatalog.countsEcpus(shape)) {
            if (computeCount == null) {
                throw DbSystemRequests.cannotParse();
            }
            requireEcpuModel(shape, orDefault(model, "ECPU"));
            setEcpus(attributes, computeCount);
            return;
        }
        // Not recorded: OCI no longer launches these shapes in the tenancy the answers come from.
        attributes.put("computeModel", "OCPU");
        Integer fixed = DbSystemCatalog.fixedOcpus(shape);
        attributes.put("cpuCoreCount", fixed != null ? fixed : orDefault(cores, orDefault(computeCount, 1)));
    }

    private static void requireEcpuModel(String shape, String model) {
        if (!"ECPU".equals(model)) {
            throw OciException.invalidParameter("Invalid computeModel " + model + " for shape " + shape);
        }
    }

    private static void setEcpus(Map<String, Object> attributes, int ecpus) {
        DbSystemCatalog.requireEcpuCount(ecpus);
        attributes.put("computeModel", "ECPU");
        attributes.put("computeCount", ecpus);
        attributes.put("cpuCoreCount", ecpus / 4);
        attributes.put("memorySizeInGBs", ecpus * 2);
    }

    private static void addStorage(Map<String, Object> attributes, Map<String, Object> details) {
        Map<String, Object> options = DbSystemRequests.object(details, "dbSystemOptions");
        String management = options == null ? null
                : DbSystemRequests.choice(options, "storageManagement", STORAGE_MANAGEMENT);
        management = orDefault(management, "ASM");
        int size = orDefault(DbSystemRequests.count(details, "initialDataStorageSizeInGB"), 256);
        DbSystemCatalog.requireInitialSize(size, management);
        attributes.put("dbSystemOptions", Map.of("storageManagement", management));
        attributes.put("dataStorageSizeInGBs", size);
        attributes.put("recoStorageSizeInGB", DbSystemCatalog.recoverySize(size));
        attributes.put("dataStoragePercentage",
                orDefault(DbSystemRequests.count(details, "dataStoragePercentage"), 80));
        attributes.put("storageVolumePerformanceMode", orDefault(
                DbSystemRequests.choice(details, "storageVolumePerformanceMode", VOLUME_PERFORMANCE),
                "HIGH_PERFORMANCE"));
        attributes.put("diskRedundancy", orDefault(
                DbSystemRequests.choice(details, "diskRedundancy", List.of("HIGH", "NORMAL")), "HIGH"));
    }

    private static void addOptions(Map<String, Object> attributes, Map<String, Object> details, int nodeCount) {
        attributes.put("licenseModel", orDefault(
                DbSystemRequests.choice(details, "licenseModel", LICENSE_MODELS), "LICENSE_INCLUDED"));
        attributes.put("faultDomains", orDefault(DbSystemRequests.texts(details, "faultDomains"),
                nodeCount > 1 ? List.of("FAULT-DOMAIN-1", "FAULT-DOMAIN-2") : List.of("FAULT-DOMAIN-1")));
        attributes.put("timeZone", orDefault(DbSystemRequests.text(details, "timeZone"), "UTC"));
        attributes.put("listenerPort", LISTENER_PORT);
        for (String key : List.of("backupSubnetId", "clusterName", "kmsKeyId", "clusterPlacementGroupId",
                "subscriptionId")) {
            attributes.put(key, DbSystemRequests.text(details, key));
        }
        attributes.put("nsgIds", DbSystemRequests.texts(details, "nsgIds"));
        attributes.put("backupNetworkNsgIds", DbSystemRequests.texts(details, "backupNetworkNsgIds"));
        Map<String, Object> collection = new LinkedHashMap<>();
        collection.put("isDiagnosticsEventsEnabled", false);
        collection.put("isHealthMonitoringEnabled", false);
        collection.put("isIncidentLogsEnabled", false);
        collection.putAll(orDefault(DbSystemRequests.object(details, "dataCollectionOptions"), Map.of()));
        attributes.put("dataCollectionOptions", collection);
        attributes.put("maintenanceWindow", DbSystemRequests.object(details, "maintenanceWindowDetails"));
        addTags(attributes, details);
        attributes.put("securityAttributes",
                orDefault(DbSystemRequests.namespaced(details, "securityAttributes"), new LinkedHashMap<>()));
    }

    private static void addTags(Map<String, Object> attributes, Map<String, Object> details) {
        attributes.put("freeformTags", orDefault(DbSystemRequests.freeformTags(details), new LinkedHashMap<>()));
        attributes.put("definedTags",
                orDefault(DbSystemRequests.namespaced(details, "definedTags"), new LinkedHashMap<>()));
    }

    private StoredDbSystemPart dbHome(Map<String, Object> details, Instant now) {
        String version = DbSystemCatalog.resolveVersion(
                DbSystemRequests.require(details, "dbVersion", "The database version"));
        StoredDbSystemPart home = part("dbhome", now);
        Map<String, Object> attributes = home.getAttributes();
        attributes.put("displayName", orDefault(DbSystemRequests.text(details, "displayName"),
                "dbhome" + NAME_STAMP.format(now)));
        attributes.put("dbVersion", version);
        attributes.put("dbHomeLocation", "/u01/app/oracle/product/" + version.substring(0, version.indexOf('.'))
                + ".0.0/dbhome_1");
        attributes.put("isUnifiedAuditingEnabled", Boolean.TRUE.equals(details.get("isUnifiedAuditingEnabled")));
        addTags(attributes, details);
        return home;
    }

    /** The admin password is checked and then dropped: it is neither stored nor returned. */
    private StoredDbSystemPart database(Map<String, Object> details, Instant now) {
        String dbName = DbSystemRequests.dbName(details);
        DbSystemRequests.requirePassword(
                DbSystemRequests.require(details, "adminPassword", "The database admin password"));
        StoredDbSystemPart database = part("database", now);
        String suffix = database.getId().substring(database.getId().length() - 3);
        Map<String, Object> attributes = database.getAttributes();
        attributes.put("dbName", dbName);
        attributes.put("dbUniqueName", orDefault(DbSystemRequests.text(details, "dbUniqueName"),
                dbName + "_" + suffix + "_" + ociContext.regionCode()));
        attributes.put("pdbName", DbSystemRequests.text(details, "pdbName"));
        attributes.put("sidPrefix", orDefault(DbSystemRequests.text(details, "sidPrefix"), dbName));
        attributes.put("characterSet", orDefault(DbSystemRequests.text(details, "characterSet"), "AL32UTF8"));
        attributes.put("ncharacterSet", orDefault(DbSystemRequests.text(details, "ncharacterSet"), "AL16UTF16"));
        attributes.put("dbWorkload",
                orDefault(DbSystemRequests.choice(details, "dbWorkload", List.of("OLTP", "DSS")), "OLTP"));
        attributes.put("homeType", "CUSTOMER_MANAGED");
        attributes.put("isCdb", true);
        for (String key : List.of("kmsKeyId", "kmsKeyVersionId", "vaultId", "keyStoreId")) {
            attributes.put(key, DbSystemRequests.text(details, key));
        }
        attributes.put("dbBackupConfig", DbSystemRequests.object(details, "dbBackupConfig"));
        addTags(attributes, details);
        return database;
    }

    private StoredDbSystemPart part(String type, Instant now) {
        StoredDbSystemPart part = new StoredDbSystemPart();
        part.setId(ocid(type));
        part.setLifecycleState(AVAILABLE);
        part.setTimeCreated(now.toString());
        part.setEtag(Etags.newEtag());
        return part;
    }

    /** Each node has a VNIC on the client subnet, so Networking keeps the subnet while the system exists. */
    private void addNodes(StoredDbSystem system, Map<String, Object> details, Instant now) {
        List<StoredDbSystemPart> nodes = new ArrayList<>();
        try {
            addNodes(system, details, now, nodes);
        } catch (RuntimeException e) {
            // Nothing refers to the VNICs of a launch that fails, so nothing could delete them later.
            detachVnics(nodes);
            throw e;
        }
        system.setNodes(nodes);
    }

    private void addNodes(StoredDbSystem system, Map<String, Object> details, Instant now,
                          List<StoredDbSystemPart> nodes) {
        Map<String, Object> attributes = system.getAttributes();
        int nodeCount = (Integer) attributes.get("nodeCount");
        List<?> faultDomains = (List<?>) attributes.get("faultDomains");
        for (int i = 0; i < nodeCount; i++) {
            String hostname = attributes.get("hostname") + (nodeCount > 1 ? String.valueOf(i + 1) : "");
            String vnicId = networks.attachVnic(new NetworkReferences.VnicRequest(system.getId(),
                    system.getCompartmentId(), (String) attributes.get("availabilityDomain"),
                    (String) attributes.get("subnetId"), hostname, hostname,
                    DbSystemRequests.texts(attributes, "nsgIds"), null,
                    i == 0 ? DbSystemRequests.text(details, "privateIp") : null, true, false, Map.of(), Map.of()));
            StoredDbSystemPart node = part("dbnode", now);
            node.getAttributes().put("hostname", hostname);
            node.getAttributes().put("vnicId", vnicId);
            node.getAttributes().put("hostIpId", networks.primaryPrivateIpId(vnicId));
            node.getAttributes().put("faultDomain",
                    faultDomains.isEmpty() ? null : faultDomains.get(i % faultDomains.size()));
            node.getAttributes().put("cpuCoreCount", attributes.get("cpuCoreCount"));
            node.getAttributes().put("softwareStorageSizeInGB", 200);
            nodes.add(node);
        }
    }

    private void detachVnics(List<StoredDbSystemPart> nodes) {
        nodes.forEach(node -> networks.detachVnic((String) node.getAttributes().get("vnicId")));
    }

    private void addConnectionStrings(StoredDbSystem system) {
        Map<String, Object> attributes = system.getDatabase().getAttributes();
        String domain = (String) system.getAttributes().get("domain");
        String suffix = domain == null ? "" : "." + domain;
        String service = attributes.get("dbUniqueName") + suffix;
        String host = system.getAttributes().get("hostname") + suffix;
        if (system.getNodes().size() > 1) {
            // Clients reach a cluster by its Single Client Access Name. Its form is inferred.
            host = system.getAttributes().get("hostname") + "-scan" + suffix;
            system.getAttributes().put("scanDnsName", host);
        }
        String byName = host + ":" + LISTENER_PORT + "/" + service;
        Map<String, Object> strings = new LinkedHashMap<>();
        strings.put("cdbDefault", byName);
        String address = networks.vnicPrivateIp((String) system.getNodes().getFirst().getAttributes().get("vnicId"));
        if (address != null) {
            strings.put("cdbIpDefault", "(DESCRIPTION=(CONNECT_TIMEOUT=5)(TRANSPORT_CONNECT_TIMEOUT=3)(RETRY_COUNT=3)"
                    + "(ADDRESS_LIST=(LOAD_BALANCE=on)(ADDRESS=(PROTOCOL=TCP)(HOST=" + address + ")(PORT="
                    + LISTENER_PORT + ")))(CONNECT_DATA=(SERVICE_NAME=" + service + ")))");
        }
        strings.put("allConnectionStrings", new LinkedHashMap<>(strings));
        attributes.put("connectionStrings", strings);
    }

    // ── Reads ──────────────────────────────────────────────────────────────────

    /** A terminated system is still returned, as TERMINATED: Terraform polls it to see the delete finish. */
    public synchronized StoredDbSystem get(String dbSystemId) {
        return new StoredDbSystem(find(dbSystemId, system -> system.getId().equals(dbSystemId)));
    }

    public synchronized StoredDbSystem byDbHome(String dbHomeId) {
        return new StoredDbSystem(find(dbHomeId, system -> system.getDbHome().getId().equals(dbHomeId)));
    }

    public synchronized StoredDbSystem byDatabase(String databaseId) {
        return new StoredDbSystem(find(databaseId, system -> system.getDatabase().getId().equals(databaseId)));
    }

    public synchronized StoredDbSystem byNode(String dbNodeId) {
        return new StoredDbSystem(find(dbNodeId, system -> node(system, dbNodeId) != null));
    }

    static StoredDbSystemPart node(StoredDbSystem system, String dbNodeId) {
        return system.getNodes().stream().filter(node -> node.getId().equals(dbNodeId)).findFirst().orElse(null);
    }

    public synchronized List<Map<String, Object>> list(String compartmentId, String availabilityDomain,
                                                       ListFilter filter) {
        if (filter.lifecycleState() != null && !SYSTEM_STATES.contains(filter.lifecycleState())) {
            throw OciException.invalidParameter("listDbSystemsFilterByLifecycleStateQueryParam "
                    + filter.lifecycleState() + " is not valid");
        }
        return sorted(in(compartmentId).stream()
                .filter(system -> availabilityDomain == null
                        || availabilityDomain.equals(system.getAttributes().get("availabilityDomain")))
                .map(StoredDbSystem::toWire).toList(), filter, "ListDbSystems", "displayName");
    }

    public synchronized List<Map<String, Object>> listDbHomes(String compartmentId, String dbSystemId,
                                                              String dbVersion, ListFilter filter) {
        return sorted(in(compartmentId).stream()
                .filter(system -> dbSystemId == null || dbSystemId.equals(system.getId()))
                .map(StoredDbSystem::dbHomeWire)
                .filter(home -> dbVersion == null || dbVersion.equals(home.get("dbVersion")))
                .toList(), filter, "ListDbHomes", "displayName");
    }

    public synchronized List<Map<String, Object>> listDatabases(String compartmentId, String dbHomeId,
                                                                String systemId, ListFilter filter) {
        return sorted(in(compartmentId).stream()
                .filter(system -> dbHomeId == null || dbHomeId.equals(system.getDbHome().getId()))
                .filter(system -> systemId == null || systemId.equals(system.getId()))
                .map(StoredDbSystem::databaseWire).toList(), filter, "ListDatabases", "dbName");
    }

    public synchronized List<Map<String, Object>> listNodes(String compartmentId, String dbSystemId,
                                                            ListFilter filter) {
        return sorted(in(compartmentId).stream()
                .filter(system -> dbSystemId == null || dbSystemId.equals(system.getId()))
                .flatMap(system -> system.getNodes().stream().map(node -> node.toWire(system.getId())))
                .toList(), filter, "ListDbNodes", "hostname");
    }

    private List<StoredDbSystem> in(String compartmentId) {
        return systems.scan(k -> true).stream()
                .filter(system -> compartmentId.equals(system.getCompartmentId())).toList();
    }

    /**
     * Filters by state and name, both as OCI does without regard to the case of the name, and sorts. TIMECREATED
     * sorts newest first and the name alphabetically, upper case first, unless {@code sortOrder} says otherwise, as
     * the SDK documents.
     */
    private static List<Map<String, Object>> sorted(List<Map<String, Object>> wires, ListFilter filter,
                                                    String operation, String nameKey) {
        String byNameValue = nameKey.toUpperCase(Locale.ROOT);
        if (filter.sortBy() != null && !filter.sortBy().equals("TIMECREATED")
                && !filter.sortBy().equals(byNameValue)) {
            throw OciException.invalidParameter(operation + "SortByQueryParam " + filter.sortBy() + " is not valid");
        }
        if (filter.sortOrder() != null && !SORT_ORDERS.contains(filter.sortOrder())) {
            throw OciException.invalidParameter("SortOrderQueryParam " + filter.sortOrder() + " is not valid");
        }
        boolean byName = byNameValue.equals(filter.sortBy());
        Function<Map<String, Object>, String> name = wire -> String.valueOf(wire.get(nameKey));
        Comparator<Map<String, Object>> order = byName ? Comparator.comparing(name)
                : Timestamps.byTime(wire -> (String) wire.get("timeCreated"));
        order = order.thenComparing(wire -> (String) wire.get("id"));
        if (filter.sortOrder() != null ? "DESC".equals(filter.sortOrder()) : !byName) {
            order = order.reversed();
        }
        return wires.stream()
                .filter(wire -> filter.lifecycleState() == null
                        || filter.lifecycleState().equals(wire.get("lifecycleState")))
                .filter(wire -> filter.name() == null || filter.name().equalsIgnoreCase(name.apply(wire)))
                .sorted(order)
                .toList();
    }

    // ── Changes ────────────────────────────────────────────────────────────────

    /** The NSGs are claimed from their check until the update is stored. */
    public Result update(String dbSystemId, Map<String, Object> details, String ifMatch) {
        try (NetworkClaims.Claim ignored = NetworkClaims.claim(networkIds(details))) {
            return updateSystem(dbSystemId, details, ifMatch);
        }
    }

    private synchronized Result updateSystem(String dbSystemId, Map<String, Object> details, String ifMatch) {
        StoredDbSystem system = changeable(dbSystemId, ifMatch);
        if (details.get("version") != null) {
            throw OciException.notImplemented("floci-oci does not patch DB systems");
        }
        Map<String, Object> attributes = system.getAttributes();
        Map<String, Object> before = new LinkedHashMap<>(attributes);
        if (details.isEmpty()) {
            return new Result(system, null);
        }
        requirePeerShape(system, DbSystemRequests.text(details, "shape"));
        resize(attributes, details);
        boolean scaled = scaleStorage(attributes, details);
        putIfSent(attributes, "sshPublicKeys", DbSystemRequests.sshPublicKeys(details));
        putIfSent(attributes, "licenseModel", DbSystemRequests.choice(details, "licenseModel", LICENSE_MODELS));
        putIfSent(attributes, "maintenanceWindow", DbSystemRequests.object(details, "maintenanceWindowDetails"));
        putIfSent(attributes, "dataCollectionOptions", DbSystemRequests.object(details, "dataCollectionOptions"));
        putIfSent(attributes, "freeformTags", DbSystemRequests.freeformTags(details));
        putIfSent(attributes, "definedTags", DbSystemRequests.namespaced(details, "definedTags"));
        putIfSent(attributes, "securityAttributes", DbSystemRequests.namespaced(details, "securityAttributes"));
        putIfSent(attributes, "nsgIds", DbSystemRequests.texts(details, "nsgIds"));
        putIfSent(attributes, "backupNetworkNsgIds", DbSystemRequests.texts(details, "backupNetworkNsgIds"));
        networks.requireNsgs(DbSystemRequests.texts(details, "backupNetworkNsgIds"));
        List<String> nsgIds = DbSystemRequests.texts(details, "nsgIds");
        if (nsgIds != null) {
            networks.requireNsgs(nsgIds);
            system.getNodes().forEach(node ->
                    networks.setVnicNsgs((String) node.getAttributes().get("vnicId"), nsgIds));
        }
        // Recorded: a resize changes the cores a node reports, but not the etag of the node.
        if (!before.get("cpuCoreCount").equals(attributes.get("cpuCoreCount"))) {
            system.getNodes().forEach(node ->
                    node.getAttributes().put("cpuCoreCount", attributes.get("cpuCoreCount")));
        }
        store(system);
        return new Result(new StoredDbSystem(system),
                record(scaled ? "Scale Storage" : "Update DB System", "UPDATED", system, List.of(entity(system))));
    }

    /** A new shape still has to pair with that of the other DB system of a Data Guard association. */
    private void requirePeerShape(StoredDbSystem system, String shape) {
        if (shape != null && DataGuardService.isLive(system.getDataGuard())) {
            StoredDbSystem peer = get(system.getDataGuard().getPeerDbSystemId());
            DataGuardService.requireShapePair(shape, (String) peer.getAttributes().get("shape"));
        }
    }

    private static void resize(Map<String, Object> attributes, Map<String, Object> details) {
        String shape = orDefault(DbSystemRequests.text(details, "shape"), (String) attributes.get("shape"));
        DbSystemCatalog.requireShape(shape);
        boolean ecpus = DbSystemCatalog.countsEcpus((String) attributes.get("shape"));
        if (ecpus != DbSystemCatalog.countsEcpus(shape)) {
            throw OciException.invalidParameter("shape Invalid db system shape " + shape);
        }
        attributes.put("shape", shape);
        String model = DbSystemRequests.choice(details, "computeModel", COMPUTE_MODELS);
        Integer computeCount = DbSystemRequests.count(details, "computeCount");
        Integer cores = DbSystemRequests.count(details, "cpuCoreCount");
        if (ecpus) {
            if (computeCount != null || cores != null) {
                requireEcpuModel(shape, String.valueOf(model));
            }
            if (computeCount != null) {
                if (computeCount.equals(attributes.get("computeCount"))) {
                    throw OciException.invalidParameter("request.computeCount DbSystem already contains "
                            + computeCount + " CPU Core Count.");
                }
                setEcpus(attributes, computeCount);
            }
            return;
        }
        Integer fixed = DbSystemCatalog.fixedOcpus(shape);
        putIfSent(attributes, "cpuCoreCount", fixed != null ? fixed : orDefault(cores, computeCount));
    }

    private static boolean scaleStorage(Map<String, Object> attributes, Map<String, Object> details) {
        Integer data = DbSystemRequests.count(details, "dataStorageSizeInGBs");
        Integer recovery = DbSystemRequests.count(details, "recoStorageSizeInGBs");
        if (data == null && recovery == null) {
            return false;
        }
        int oldData = (Integer) attributes.get("dataStorageSizeInGBs");
        int oldRecovery = (Integer) attributes.get("recoStorageSizeInGB");
        int newData = orDefault(data, oldData);
        int newRecovery = orDefault(recovery, oldRecovery);
        if (newData < oldData || newRecovery < oldRecovery || newData == oldData && newRecovery == oldRecovery) {
            throw OciException.invalidParameter("Either one of the values passed for the desired DATA or RECO storage"
                    + " have to be greater than the current values to initiate the scale up operation.");
        }
        Object management = ((Map<?, ?>) attributes.get("dbSystemOptions")).get("storageManagement");
        DbSystemCatalog.requireScaledSize(newData, (String) management);
        attributes.put("dataStorageSizeInGBs", newData);
        attributes.put("recoStorageSizeInGB", newRecovery);
        return true;
    }

    /** The VNICs of the nodes stay in their compartment, as Oracle documents it for the VNICs of an instance. */
    public synchronized Result changeCompartment(String dbSystemId, String compartmentId, String ifMatch) {
        StoredDbSystem system = changeable(dbSystemId, ifMatch);
        if (compartmentId.equals(system.getCompartmentId())) {
            throw OciException.invalidParameter("Destination compartment should be different from source compartment.");
        }
        system.setCompartmentId(compartmentId);
        store(system);
        // The operation name is inferred: the recorded tenancy had one compartment to use.
        return new Result(new StoredDbSystem(system),
                record("Change Compartment", "UPDATED", system, List.of(entity(system))));
    }

    /** Terminates the system and everything in it. Returns the work request, or null for a system already gone. */
    public synchronized String terminate(String dbSystemId, String ifMatch) {
        StoredDbSystem system = get(dbSystemId);
        requireEtag(ifMatch, system.getEtag(), "Db System", dbSystemId);
        if (TERMINATED.equals(system.getLifecycleState())) {
            return null;
        }
        DataGuardService.requireNoStandby(system);
        system.setLifecycleState(TERMINATED);
        system.getDbHome().setLifecycleState(TERMINATED);
        system.getDatabase().setLifecycleState(TERMINATED);
        system.getNodes().forEach(node -> node.setLifecycleState(TERMINATED));
        detachVnics(system.getNodes());
        endDataGuard(system);
        store(system);
        return record("Terminate DB System", "DELETED", system, everything(system));
    }

    /** Terminating the system of a standby ends the association for both databases. */
    private void endDataGuard(StoredDbSystem system) {
        if (!DataGuardService.isLive(system.getDataGuard())) {
            return;
        }
        StoredDbSystem peer = get(system.getDataGuard().getPeerDbSystemId());
        for (StoredDataGuardAssociation side : List.of(system.getDataGuard(), peer.getDataGuard())) {
            side.setLifecycleState(TERMINATED);
            side.setEtag(Etags.newEtag());
        }
        save(peer);
    }

    /** Tags change at once, without a work request; the other fields have one, which is inferred. */
    public synchronized Result updateDatabase(String databaseId, Map<String, Object> details, String ifMatch) {
        StoredDbSystem system = byDatabase(databaseId);
        StoredDbSystemPart database = system.getDatabase();
        requireEtag(ifMatch, database.getEtag(), "Database", databaseId);
        requireState(database.getLifecycleState(), AVAILABLE, "Database", databaseId);
        for (String key : List.of("dbHomeId", "protectionMode", "transportType", "isActiveDataGuardEnabled",
                "autoFailoverConfiguration", "patchOptions")) {
            if (details.get(key) != null) {
                throw OciException.notImplemented("floci-oci does not change " + key + " of a database");
            }
        }
        String password = DbSystemRequests.text(details, "newAdminPassword");
        if (password != null) {
            DbSystemRequests.requirePassword(password);
        }
        Map<String, Object> backup = DbSystemRequests.object(details, "dbBackupConfig");
        putIfSent(database.getAttributes(), "dbBackupConfig", backup);
        putIfSent(database.getAttributes(), "freeformTags", DbSystemRequests.freeformTags(details));
        putIfSent(database.getAttributes(), "definedTags", DbSystemRequests.namespaced(details, "definedTags"));
        database.setEtag(Etags.newEtag());
        systems.put(system.getId(), system);
        boolean tracked = password != null || backup != null || details.get("newTdeWalletPassword") != null;
        return new Result(new StoredDbSystem(system), !tracked ? null : record("Update Database", "UPDATED", system,
                List.of(List.of("database", "databases", databaseId))));
    }

    /** START, STOP, RESET and SOFTRESET, in any case. The system stays as it is. */
    public synchronized Result nodeAction(String dbNodeId, String action, String ifMatch) {
        if (action == null) {
            throw OciException.invalidParameter("query param action cannot be null.");
        }
        String operation = action.toLowerCase(Locale.ROOT);
        if (!NODE_ACTIONS.contains(operation)) {
            throw OciException.invalidParameter("action must be one of [start, stop, reset, softreset].");
        }
        StoredDbSystem system = byNode(dbNodeId);
        StoredDbSystemPart node = node(system, dbNodeId);
        requireEtag(ifMatch, node.getEtag(), "Db Node", dbNodeId);
        requireState(node.getLifecycleState(), "start".equals(operation) ? STOPPED : AVAILABLE, "Db Node", dbNodeId);
        node.setLifecycleState("stop".equals(operation) ? STOPPED : AVAILABLE);
        node.setEtag(Etags.newEtag());
        systems.put(system.getId(), system);
        return new Result(new StoredDbSystem(system), record("Db Node " + operation, "UPDATED", system,
                List.of(List.of("node", "dbNodes", dbNodeId))));
    }

    // ── Helpers ────────────────────────────────────────────────────────────────

    private static <T> T orDefault(T value, T fallback) {
        return value != null ? value : fallback;
    }

    private static void putIfSent(Map<String, Object> attributes, String key, Object value) {
        if (value != null) {
            attributes.put(key, value);
        }
    }

    /** Runs {@code work}, which reads and changes more than one system, without a change by others in between. */
    synchronized <T> T exclusively(Supplier<T> work) {
        return work.get();
    }

    /** Stores a system whose own fields, and so its etag, have not changed. */
    synchronized void save(StoredDbSystem system) {
        systems.put(system.getId(), system);
    }

    String ocid(String type) {
        return Ocids.generate(type, ociContext.realm(), ociContext.regionCode());
    }

    private StoredDbSystem find(String id, Predicate<StoredDbSystem> matches) {
        return systems.scan(k -> true).stream().filter(matches).findFirst()
                .orElseThrow(() -> OciException.notAuthorizedOrNotFound(
                        "Authorization failed or requested resource not found: " + id));
    }

    /** A copy of a system that is AVAILABLE, for a change that is stored once every check has passed. */
    private StoredDbSystem changeable(String dbSystemId, String ifMatch) {
        StoredDbSystem system = get(dbSystemId);
        requireEtag(ifMatch, system.getEtag(), "Db System", dbSystemId);
        requireState(system.getLifecycleState(), AVAILABLE, "Db System", dbSystemId);
        return system;
    }

    /** The Database service answers 409 Conflict to another etag, not the 412 NoEtagMatch of other services. */
    static void requireEtag(String ifMatch, String etag, String entity, String id) {
        if (!Etags.satisfiesIfMatch(ifMatch, etag)) {
            throw OciException.conflict("Entity " + entity + " with ID " + id + " has a computed tag of " + etag
                    + ", but is passed a tag of " + ifMatch);
        }
    }

    static void requireState(String state, String required, String entity, String id) {
        if (!required.equals(state)) {
            throw OciException.incorrectState("The operation cannot be performed because the " + entity + " with ID "
                    + id + " is in the " + state + " state.");
        }
    }

    private void store(StoredDbSystem system) {
        system.setEtag(Etags.newEtag());
        systems.put(system.getId(), system);
    }

    private static List<String> entity(StoredDbSystem system) {
        return List.of("dbSystem", "dbSystems", system.getId());
    }

    private static List<List<String>> everything(StoredDbSystem system) {
        List<List<String>> entities = new ArrayList<>(List.of(entity(system),
                List.of("dbHome", "dbHomes", system.getDbHome().getId()),
                List.of("database", "databases", system.getDatabase().getId())));
        system.getNodes().forEach(node -> entities.add(List.of("node", "dbNodes", node.getId())));
        return entities;
    }

    /** Each entity is its type, its collection in the API and its OCID. */
    String record(String operationType, String action, StoredDbSystem system, List<List<String>> entities) {
        List<StoredWorkRequest.Resource> resources = entities.stream()
                .map(entity -> WorkRequestService.resource(entity.get(0), action, entity.get(2),
                        AutonomousDatabaseService.API_PREFIX + "/" + entity.get(1) + "/" + entity.get(2)))
                .toList();
        return workRequests.succeeded(AutonomousDatabaseService.SERVICE, operationType, system.getCompartmentId(),
                resources);
    }
}
