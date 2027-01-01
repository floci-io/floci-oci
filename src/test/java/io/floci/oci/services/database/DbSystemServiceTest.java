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

class DbSystemServiceTest {

    private static final String TENANCY = "ocid1.tenancy.oc1..dbsystemtesttenancy";
    private static final String COMPARTMENT = "ocid1.compartment.oc1..dbsystemtestcompartment";
    private static final String SUBNET = "ocid1.subnet.oc1.iad.dbsystemtestsubnet";
    private static final String NSG = "ocid1.networksecuritygroup.oc1.iad.dbsystemtestnsg";
    private static final String PASSWORD = "FlociTest#12_ab";
    private static final String KEY = "ssh-rsa AAAAB3NzaC1yc2E= test";

    /** Knows one subnet with a domain name and one NSG, and records what happens to VNICs. */
    private static final class TestNetwork implements NetworkReferences {
        private final List<VnicRequest> attached = new ArrayList<>();
        private final List<String> detached = new ArrayList<>();
        private int freeAddresses = -1;
        private final List<List<String>> nsgChanges = new ArrayList<>();
        private String domain = "db.test.oraclevcn.com";

        @Override
        public void requireVcn(String vcnId) {
        }

        @Override
        public void requireSubnets(Collection<String> subnetIds) {
            requireOnly(SUBNET, subnetIds);
        }

        @Override
        public void requireNsgs(Collection<String> nsgIds) {
            if (nsgIds != null) {
                requireOnly(NSG, nsgIds);
            }
        }

        private static void requireOnly(String known, Collection<String> ids) {
            if (!ids.stream().allMatch(known::equals)) {
                throw OciException.relatedResourceNotAuthorizedOrNotFound("unknown " + ids);
            }
        }

        @Override
        public String attachVnic(VnicRequest request) {
            if (attached.size() == freeAddresses) {
                throw OciException.conflict("no free address");
            }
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
        public void setVnicNsgs(String vnicId, List<String> nsgIds) {
            nsgChanges.add(nsgIds);
        }

        @Override
        public String vnicPrivateIp(String vnicId) {
            return "10.0.0.7";
        }

        @Override
        public String subnetDomainName(String subnetId) {
            return domain;
        }
    }

    private TestNetwork network;
    private WorkRequestService workRequests;
    private MutableClock clock;
    private DbSystemService service;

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
        service = new DbSystemService(new InMemoryStorage<>(), workRequests, OciContext.fromConfig(config), network,
                clock);
    }

    /** A valid launch. A dotted key reaches into dbHome, and a null value removes the field. */
    private static Map<String, Object> details(Object... changes) {
        Map<String, Object> details = new HashMap<>();
        details.put("compartmentId", COMPARTMENT);
        details.put("availabilityDomain", "TEST:US-ASHBURN-AD-1");
        details.put("subnetId", SUBNET);
        details.put("shape", "VM.BaseDB.x86");
        details.put("computeCount", 4);
        details.put("hostname", "dbhost");
        details.put("databaseEdition", "STANDARD_EDITION");
        details.put("sshPublicKeys", List.of(KEY));
        details.put("dbSystemOptions", Map.of("storageManagement", "LVM"));
        details.put("dbHome", new HashMap<>(Map.of("dbVersion", "19.0.0.0",
                "database", new HashMap<>(Map.of("dbName", "ORCL", "adminPassword", PASSWORD)))));
        for (int i = 0; i < changes.length; i += 2) {
            change(details, (String) changes[i], changes[i + 1]);
        }
        return details;
    }

    @SuppressWarnings("unchecked")
    private static void change(Map<String, Object> details, String path, Object value) {
        int dot = path.indexOf('.');
        if (dot > 0) {
            change((Map<String, Object>) details.get(path.substring(0, dot)), path.substring(dot + 1), value);
        } else if (value == null) {
            details.remove(path);
        } else {
            details.put(path, value);
        }
    }

    private StoredDbSystem launch(Object... changes) {
        return service.launch(details(changes)).system();
    }

    private StoredDbSystem update(StoredDbSystem system, Map<String, Object> change) {
        return service.update(system.getId(), change, null).system();
    }

    private static void assertRefused(int status, String code, String message, Executable call) {
        OciException refused = assertThrows(OciException.class, call);
        assertEquals(message, refused.getMessage());
        assertEquals(code, refused.getCode());
        assertEquals(status, refused.getHttpStatus());
    }

    private static void assertInvalid(String message, Executable call) {
        assertRefused(400, "InvalidParameter", message, call);
    }

    // ── Launch ─────────────────────────────────────────────────────────────────

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "subnetId                       | subnetId cannot be null.",
        "shape                          | shape cannot be null.",
        "hostname                       | hostname cannot be null.",
        "databaseEdition                | databaseEdition cannot be null.",
        "dbHome                         | The database home cannot be null.",
        "dbHome.dbVersion               | The database version cannot be null.",
        "dbHome.database                | The database cannot be null.",
        "dbHome.database.dbName         | The database name cannot be null.",
        "dbHome.database.adminPassword  | The database admin password cannot be null."})
    void launchNamesTheMissingField(String field, String message) {
        assertInvalid(message, () -> launch(field, null));
        assertTrue(network.attached.isEmpty());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "shape           | NOPE         | Failed to locate db-sys-shape with customer visible name: NOPE",
        "shape           | VM.Nope.1    | shape Invalid db system shape VM.Nope.1",
        "hostname        | bad_host!    | hostname can contain only letters, numbers and hyphen (-) characters.",
        "licenseModel    | NOPE         | Unable to process JSON input",
        "computeCount    | NOPE         | Unable to process JSON input",
        "dbHome.dbVersion | 9.9         | dbHome.dbVersion Invalid BaseDB version: 9.9",
        "dbHome.database.dbName | BAD_1 | The database name can contain only letters and numbers.",
        "dbHome.database.dbName | 1BAD  | The database name must start with a letter.",
        "dbHome.database.dbName | TOOLONGNAME | The database name cannot be longer than 8 characters."})
    void launchRefusesWhatOciRefuses(String field, String value, String message) {
        assertInvalid(message, () -> launch(field, value));
        assertTrue(network.attached.isEmpty());
    }

    @Test
    void launchRefusesValuesOutsideTheirRange() {
        assertInvalid("databaseEdition must be one of [STANDARD_EDITION, ENTERPRISE_EDITION, "
                + "ENTERPRISE_EDITION_HIGH_PERFORMANCE, ENTERPRISE_EDITION_EXTREME_PERFORMANCE, "
                + "ENTERPRISE_EDITION_DEVELOPER].", () -> launch("databaseEdition", "NOPE"));
        assertInvalid("hostname must be between 1 and 30 characters in length.",
                () -> launch("hostname", "a".repeat(31)));
        assertEquals("a".repeat(30), launch("hostname", "a".repeat(30)).getAttributes().get("hostname"));
        assertInvalid("The database software edition must be Enterprise Edition - Extreme Performance.",
                () -> launch("nodeCount", 2));
        assertRefused(400, "CannotParseRequest",
                "Incorrectly formatted request. Please refer to our documentation for help.",
                () -> launch("computeCount", null));
        assertInvalid("request.computeCount The compute count should be in multiples of 4.",
                () -> launch("computeCount", 3));
        assertInvalid("request.computeCount The compute count cannot be greater than 256.",
                () -> launch("computeCount", 260));
        assertEquals(512, launch("computeCount", 256).getAttributes().get("memorySizeInGBs"));
        assertInvalid("nodeCount must be 1 or 2.",
                () -> launch("nodeCount", 3, "databaseEdition", "ENTERPRISE_EDITION_EXTREME_PERFORMANCE"));
        assertInvalid("Initial data storage size for DB options with StorageManagement having value of LVM must be one"
                        + " of [256, 512, 1024, 2048, 4096, 8192, 16384, 24576, 32768, 40960]",
                () -> launch("initialDataStorageSizeInGB", 300));
        assertInvalid("sshPublicKeys[1] should be in format \"<type> <base64> [<entity name>]\".",
                () -> launch("sshPublicKeys", List.of(KEY, "nope")));
        assertInvalid("Unable to process JSON input",
                () -> launch("dbSystemOptions", Map.of("storageManagement", "NOPE")));
    }

    @ParameterizedTest
    @ValueSource(ints = {8, 31})
    void launchRefusesAPasswordOfAnotherLength(int length) {
        assertInvalid("The database admin password should contain no fewer than 9 characters and does not exceed 30"
                + " characters.", () -> launch("dbHome.database.adminPassword", "Aa1#".repeat(8).substring(0, length)));
    }

    @Test
    void launchChecksTheNetworkAndKeepsNoPassword() {
        OciException refused = assertThrows(OciException.class, () -> launch("subnetId", SUBNET + "x"));
        assertEquals("RelatedResourceNotAuthorizedOrNotFound", refused.getCode());
        assertThrows(OciException.class, () -> launch("nsgIds", List.of(NSG + "x")));
        assertTrue(service.list(COMPARTMENT, null, new DbSystemService.ListFilter(null, null, null, null)).isEmpty());

        StoredDbSystem system = launch("nsgIds", List.of(NSG), "privateIp", "10.0.0.7");
        assertEquals(1, network.attached.size());
        assertEquals("10.0.0.7", network.attached.getFirst().privateIp());
        assertEquals(List.of(NSG), network.attached.getFirst().nsgIds());
        assertEquals(system.getId(), network.attached.getFirst().resourceId());
        assertFalse((system.toWire().toString() + system.databaseWire() + system.dbHomeWire()).contains(PASSWORD));
        assertEquals(List.of("DB system " + system.getId()), service.resourcesUsing(NSG));
        assertEquals(List.of("DB system " + system.getId()), service.resourcesUsing(SUBNET));
    }

    @Test
    void launchIgnoresAnUnknownSourceAndDoesNotEmulateTheOthers() {
        assertEquals("AVAILABLE", launch("source", "NOPE").getLifecycleState());
        assertEquals("AVAILABLE", launch("source", "NONE").getLifecycleState());
        for (String source : List.of("DATABASE", "DB_BACKUP", "DB_SYSTEM", "DATAGUARD")) {
            OciException refused = assertThrows(OciException.class, () -> launch("source", source));
            assertEquals(501, refused.getHttpStatus());
        }
    }

    @Test
    void launchFillsInWhatOciFillsIn() {
        StoredDbSystem system = launch();
        Map<String, Object> attributes = system.getAttributes();
        assertEquals(4, attributes.get("computeCount"));
        assertEquals(1, attributes.get("cpuCoreCount"));
        assertEquals(8, attributes.get("memorySizeInGBs"));
        assertEquals(256, attributes.get("dataStorageSizeInGBs"));
        assertEquals(256, attributes.get("recoStorageSizeInGB"));
        assertEquals("db.test.oraclevcn.com", attributes.get("domain"));
        assertEquals(List.of("FAULT-DOMAIN-1"), attributes.get("faultDomains"));
        assertEquals("19.33.0.0.0", system.dbHomeWire().get("dbVersion"));
        String uniqueName = (String) system.databaseWire().get("dbUniqueName");
        assertTrue(uniqueName.matches("ORCL_[a-z2-7]{3}_iad"), uniqueName);
        Map<?, ?> strings = (Map<?, ?>) system.databaseWire().get("connectionStrings");
        assertEquals("dbhost.db.test.oraclevcn.com:1521/" + uniqueName + ".db.test.oraclevcn.com",
                strings.get("cdbDefault"));
        assertTrue(strings.get("cdbIpDefault").toString().contains("(HOST=10.0.0.7)(PORT=1521)"));
    }

    @Test
    void anOcpuShapeCountsOcpus() {
        assertEquals(2, launch("shape", "VM.Standard.E4.Flex", "computeCount", null, "cpuCoreCount", 2)
                .getAttributes().get("cpuCoreCount"));
        StoredDbSystem fixed = launch("shape", "VM.Standard2.2", "cpuCoreCount", 7);
        assertEquals(2, fixed.getAttributes().get("cpuCoreCount"));
        assertEquals("OCPU", fixed.getAttributes().get("computeModel"));
        assertNull(fixed.getAttributes().get("computeCount"));
        assertEquals(4, update(fixed, Map.of("shape", "VM.Standard2.4")).getAttributes().get("cpuCoreCount"));
        assertInvalid("shape Invalid db system shape VM.BaseDB.x86",
                () -> update(fixed, Map.of("shape", "VM.BaseDB.x86")));
    }

    @Test
    void aClusterHasTwoNodesAndIsReachedByItsScanName() {
        StoredDbSystem system = launch("nodeCount", 2, "databaseEdition", "ENTERPRISE_EDITION_EXTREME_PERFORMANCE");
        assertEquals(List.of("dbhost1", "dbhost2"),
                system.getNodes().stream().map(node -> node.getAttributes().get("hostname")).toList());
        String scan = "dbhost-scan." + system.getAttributes().get("domain");
        assertEquals(scan, system.toWire().get("scanDnsName"));
        Map<?, ?> strings = (Map<?, ?>) system.databaseWire().get("connectionStrings");
        assertTrue(((String) strings.get("cdbDefault")).startsWith(scan + ":1521/"));
        assertNull(launch().toWire().get("scanDnsName"));
    }

    @Test
    void aLaunchThatRunsOutOfAddressesKeepsNoVnic() {
        network.freeAddresses = 1;
        assertThrows(OciException.class, () -> launch("nodeCount", 2,
                "databaseEdition", "ENTERPRISE_EDITION_EXTREME_PERFORMANCE"));
        assertEquals(List.of("ocid1.vnic.oc1.iad.vnic1"), network.detached);
        assertTrue(listed(null, null, null, null).isEmpty());
    }

    // ── Lists ──────────────────────────────────────────────────────────────────

    @Test
    void listsSortNewestFirstAndFilter() {
        StoredDbSystem older = launch("displayName", "beta");
        clock.advance(Duration.ofMinutes(1));
        StoredDbSystem newer = launch("displayName", "Alpha");
        clock.advance(Duration.ofMinutes(1));
        StoredDbSystem gone = launch("displayName", "Gone");
        service.terminate(gone.getId(), null);

        assertEquals(List.of(gone.getId(), newer.getId(), older.getId()), listed(null, null, null, null));
        assertEquals(List.of(older.getId(), newer.getId(), gone.getId()), listed(null, null, "TIMECREATED", "ASC"));
        assertEquals(List.of(newer.getId(), gone.getId(), older.getId()), listed(null, null, "DISPLAYNAME", null));
        assertEquals(List.of(older.getId()), listed("AVAILABLE", "BETA", null, null));
        assertTrue(service.list(COMPARTMENT, "OTHER-AD", filter(null, null, null, null)).isEmpty());
        assertInvalid("listDbSystemsFilterByLifecycleStateQueryParam NOPE is not valid",
                () -> listed("NOPE", null, null, null));
        assertInvalid("ListDbSystemsSortByQueryParam NOPE is not valid", () -> listed(null, null, "NOPE", null));
        assertInvalid("SortOrderQueryParam NOPE is not valid", () -> listed(null, null, null, "NOPE"));
    }

    private static DbSystemService.ListFilter filter(String state, String name, String sortBy, String sortOrder) {
        return new DbSystemService.ListFilter(state, name, sortBy, sortOrder);
    }

    private List<Object> listed(String state, String name, String sortBy, String sortOrder) {
        return service.list(COMPARTMENT, null, filter(state, name, sortBy, sortOrder)).stream()
                .map(wire -> wire.get("id")).toList();
    }

    // ── Changes ────────────────────────────────────────────────────────────────

    @Test
    void anEmptyUpdateChangesNothingAndHasNoWorkRequest() {
        StoredDbSystem system = launch();
        DbSystemService.Result result = service.update(system.getId(), Map.of(), null);
        assertNull(result.workRequestId());
        assertEquals(system.getEtag(), result.system().getEtag());
    }

    @Test
    void updateChangesWhatIsSent() {
        StoredDbSystem system = launch();
        StoredDbSystem updated = update(system, Map.of("licenseModel", "BRING_YOUR_OWN_LICENSE",
                "sshPublicKeys", List.of(KEY, KEY), "nsgIds", List.of(NSG), "freeformTags", Map.of("a", "b")));
        assertEquals("BRING_YOUR_OWN_LICENSE", updated.getAttributes().get("licenseModel"));
        assertEquals(List.of(KEY, KEY), updated.getAttributes().get("sshPublicKeys"));
        assertEquals(List.of(List.of(NSG)), network.nsgChanges);
        assertEquals(system.getAttributes().get("dataStorageSizeInGBs"),
                updated.getAttributes().get("dataStorageSizeInGBs"));
        assertNotEquals(system.getEtag(), updated.getEtag());
        assertThrows(OciException.class, () -> update(system, Map.of("nsgIds", List.of(NSG + "x"))));
        assertEquals(501, assertThrows(OciException.class,
                () -> update(system, Map.of("version", Map.of("action", "APPLY")))).getHttpStatus());
    }

    @Test
    void storageOnlyGrows() {
        StoredDbSystem system = launch();
        String tooSmall = "Either one of the values passed for the desired DATA or RECO storage have to be greater than"
                + " the current values to initiate the scale up operation.";
        assertInvalid(tooSmall, () -> update(system, Map.of("dataStorageSizeInGBs", 100)));
        assertInvalid(tooSmall, () -> update(system, Map.of("dataStorageSizeInGBs", 256)));
        assertInvalid("Scale Data Size with StorageManagement DB options having value of LVM must be one of"
                        + " [256, 512, 1024, 2048, 4096, 8192, 16384, 24576, 32768, 40960].",
                () -> update(system, Map.of("dataStorageSizeInGBs", 300)));
        DbSystemService.Result grown = service.update(system.getId(), Map.of("dataStorageSizeInGBs", 512), null);
        assertEquals(512, grown.system().getAttributes().get("dataStorageSizeInGBs"));
        assertEquals(256, grown.system().getAttributes().get("recoStorageSizeInGB"));
        assertEquals("Scale Storage", workRequests.get(grown.workRequestId()).getOperationType());
    }

    @Test
    void aResizeNeedsTheComputeModelAndANewCount() {
        StoredDbSystem system = launch();
        assertInvalid("Invalid computeModel null for shape VM.BaseDB.x86",
                () -> update(system, Map.of("computeCount", 8)));
        assertInvalid("Invalid computeModel null for shape VM.BaseDB.x86",
                () -> update(system, Map.of("cpuCoreCount", 2)));
        assertInvalid("Invalid computeModel OCPU for shape VM.BaseDB.x86",
                () -> update(system, Map.of("computeModel", "OCPU", "computeCount", 2)));
        assertInvalid("request.computeCount DbSystem already contains 4 CPU Core Count.",
                () -> update(system, Map.of("computeModel", "ECPU", "computeCount", 4)));
        // Recorded with the body the Terraform provider sends, which always has the current count in it.
        assertInvalid("request.computeCount DbSystem already contains 4 CPU Core Count.", () -> update(system,
                Map.of("computeModel", "ECPU", "computeCount", 4, "freeformTags", Map.of("a", "b"))));
        StoredDbSystem resized = update(system, Map.of("computeModel", "ECPU", "computeCount", 8));
        assertEquals(8, resized.getAttributes().get("computeCount"));
        assertEquals(2, resized.getAttributes().get("cpuCoreCount"));
        assertEquals(16, resized.getAttributes().get("memorySizeInGBs"));
        assertEquals(2, resized.getNodes().getFirst().getAttributes().get("cpuCoreCount"));
        assertEquals(system.getNodes().getFirst().getEtag(), resized.getNodes().getFirst().getEtag());
        assertInvalid("request.computeCount The compute count cannot be greater than 256.",
                () -> update(system, Map.of("computeModel", "ECPU", "computeCount", 260)));
    }

    @Test
    void aRefusedUpdateLeavesTheSystemAsItWas() {
        StoredDbSystem system = launch();
        String before = system.toWire().toString();
        assertThrows(OciException.class, () -> update(system,
                Map.of("freeformTags", Map.of("a", "b"), "dataStorageSizeInGBs", 512, "licenseModel", "NOPE")));
        assertEquals(before, service.get(system.getId()).toWire().toString());
        assertEquals(system.getEtag(), service.get(system.getId()).getEtag());
    }

    @Test
    void anotherEtagIsAConflict() {
        StoredDbSystem system = launch();
        assertRefused(409, "Conflict", "Entity Db System with ID " + system.getId() + " has a computed tag of "
                        + system.getEtag() + ", but is passed a tag of wrong",
                () -> service.update(system.getId(), Map.of(), "wrong"));
        assertRefused(409, "Conflict", "Entity Db System with ID " + system.getId() + " has a computed tag of "
                + system.getEtag() + ", but is passed a tag of wrong",
                () -> service.terminate(system.getId(), "wrong"));
        assertEquals("AVAILABLE", service.get(system.getId()).getLifecycleState());
    }

    @Test
    void aDatabaseChangesItsTagsWithoutAWorkRequest() {
        StoredDbSystem system = launch();
        String id = system.getDatabase().getId();
        DbSystemService.Result tagged = service.updateDatabase(id, Map.of("freeformTags", Map.of("a", "b")), null);
        assertNull(tagged.workRequestId());
        assertEquals(Map.of("a", "b"), tagged.system().databaseWire().get("freeformTags"));
        assertNotEquals(system.getDatabase().getEtag(), tagged.system().getDatabase().getEtag());

        DbSystemService.Result backup = service.updateDatabase(id,
                Map.of("dbBackupConfig", Map.of("autoBackupEnabled", true)), null);
        StoredWorkRequest.Resource resource = workRequests.get(backup.workRequestId()).getResources().getFirst();
        assertEquals("database", resource.getEntityType());
        assertEquals("UPDATED", resource.getActionType());
        assertEquals(id, resource.getIdentifier());
        assertThrows(OciException.class, () -> service.updateDatabase(id, Map.of("newAdminPassword", "short"), null));
        assertThrows(OciException.class, () -> service.updateDatabase(id, Map.of("dbHomeId", "x"), null));
    }

    @Test
    void terminateTakesEverythingInTheSystemWithIt() {
        StoredDbSystem system = launch("nsgIds", List.of(NSG));
        StoredWorkRequest work = workRequests.get(service.terminate(system.getId(), null));
        assertEquals(List.of("dbSystem DELETED", "dbHome DELETED", "database DELETED", "node DELETED"),
                work.getResources().stream().map(r -> r.getEntityType() + " " + r.getActionType()).toList());
        StoredDbSystem gone = service.get(system.getId());
        assertEquals("TERMINATED", gone.getLifecycleState());
        assertEquals("TERMINATED", gone.getDbHome().getLifecycleState());
        assertEquals("TERMINATED", gone.getDatabase().getLifecycleState());
        assertEquals("TERMINATED", gone.getNodes().getFirst().getLifecycleState());
        assertNull(service.terminate(system.getId(), null));
        assertEquals(List.of("ocid1.vnic.oc1.iad.vnic1"), network.detached);
        assertRefused(409, "IncorrectState", "The operation cannot be performed because the Db System with ID "
                + system.getId() + " is in the TERMINATED state.", () -> update(system, Map.of("computeCount", 8)));
        assertTrue(service.resourcesUsing(NSG).isEmpty());
        assertTrue(service.resourcesIn(TENANCY, COMPARTMENT).isEmpty());
        assertThrows(OciException.class, () -> service.nodeAction(gone.getNodes().getFirst().getId(), "STOP", null));
    }

    @Test
    void aStartedNodeCannotStartAndAStoppedOneCannotReset() {
        String node = launch().getNodes().getFirst().getId();
        assertRefused(409, "IncorrectState", "The operation cannot be performed because the Db Node with ID " + node
                + " is in the AVAILABLE state.", () -> service.nodeAction(node, "START", null));
        service.nodeAction(node, "SOFTRESET", null);
        service.nodeAction(node, "STOP", null);
        assertThrows(OciException.class, () -> service.nodeAction(node, "RESET", null));
        assertEquals("AVAILABLE",
                service.nodeAction(node, "START", null).system().getNodes().getFirst().getLifecycleState());
    }

    @Test
    void aReadSystemIsACopyAndAResetForgetsIt() {
        StoredDbSystem system = launch();
        service.get(system.getId()).getAttributes().put("hostname", "changed");
        service.get(system.getId()).getDatabase().setLifecycleState("FAILED");
        assertEquals("dbhost", service.get(system.getId()).getAttributes().get("hostname"));
        assertEquals("AVAILABLE", service.get(system.getId()).getDatabase().getLifecycleState());
        service.clear();
        assertThrows(OciException.class, () -> service.get(system.getId()));
    }
}
