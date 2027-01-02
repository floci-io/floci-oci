package io.floci.oci.services.database;

import io.floci.core.storage.InMemoryStorage;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.NetworkReferences;
import io.floci.oci.core.common.OciContext;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.workrequest.StoredWorkRequest;
import io.floci.oci.core.workrequest.WorkRequestService;
import io.floci.oci.services.database.model.StoredDbSystem;
import io.floci.oci.testing.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;

class DataGuardServiceTest {

    private static final String TENANCY = "ocid1.tenancy.oc1..dataguardtesttenancy";
    private static final String COMPARTMENT = "ocid1.compartment.oc1..dataguardtestcompartment";
    private static final String SUBNET = "ocid1.subnet.oc1.iad.primarysubnet";
    private static final String STANDBY_SUBNET = "ocid1.subnet.oc1.iad.standbysubnet";
    private static final String OTHER_VCN_SUBNET = "ocid1.subnet.oc1.iad.othersubnet";
    private static final String PASSWORD = "FlociTest#12_ab";
    private static final String EXTREME = "ENTERPRISE_EDITION_EXTREME_PERFORMANCE";

    /** Three subnets, one of them in another VCN. */
    private static final class TestNetwork implements NetworkReferences {
        private final List<VnicRequest> attached = new ArrayList<>();
        private final List<String> detached = new ArrayList<>();

        @Override
        public void requireVcn(String vcnId) {
        }

        @Override
        public void requireSubnets(Collection<String> subnetIds) {
            if (!List.of(SUBNET, STANDBY_SUBNET, OTHER_VCN_SUBNET).containsAll(subnetIds)) {
                throw OciException.relatedResourceNotAuthorizedOrNotFound("unknown " + subnetIds);
            }
        }

        @Override
        public void requireNsgs(Collection<String> nsgIds) {
        }

        @Override
        public String attachVnic(VnicRequest request) {
            attached.add(request);
            return "ocid1.vnic.oc1.iad.vnic" + attached.size();
        }

        @Override
        public void setVnicPrivateIp(String vnicId, String privateIp) {
        }

        @Override
        public void detachVnic(String vnicId) {
            detached.add(vnicId);
        }

        @Override
        public String subnetVcnId(String subnetId) {
            return switch (subnetId) {
                case OTHER_VCN_SUBNET -> "other";
                case SUBNET, STANDBY_SUBNET -> "main";
                default -> null;
            };
        }
    }

    private TestNetwork network;
    private WorkRequestService workRequests;
    private MutableClock clock;
    private DbSystemService systems;
    private DataGuardService service;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        lenient().when(config.defaultTenancyId()).thenReturn(TENANCY);
        lenient().when(config.defaultRealm()).thenReturn("oc1");
        lenient().when(config.defaultRegion()).thenReturn("us-ashburn-1");
        lenient().when(config.hostname()).thenReturn(Optional.empty());
        workRequests = new WorkRequestService(new InMemoryStorage<>(), config);
        network = new TestNetwork();
        clock = new MutableClock();
        systems = new DbSystemService(new InMemoryStorage<>(), workRequests, OciContext.fromConfig(config), network,
                clock);
        service = new DataGuardService(systems, network);
    }

    private StoredDbSystem primary(Object... changes) {
        Map<String, Object> details = new HashMap<>();
        details.put("compartmentId", COMPARTMENT);
        details.put("availabilityDomain", "TEST:US-ASHBURN-AD-1");
        details.put("subnetId", SUBNET);
        details.put("shape", "VM.BaseDB.x86");
        details.put("computeCount", 8);
        details.put("hostname", "primary");
        details.put("databaseEdition", "ENTERPRISE_EDITION");
        details.put("licenseModel", "BRING_YOUR_OWN_LICENSE");
        details.put("storageVolumePerformanceMode", "BALANCED");
        details.put("diskRedundancy", "NORMAL");
        details.put("sshPublicKeys", List.of("ssh-rsa AAAAB3NzaC1yc2E= test"));
        details.put("dbSystemOptions", Map.of("storageManagement", "LVM"));
        details.put("initialDataStorageSizeInGB", 512);
        details.put("dbHome", Map.of("dbVersion", "19.0.0.0", "database", Map.of("dbName", "ORCL",
                "adminPassword", PASSWORD, "pdbName", "PDB9", "characterSet", "WE8ISO8859P1",
                "ncharacterSet", "UTF8", "dbWorkload", "DSS", "sidPrefix", "ORA", "kmsKeyId", "the-key",
                "dbUniqueName", "ORCL_one")));
        change(details, changes);
        return systems.launch(details).system();
    }

    private static Map<String, Object> request(Object... changes) {
        Map<String, Object> details = new HashMap<>();
        details.put("creationType", "NewDbSystem");
        details.put("databaseAdminPassword", PASSWORD);
        details.put("protectionMode", "MAXIMUM_PERFORMANCE");
        details.put("transportType", "ASYNC");
        details.put("availabilityDomain", "TEST:US-ASHBURN-AD-2");
        details.put("subnetId", STANDBY_SUBNET);
        details.put("hostname", "standby");
        details.put("computeModel", "ECPU");
        change(details, changes);
        return details;
    }

    private static void change(Map<String, Object> details, Object... changes) {
        for (int i = 0; i < changes.length; i += 2) {
            details.put((String) changes[i], changes[i + 1]);
        }
    }

    private static String databaseId(StoredDbSystem system) {
        return system.getDatabase().getId();
    }

    /** The primary's database, its association, the standby's database and its association. */
    private record Guard(String primary, String association, String standby, String peerAssociation,
                         String primarySystem, String standbySystem) {
    }

    private Guard guard(Object... changes) {
        StoredDbSystem primary = primary(changes);
        Map<String, Object> wire = service.create(databaseId(primary), request()).wire();
        return new Guard(databaseId(primary), (String) wire.get("id"), (String) wire.get("peerDatabaseId"),
                (String) wire.get("peerDataGuardAssociationId"), primary.getId(), (String) wire.get("peerDbSystemId"));
    }

    private static Map<String, Object> password() {
        return Map.of("databaseAdminPassword", PASSWORD);
    }

    private Map<String, Object> read(String databaseId, String associationId) {
        return service.get(databaseId, associationId).wire();
    }

    private void assertRoles(Guard guard, String primary, String standby) {
        Map<String, Object> first = read(guard.primary(), guard.association());
        assertEquals(List.of(primary, standby), List.of(first.get("role"), first.get("peerRole")));
        Map<String, Object> second = read(guard.standby(), guard.peerAssociation());
        assertEquals(List.of(standby, primary), List.of(second.get("role"), second.get("peerRole")));
    }

    private static OciException refused(int status, String code, Executable call) {
        OciException refusal = assertThrows(OciException.class, call);
        assertEquals(status, refusal.getHttpStatus());
        assertEquals(code, refusal.getCode());
        return refusal;
    }

    private static OciException invalid(Executable call) {
        return refused(400, "InvalidParameter", call);
    }

    @Test
    void createLaunchesTheStandbyAndBothDatabasesSeeTheAssociation() {
        StoredDbSystem primary = primary();
        clock.advance(Duration.ofMinutes(5));
        DataGuardService.Result created = service.create(databaseId(primary), request());

        Map<String, Object> wire = created.wire();
        StoredDbSystem standby = systems.get((String) wire.get("peerDbSystemId"));
        assertTrue(((String) wire.get("id")).startsWith("ocid1.dgassociation.oc1.iad."));
        assertEquals(databaseId(primary), wire.get("databaseId"));
        assertEquals("PRIMARY", wire.get("role"));
        assertEquals("STANDBY", wire.get("peerRole"));
        assertEquals("AVAILABLE", wire.get("lifecycleState"));
        assertEquals(standby.getDbHome().getId(), wire.get("peerDbHomeId"));
        assertEquals(databaseId(standby), wire.get("peerDatabaseId"));
        assertEquals("MAXIMUM_PERFORMANCE", wire.get("protectionMode"));
        assertEquals("ASYNC", wire.get("transportType"));
        assertEquals(false, wire.get("isActiveDataGuardEnabled"));
        assertEquals(standby.getTimeCreated(), wire.get("timeCreated"));
        assertFalse(wire.containsKey("etag"));

        Map<String, Object> other = read(databaseId(standby), (String) wire.get("peerDataGuardAssociationId"));
        assertEquals(wire.get("id"), other.get("peerDataGuardAssociationId"));
        assertEquals(primary.getId(), other.get("peerDbSystemId"));
        assertEquals(primary.getDbHome().getId(), other.get("peerDbHomeId"));
        assertEquals(databaseId(primary), other.get("peerDatabaseId"));
        assertEquals("STANDBY", other.get("role"));
        assertEquals("PRIMARY", other.get("peerRole"));
        assertEquals(List.of(wire), service.list(databaseId(primary)));
        assertEquals(List.of(other), service.list(databaseId(standby)));
        // The primary's system is not changed by it.
        assertEquals(primary.getEtag(), systems.get(primary.getId()).getEtag());

        StoredWorkRequest work = workRequests.get(created.workRequestId());
        assertEquals("Create Data Guard", work.getOperationType());
        assertEquals(List.of("primaryDBSystem", "dataGuardAssociation", "standbyDBSystem"),
                work.getResources().stream().map(StoredWorkRequest.Resource::getEntityType).toList());
        assertEquals(List.of("/20160918/dbSystems/" + primary.getId(),
                "/20160918/databases/" + databaseId(primary) + "/dataGuardAssociations/" + wire.get("id"),
                "/20160918/standbyDBSystems/" + standby.getId()),
                work.getResources().stream().map(StoredWorkRequest.Resource::getEntityUri).toList());
    }

    @Test
    void theStandbyIsLikeThePrimaryWhereTheRequestSaysNothing() {
        StoredDbSystem primary = primary("dataStoragePercentage", 40);
        StoredDbSystem standby = standbyOf(primary, request());

        assertEquals(40, standby.getAttributes().get("dataStoragePercentage"));
        assertEquals(COMPARTMENT, standby.getCompartmentId());
        for (String key : List.of("shape", "computeModel", "computeCount", "cpuCoreCount", "nodeCount",
                "databaseEdition", "licenseModel", "sshPublicKeys", "dbSystemOptions", "dataStorageSizeInGBs",
                "storageVolumePerformanceMode", "diskRedundancy", "dataStoragePercentage")) {
            assertEquals(primary.getAttributes().get(key), standby.getAttributes().get(key), key);
        }
        assertEquals("TEST:US-ASHBURN-AD-2", standby.getAttributes().get("availabilityDomain"));
        assertEquals("standby", standby.getAttributes().get("hostname"));
        assertEquals(STANDBY_SUBNET, standby.getAttributes().get("subnetId"));
        assertEquals("19.33.0.0.0", standby.getDbHome().getAttributes().get("dbVersion"));
        for (String key : List.of("dbName", "pdbName", "characterSet", "ncharacterSet", "dbWorkload", "sidPrefix",
                "kmsKeyId")) {
            assertEquals(primary.getDatabase().getAttributes().get(key),
                    standby.getDatabase().getAttributes().get(key), key);
        }
        String uniqueName = (String) standby.getDatabase().getAttributes().get("dbUniqueName");
        assertTrue(uniqueName.startsWith("ORCL_") && !uniqueName.equals("ORCL_one"), uniqueName);
        assertEquals(List.of(SUBNET, STANDBY_SUBNET),
                network.attached.stream().map(NetworkReferences.VnicRequest::subnetId).toList());
    }

    private StoredDbSystem standbyOf(StoredDbSystem primary, Map<String, Object> request) {
        return systems.get((String) service.create(databaseId(primary), request).wire().get("peerDbSystemId"));
    }

    @Test
    void theRequestDecidesWhatItNames() {
        StoredDbSystem standby = standbyOf(primary(), request("displayName", "dr", "computeCount", 4,
                "licenseModel", "LICENSE_INCLUDED", "storageVolumePerformanceMode", "HIGH_PERFORMANCE",
                "timeZone", "US/Pacific", "faultDomains", List.of("FAULT-DOMAIN-3"), "privateIp", "10.0.0.9",
                "peerDbUniqueName", "ORCL_two", "peerSidPrefix", "SBY",
                "dbSystemFreeformTags", Map.of("on", "system"), "databaseFreeformTags", Map.of("on", "database"),
                "dbSystemDefinedTags", Map.of("ns", Map.of("k", "system")),
                "databaseDefinedTags", Map.of("ns", Map.of("k", "database")),
                "dbSystemSecurityAttributes", Map.of("zpr", Map.of("k", "v"))));

        assertEquals("dr", standby.getDisplayName());
        Map<String, Object> system = standby.getAttributes();
        assertEquals(4, system.get("computeCount"));
        assertEquals("LICENSE_INCLUDED", system.get("licenseModel"));
        assertEquals("HIGH_PERFORMANCE", system.get("storageVolumePerformanceMode"));
        assertEquals("US/Pacific", system.get("timeZone"));
        assertEquals(List.of("FAULT-DOMAIN-3"), system.get("faultDomains"));
        assertEquals("10.0.0.9", network.attached.getLast().privateIp());
        assertEquals(Map.of("on", "system"), system.get("freeformTags"));
        assertEquals(Map.of("ns", Map.of("k", "system")), system.get("definedTags"));
        assertEquals(Map.of("zpr", Map.of("k", "v")), system.get("securityAttributes"));
        Map<String, Object> database = standby.getDatabase().getAttributes();
        assertEquals("ORCL_two", database.get("dbUniqueName"));
        assertEquals("SBY", database.get("sidPrefix"));
        assertEquals(Map.of("on", "database"), database.get("freeformTags"));
        assertEquals(Map.of("ns", Map.of("k", "database")), database.get("definedTags"));
    }

    @Test
    void anotherShapeDoesNotTakeThePrimarysSize() {
        String primary = databaseId(primary("shape", "VM.Standard.E4.Flex", "computeCount", null, "cpuCoreCount", 6));
        StoredDbSystem standby = systems.get((String) service.create(primary,
                request("shape", "VM.Standard.E5.Flex")).wire().get("peerDbSystemId"));
        assertEquals("VM.Standard.E5.Flex", standby.getAttributes().get("shape"));
        assertEquals(1, standby.getAttributes().get("cpuCoreCount"));
    }

    @Test
    void anOcpuShapeKeepsItsCountUnlessTheRequestNamesOne() {
        StoredDbSystem same = standbyOf(
                primary("shape", "VM.Standard.E4.Flex", "computeCount", null, "cpuCoreCount", 6),
                request("computeModel", null));
        assertEquals(6, same.getAttributes().get("cpuCoreCount"));
        StoredDbSystem named = standbyOf(
                primary("shape", "VM.Standard.E4.Flex", "computeCount", null, "cpuCoreCount", 6),
                request("cpuCoreCount", 2));
        assertEquals(2, named.getAttributes().get("cpuCoreCount"));
    }

    @Test
    void armAndOtherShapesDoNotMix() {
        String x86 = databaseId(primary("shape", "VM.Standard.E4.Flex", "cpuCoreCount", 2));
        assertTrue(invalid(() -> service.create(x86, request("shape", "VM.Standard.A1.Flex"))).getMessage()
                .contains("VM.Standard.A1.Flex"));
        String arm = databaseId(primary("shape", "VM.Standard.A1.Flex", "cpuCoreCount", 2));
        invalid(() -> service.create(arm, request("shape", "VM.Standard.E4.Flex")));
        assertEquals("PRIMARY", service.create(arm, request()).wire().get("role"));
    }

    @Test
    void aResizeKeepsThePairOfShapes() {
        StoredDbSystem primary = primary("shape", "VM.Standard.E4.Flex", "computeCount", null, "cpuCoreCount", 2);
        StoredDbSystem standby = standbyOf(primary, request());
        for (String id : List.of(primary.getId(), standby.getId())) {
            invalid(() -> systems.update(id, Map.of("shape", "VM.Standard.A1.Flex"), null));
            assertEquals("VM.Standard.E4.Flex", systems.get(id).getAttributes().get("shape"));
            assertEquals("VM.Standard.E5.Flex", systems.update(id, Map.of("shape", "VM.Standard.E5.Flex"), null)
                    .system().getAttributes().get("shape"));
            systems.update(id, Map.of("shape", "VM.Standard.E4.Flex"), null);
        }
        systems.terminate(standby.getId(), null);
        assertEquals("VM.Standard.A1.Flex", systems.update(primary.getId(),
                Map.of("shape", "VM.Standard.A1.Flex"), null).system().getAttributes().get("shape"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"creationType", "databaseAdminPassword", "protectionMode", "transportType",
            "availabilityDomain", "subnetId", "hostname"})
    void createNeedsTheFieldsOracleRequires(String field) {
        String primary = databaseId(primary());
        invalid(() -> service.create(primary, request(field, null)));
        assertEquals(List.of(), service.list(primary));
        assertEquals(1, network.attached.size());
    }

    /** As recorded, but for the edition that has no Data Guard. */
    @Test
    void createIsRefusedInOcisWords() {
        String primary = databaseId(primary());
        String feature = "You are attempting to use a feature not currently enabled for the shape category "
                + "VIRTUALMACHINE.";
        for (List<Object> refusal : List.<List<Object>>of(
                List.of("creationType", "", "Invalid typeId provided "),
                List.of("creationType", "Nope", "Invalid typeId provided Nope"),
                List.of("databaseAdminPassword", "", "The database admin password cannot be null."),
                List.of("protectionMode", "", "The protection mode cannot be null."),
                List.of("transportType", "", "The transport type cannot be null."),
                List.of("protectionMode", "NOPE", "Unable to process JSON input"),
                List.of("isActiveDataGuardEnabled", true, feature),
                List.of("shape", "NOPE", "Failed to locate db-sys-shape with customer visible name: NOPE"),
                List.of("computeModel", "", "Invalid computeModel null for shape VM.BaseDB.x86"))) {
            Map<String, Object> request = request((String) refusal.get(0), refusal.get(1));
            assertEquals(refusal.get(2), invalid(() -> service.create(primary, request)).getMessage());
        }
        // These are checked before the compute model.
        for (Map.Entry<String, String> first : Map.of(
                "databaseAdminPassword", "The database admin password cannot be null.",
                "protectionMode", "The protection mode cannot be null.").entrySet()) {
            assertEquals(first.getValue(), invalid(() -> service.create(primary,
                    request(first.getKey(), null, "computeModel", null))).getMessage());
        }
        assertEquals("Failed to locate db-sys-shape with customer visible name: NOPE", invalid(() -> service.create(
                primary, request("shape", "NOPE", "computeModel", null))).getMessage());
        // And it before these.
        for (Map<String, Object> request : List.of(request("transportType", "SYNC", "computeModel", null),
                request("databaseAdminPassword", "short", "computeModel", null),
                request("hostname", null, "computeModel", null),
                request("subnetId", OTHER_VCN_SUBNET, "computeModel", null))) {
            assertEquals("Invalid computeModel null for shape VM.BaseDB.x86",
                    invalid(() -> service.create(primary, request)).getMessage());
        }
        assertEquals(feature, invalid(() -> service.create(primary,
                request("isActiveDataGuardEnabled", true, "computeModel", null))).getMessage());
    }

    @ParameterizedTest
    @CsvSource({"MAXIMUM_PERFORMANCE,SYNC", "MAXIMUM_PERFORMANCE,FASTSYNC", "MAXIMUM_AVAILABILITY,ASYNC",
            "MAXIMUM_PROTECTION,SYNC", "NOPE,ASYNC", "MAXIMUM_PERFORMANCE,NOPE"})
    void aTransportMustFitItsProtectionMode(String mode, String transport) {
        String primary = databaseId(primary());
        invalid(() -> service.create(primary, request("protectionMode", mode, "transportType", transport)));
        Guard guard = guard();
        invalid(() -> service.update(guard.primary(), guard.association(),
                Map.of("protectionMode", mode, "transportType", transport), null));
    }

    @ParameterizedTest
    @CsvSource({"MAXIMUM_AVAILABILITY,SYNC", "MAXIMUM_AVAILABILITY,FASTSYNC", "MAXIMUM_PERFORMANCE,ASYNC"})
    void theDocumentedModesAreTaken(String mode, String transport) {
        Map<String, Object> wire = service.create(databaseId(primary()),
                request("protectionMode", mode, "transportType", transport)).wire();
        assertEquals(List.of(mode, transport), List.of(wire.get("protectionMode"), wire.get("transportType")));
    }

    @Test
    void standardEditionHasNoDataGuardAndActiveDataGuardNeedsExtremePerformance() {
        String standard = databaseId(primary("databaseEdition", "STANDARD_EDITION"));
        assertTrue(invalid(() -> service.create(standard, request())).getMessage().contains("STANDARD_EDITION"));

        String enterprise = databaseId(primary());
        invalid(() -> service.create(enterprise, request("isActiveDataGuardEnabled", true)));
        invalid(() -> service.create(enterprise, request("isActiveDataGuardEnabled", "true")));
        String extreme = databaseId(primary("databaseEdition", EXTREME));
        assertEquals(true, service.create(extreme, request("isActiveDataGuardEnabled", true)).wire()
                .get("isActiveDataGuardEnabled"));
    }

    @Test
    void theStandbyMustBeInTheVcnOfThePrimary() {
        String primary = databaseId(primary());
        assertTrue(invalid(() -> service.create(primary, request("subnetId", OTHER_VCN_SUBNET))).getMessage()
                .contains("same VCN"));
        assertEquals("RelatedResourceNotAuthorizedOrNotFound", assertThrows(OciException.class,
                () -> service.create(primary, request("subnetId", "unknown"))).getCode());
    }

    @Test
    void theStandbyNeedsAnotherUniqueName() {
        String primary = databaseId(primary());
        invalid(() -> service.create(primary, request("peerDbUniqueName", "orcl_ONE")));
        assertEquals(1, network.attached.size());
    }

    @Test
    void whatIsNotEmulatedIs501() {
        String primary = databaseId(primary());
        for (Map<String, Object> details : List.of(request("creationType", "ExistingDbSystem"),
                request("creationType", "ExistingVmCluster"), request("databaseSoftwareImageId", "image"),
                request("sourceEncryptionKeyLocationDetails", Map.of()))) {
            refused(501, "MethodNotImplemented", () -> service.create(primary, details));
        }
        invalid(() -> service.create(primary, request("creationType", "Nope")));
    }

    @Test
    void aDatabaseHasOneAssociationAndAStandbyCannotHaveAStandby() {
        Guard guard = guard();
        for (String database : List.of(guard.primary(), guard.standby())) {
            refused(409, "Conflict", () -> service.create(database, request()));
        }
        assertEquals(2, systems.list(COMPARTMENT, null, new DbSystemService.ListFilter(null, null, null, null)).size());
    }

    @Test
    void aTerminatedDatabaseGetsNoStandby() {
        StoredDbSystem primary = primary();
        systems.terminate(primary.getId(), null);
        refused(409, "IncorrectState", () -> service.create(databaseId(primary), request()));
    }

    @Test
    void updateChangesBothSides() {
        Guard guard = guard("databaseEdition", EXTREME);
        String etag = service.get(guard.primary(), guard.association()).etag();
        String peerEtag = service.get(guard.standby(), guard.peerAssociation()).etag();
        assertNotEquals(etag, peerEtag);
        DataGuardService.Result updated = service.update(guard.primary(), guard.association(),
                Map.of("protectionMode", "MAXIMUM_AVAILABILITY", "transportType", "SYNC",
                        "isActiveDataGuardEnabled", true, "databaseAdminPassword", PASSWORD), etag);

        assertEquals("Update Data Guard Association",
                workRequests.get(updated.workRequestId()).getOperationType());
        for (Map<String, Object> wire : List.of(updated.wire(), read(guard.standby(), guard.peerAssociation()))) {
            assertEquals("MAXIMUM_AVAILABILITY", wire.get("protectionMode"));
            assertEquals("SYNC", wire.get("transportType"));
            assertEquals(true, wire.get("isActiveDataGuardEnabled"));
        }
        assertNotEquals(etag, updated.etag());
        assertNotEquals(peerEtag, service.get(guard.standby(), guard.peerAssociation()).etag());

        // What a request leaves out stays as it is.
        Map<String, Object> wire = service.update(guard.primary(), guard.association(),
                Map.of("transportType", "FASTSYNC"), null).wire();
        assertEquals(List.of("MAXIMUM_AVAILABILITY", "FASTSYNC", true), List.of(wire.get("protectionMode"),
                wire.get("transportType"), wire.get("isActiveDataGuardEnabled")));
    }

    @Test
    void updateChecksTheWholeResult() {
        Guard guard = guard();
        invalid(() -> service.update(guard.primary(), guard.association(),
                Map.of("protectionMode", "MAXIMUM_AVAILABILITY"), null));
        invalid(() -> service.update(guard.primary(), guard.association(),
                Map.of("isActiveDataGuardEnabled", true), null));
        invalid(() -> service.update(guard.primary(), guard.association(),
                Map.of("databaseAdminPassword", "short"), null));
        assertEquals("MAXIMUM_PERFORMANCE", read(guard.primary(), guard.association()).get("protectionMode"));
    }

    @Test
    void aSwitchoverReversesTheRolesFromEitherDatabase() {
        Guard guard = guard();
        DataGuardService.Result result =
                service.switchover(guard.primary(), guard.association(), password(), null);
        assertEquals("STANDBY", result.wire().get("role"));
        assertEquals("Switchover Data Guard Association",
                workRequests.get(result.workRequestId()).getOperationType());
        assertRoles(guard, "STANDBY", "PRIMARY");
        service.switchover(guard.primary(), guard.association(), password(), null);
        assertRoles(guard, "PRIMARY", "STANDBY");
    }

    @Test
    void aFailoverDisablesTheOldPrimaryUntilItIsReinstated() {
        Guard guard = guard();
        refused(409, "IncorrectState",
                () -> service.failover(guard.primary(), guard.association(), password(), null));
        refused(409, "IncorrectState",
                () -> service.reinstate(guard.standby(), guard.peerAssociation(), password(), null));

        service.failover(guard.standby(), guard.peerAssociation(), password(), null);
        assertRoles(guard, "DISABLED_STANDBY", "PRIMARY");
        for (Executable call : List.<Executable>of(
                () -> service.switchover(guard.primary(), guard.association(), password(), null),
                () -> service.switchover(guard.standby(), guard.peerAssociation(), password(), null),
                () -> service.failover(guard.primary(), guard.association(), password(), null),
                () -> service.reinstate(guard.standby(), guard.peerAssociation(), password(), null))) {
            refused(409, "IncorrectState", call);
        }

        service.reinstate(guard.primary(), guard.association(), password(), null);
        assertRoles(guard, "STANDBY", "PRIMARY");
    }

    /** The three role changes, each on a database it can be asked of. */
    private List<RoleChange> roleChanges() {
        return List.of(service::switchover, service::failover, service::reinstate);
    }

    private interface RoleChange {
        DataGuardService.Result run(String databaseId, String associationId, Map<String, Object> details,
                                    String ifMatch);
    }

    @Test
    void roleChangesNeedThePasswordAndTheEtag() {
        Guard guard = guard();
        for (RoleChange change : roleChanges()) {
            invalid(() -> change.run(guard.standby(), guard.peerAssociation(), Map.of(), null));
            invalid(() -> change.run(guard.standby(), guard.peerAssociation(),
                    Map.of("databaseAdminPassword", "short"), null));
            refused(409, "Conflict",
                    () -> change.run(guard.standby(), guard.peerAssociation(), password(), "other"));
        }
        refused(409, "Conflict", () -> service.update(guard.primary(), guard.association(), Map.of(), "other"));
        assertRoles(guard, "PRIMARY", "STANDBY");
    }

    @Test
    void theStandbyIsTerminatedFirstAndEndsTheAssociation() {
        Guard guard = guard();
        assertTrue(refused(409, "Conflict", () -> systems.terminate(guard.primarySystem(), null)).getMessage()
                .contains(guard.standbySystem()));
        assertEquals("AVAILABLE", systems.get(guard.primarySystem()).getLifecycleState());
        assertEquals(List.of(), network.detached);
        String etag = service.get(guard.primary(), guard.association()).etag();
        String systemEtag = systems.get(guard.primarySystem()).getEtag();

        systems.terminate(guard.standbySystem(), null);
        for (Map<String, Object> wire : List.of(read(guard.primary(), guard.association()),
                read(guard.standby(), guard.peerAssociation()))) {
            assertEquals("TERMINATED", wire.get("lifecycleState"));
        }
        assertNotEquals(etag, service.get(guard.primary(), guard.association()).etag());
        assertEquals(systemEtag, systems.get(guard.primarySystem()).getEtag());
        refused(409, "IncorrectState", () -> service.update(guard.primary(), guard.association(), Map.of(), null));

        String endedEtag = service.get(guard.primary(), guard.association()).etag();
        systems.terminate(guard.primarySystem(), null);
        assertEquals(endedEtag, service.get(guard.primary(), guard.association()).etag());
        assertEquals("TERMINATED", systems.get(guard.primarySystem()).getLifecycleState());
        assertNull(systems.terminate(guard.primarySystem(), null));
    }

    @Test
    void afterASwitchoverTheOldPrimaryCanBeTerminated() {
        Guard guard = guard();
        service.switchover(guard.primary(), guard.association(), password(), null);
        refused(409, "Conflict", () -> systems.terminate(guard.standbySystem(), null));
        systems.terminate(guard.primarySystem(), null);
        assertEquals("TERMINATED", read(guard.standby(), guard.peerAssociation()).get("lifecycleState"));
        assertEquals("AVAILABLE", systems.get(guard.standbySystem()).getLifecycleState());
    }

    @Test
    void aNewStandbyReplacesATerminatedAssociation() {
        Guard guard = guard();
        systems.terminate(guard.standbySystem(), null);
        Map<String, Object> second = service.create(guard.primary(), request("hostname", "second")).wire();

        assertEquals(List.of(second), service.list(guard.primary()));
        assertNotEquals(guard.association(), second.get("id"));
        refused(404, "NotAuthorizedOrNotFound", () -> service.get(guard.primary(), guard.association()));
        // The first standby still names the association it had.
        Map<String, Object> first = read(guard.standby(), guard.peerAssociation());
        assertEquals(guard.association(), first.get("peerDataGuardAssociationId"));
        assertEquals("TERMINATED", first.get("lifecycleState"));
        assertEquals("AVAILABLE", read(guard.primary(), (String) second.get("id")).get("lifecycleState"));
    }

    @Test
    void anAssociationIsReadThroughItsOwnDatabase() {
        Guard guard = guard();
        for (Executable call : List.<Executable>of(
                () -> service.get(guard.standby(), guard.association()),
                () -> service.get(guard.primary(), "unknown"),
                () -> service.get("unknown", guard.association()),
                () -> service.list("unknown"),
                () -> service.get(databaseId(primary()), guard.association()),
                () -> service.create("unknown", request()))) {
            refused(404, "NotAuthorizedOrNotFound", call);
        }
        assertEquals(List.of(), service.list(databaseId(primary())));
    }

    @Test
    void otherChangesToASystemKeepItsAssociation() {
        Guard guard = guard();
        systems.update(guard.primarySystem(), Map.of("dataStorageSizeInGBs", 1024), null);
        systems.updateDatabase(guard.primary(), Map.of("freeformTags", Map.of("a", "b")), null);
        assertRoles(guard, "PRIMARY", "STANDBY");
    }
}
