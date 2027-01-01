package io.floci.oci.services.integration;

import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.OciContext;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.workrequest.StoredWorkRequest;
import io.floci.oci.core.workrequest.WorkRequestService;
import io.floci.oci.services.integration.model.StoredIntegrationInstance;
import io.floci.oci.testing.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;

class IntegrationServiceTest {

    private static final String TENANCY = "ocid1.tenancy.oc1..integrationtesttenancy";
    private static final String COMPARTMENT = "ocid1.compartment.oc1..integrationtestcompartment";
    private static final String DOMAIN = "ocid1.domain.oc1..integrationtestdomain";
    private static final String OTHER_COMPARTMENT = "ocid1.compartment.oc1..integrationtestother";

    private StorageBackend<String, StoredIntegrationInstance> storage;
    private IntegrationService service;
    private WorkRequestService workRequests;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        lenient().when(config.defaultTenancyId()).thenReturn(TENANCY);
        lenient().when(config.defaultRealm()).thenReturn("oc1");
        lenient().when(config.defaultRegion()).thenReturn("us-ashburn-1");
        lenient().when(config.hostname()).thenReturn(Optional.empty());
        workRequests = new WorkRequestService(new InMemoryStorage<>(), config);
        storage = new InMemoryStorage<>();
        service = new IntegrationService(storage, config, null, workRequests, OciContext.fromConfig(config),
                new MutableClock());
    }

    private static Map<String, Object> details(String displayName) {
        Map<String, Object> details = new HashMap<>();
        details.put("displayName", displayName);
        details.put("compartmentId", COMPARTMENT);
        details.put("integrationInstanceType", "STANDARDX");
        details.put("isByol", false);
        details.put("messagePacks", 1);
        details.put("domainId", DOMAIN);
        return details;
    }

    private static Map<String, Object> details(String key, Object value) {
        Map<String, Object> details = details("oic");
        details.put(key, value);
        return details;
    }

    private String create(Map<String, Object> details) {
        return resource(service.create(details)).getIdentifier();
    }

    private StoredWorkRequest.Resource resource(String workRequestId) {
        StoredWorkRequest workRequest = workRequests.get(IntegrationService.WR_SERVICE, workRequestId);
        assertEquals(1, workRequest.getResources().size());
        return workRequest.getResources().getFirst();
    }

    private void assertWorkRequest(String workRequestId, String operationType, String action, String instanceId) {
        StoredWorkRequest workRequest = workRequests.get(IntegrationService.WR_SERVICE, workRequestId);
        assertEquals(operationType, workRequest.getOperationType());
        assertEquals("SUCCEEDED", workRequest.getStatus());
        assertEquals("integrationInstance", resource(workRequestId).getEntityType());
        assertEquals(action, resource(workRequestId).getActionType());
        assertEquals(instanceId, resource(workRequestId).getIdentifier());
        assertEquals("/integrationInstances/" + instanceId, resource(workRequestId).getEntityUri());
    }

    private static OciException assertRefused(String code, int status, Runnable call) {
        OciException e = assertThrows(OciException.class, call::run);
        assertEquals(code, e.getCode());
        assertEquals(status, e.getHttpStatus());
        return e;
    }

    @Test
    void createAnswersWithTheWorkRequestThatNamesTheNewInstance() {
        String workRequestId = service.create(details("My OIC"));

        String id = resource(workRequestId).getIdentifier();
        assertTrue(id.startsWith("ocid1.integrationinstance.oc1.iad."), id);
        assertWorkRequest(workRequestId, "CREATE_INTEGRATION_INSTANCE", "CREATED", id);
        assertEquals(COMPARTMENT, workRequests.get(workRequestId).getCompartmentId());
        StoredIntegrationInstance instance = service.get(id);
        assertEquals("ACTIVE", instance.getLifecycleState());
        assertEquals("STANDARDX", instance.getIntegrationInstanceType());
        assertEquals("PRODUCTION", instance.getShape());
        assertEquals("UCM", instance.getConsumptionModel());
        assertEquals(1, instance.getMessagePacks());
        assertFalse(instance.isByol());
        assertFalse(instance.isFileServerEnabled());
        assertFalse(instance.isVisualBuilderEnabled());
        assertEquals(instance.getTimeCreated(), instance.getTimeUpdated());
        String label = "my-oic-" + id.substring(id.length() - 12) + "-ia";
        assertEquals("https://" + label + ".integration.us-ashburn-1.ocp.oraclecloud.com", instance.getInstanceUrl());
        assertEquals("https://design.integration.us-ashburn-1.ocp.oraclecloud.com?integrationInstance=" + label,
                instance.getInstanceDesignTimeUrl());
        assertEquals(label, instance.getIdcsInfo().get("idcsAppDisplayName"));
        Map<String, Object> idcs = instance.getIdcsInfo();
        String audience = idcs.get("idcsAppName").toString().replace("_APPID", "");
        assertTrue(audience.matches("[0-9A-F]{32}"), audience);
        assertEquals("https://" + audience + ".integration.us-ashburn-1.ocp.oraclecloud.com:443",
                idcs.get("instancePrimaryAudienceUrl"));
        assertTrue(idcs.get("idcsAppLocationUrl").toString().endsWith("/admin/v1/Apps/" + idcs.get("idcsAppId")));
        assertEquals("MONTHS_1", instance.getDataRetentionPeriod());
    }

    @Test
    void createKeepsTheSettingsItIsGiven() {
        Map<String, Object> details = details("full");
        details.put("isByol", true);
        details.put("messagePacks", 3);
        details.put("shape", "DEVELOPMENT");
        details.put("consumptionModel", "GOV");
        details.put("isFileServerEnabled", true);
        details.put("isVisualBuilderEnabled", true);
        details.put("freeformTags", Map.of("team", "apps"));
        details.put("definedTags", Map.of("ops", Map.of("cost", "42")));
        details.put("securityAttributes", Map.of("zpr", Map.of("app", Map.of("value", "x", "mode", "enforce"))));

        StoredIntegrationInstance instance = service.get(create(details));

        assertTrue(instance.isByol());
        assertEquals(3, instance.getMessagePacks());
        assertEquals("DEVELOPMENT", instance.getShape());
        assertEquals("GOV", instance.getConsumptionModel());
        assertTrue(instance.isFileServerEnabled());
        assertTrue(instance.isVisualBuilderEnabled());
        assertEquals(Map.of("team", "apps"), instance.getFreeformTags());
        assertEquals(Map.of("ops", Map.of("cost", "42")), instance.getDefinedTags());
        assertEquals(Map.of("zpr", Map.of("app", Map.of("value", "x", "mode", "enforce"))),
                instance.getSecurityAttributes());
    }

    @ParameterizedTest
    @ValueSource(strings = {"displayName", "integrationInstanceType", "isByol", "messagePacks", "domainId"})
    void createNeedsEveryMandatoryField(String field) {
        Map<String, Object> details = details("oic");
        details.remove(field);

        OciException e = assertThrows(OciException.class, () -> service.create(details));

        assertEquals("MissingParameter", e.getCode());
        assertTrue(e.getMessage().contains(field), e.getMessage());
        assertRefused("MissingParameter", 400, () -> service.create(details(" ")));
    }

    @Test
    void aMissingCompartmentIsAnInvalidParameter() {
        for (Object compartmentId : Arrays.asList(null, " ")) {
            OciException e = assertRefused("InvalidParameter", 400,
                    () -> service.create(details("compartmentId", compartmentId)));
            assertEquals("compartmentId is not available", e.getMessage());
        }
    }

    @Test
    void namesAreLimitedInLength() {
        String id = create(details("n".repeat(255)));

        assertRefused("InvalidParameter", 400, () -> service.create(details("n".repeat(256))));
        assertRefused("InvalidParameter", 400,
                () -> service.update(id, Map.of("displayName", "n".repeat(256)), null));
    }

    @Test
    void whatGetReturnsIsACopy() {
        String id = create(details("oic"));

        service.get(id).setDisplayName("changed outside");

        assertEquals("oic", service.get(id).getDisplayName());
    }

    @Test
    void theNestedValuesOfWhatIsReadAreCopiesToo() {
        Map<String, Object> details = details("oic");
        details.put("freeformTags", Map.of("team", "a"));
        details.put("definedTags", Map.of("ns", Map.of("key", "a")));
        details.put("securityAttributes", Map.of("ns", Map.of("key", "a")));
        details.put("customEndpoint", Map.of("hostname", "a.example.com"));
        details.put("alternateCustomEndpoints", List.of(Map.of("hostname", "b.example.com")));
        details.put("networkEndpointDetails", Map.of("networkEndpointType", "PUBLIC",
                "allowlistedHttpIps", List.of("192.0.2.0/24")));
        String id = create(details);
        String before = service.get(id).toWire().toString();

        for (StoredIntegrationInstance read : List.of(service.get(id),
                service.list(COMPARTMENT, null, null, null, null).getFirst())) {
            read.getFreeformTags().put("team", "b");
            read.getDefinedTags().get("ns").put("key", "b");
            read.getSecurityAttributes().get("ns").put("key", "b");
            read.getCustomEndpoint().put("hostname", "changed");
            read.getAlternateCustomEndpoints().getFirst().put("hostname", "changed");
            read.getAlternateCustomEndpoints().clear();
            ((List<?>) read.getNetworkEndpointDetails().get("allowlistedHttpIps")).clear();
            read.getIdcsInfo().clear();

            assertEquals(before, service.get(id).toWire().toString());
        }
    }

    @Test
    void createRefusesValuesTheApiDoesNotHave() {
        for (Map.Entry<String, Object> bad : List.<Map.Entry<String, Object>>of(
                Map.entry("integrationInstanceType", "BASIC"), Map.entry("shape", "TEST"),
                Map.entry("consumptionModel", "FREE"), Map.entry("messagePacks", 0),
                Map.entry("messagePacks", 1.5), Map.entry("messagePacks", "1"), Map.entry("isByol", "no"),
                Map.entry("displayName", 5), Map.entry("freeformTags", "x"),
                Map.entry("definedTags", Map.of("ops", "x")), Map.entry("alternateCustomEndpoints", "x"),
                Map.entry("customEndpoint", "x"))) {
            assertRefused("InvalidParameter", 400, () -> service.create(details(bad.getKey(), bad.getValue())));
        }
        assertEquals(List.of(), service.list(COMPARTMENT, null, null, null, null));
    }

    @Test
    void createTakesAnIdentityTokenOrADomainButNotBoth() {
        Map<String, Object> both = details("idcsAt", "token");
        Map<String, Object> token = details("idcsAt", "token");
        token.remove("domainId");

        assertRefused("InvalidParameter", 400, () -> service.create(both));
        assertDoesNotThrow(() -> service.create(details("oic")));
        assertDoesNotThrow(() -> service.create(token));
    }

    @Test
    void aBlankIdentityDomainCountsAsNone() {
        for (String blank : List.of("", " ")) {
            Map<String, Object> token = details("idcsAt", blank);
            token.remove("domainId");

            assertRefused("MissingParameter", 400, () -> service.create(details("domainId", blank)));
            assertRefused("MissingParameter", 400, () -> service.create(token));
            assertDoesNotThrow(() -> service.create(details("idcsAt", blank)));
        }
    }

    @Test
    void disasterRecoveryIsNotEmulated() {
        assertRefused("MethodNotImplemented", 501,
                () -> service.create(details("isDisasterRecoveryEnabled", true)));
        assertDoesNotThrow(() -> service.create(details("isDisasterRecoveryEnabled", false)));
    }

    @Test
    void customEndpointsNameTheInstanceHostAsTheirAlias() {
        Map<String, Object> details = details("customEndpoint",
                Map.of("hostname", "oic.example.com", "certificateSecretId", "ocid1.vaultsecret.oc1.iad.x"));
        details.put("alternateCustomEndpoints", List.of(Map.of("hostname", "alt.example.com")));

        StoredIntegrationInstance instance = service.get(create(details));

        String host = instance.getInstanceUrl().substring("https://".length());
        assertEquals(Map.of("hostname", "oic.example.com", "managedType", "CUSTOMER_MANAGED",
                "certificateSecretId", "ocid1.vaultsecret.oc1.iad.x", "alias", host), instance.getCustomEndpoint());
        assertEquals(List.of(Map.of("hostname", "alt.example.com", "managedType", "CUSTOMER_MANAGED",
                "alias", host)), instance.getAlternateCustomEndpoints());
        assertRefused("MissingParameter", 400, () -> service.create(details("customEndpoint", Map.of())));
    }

    @Test
    void networkEndpointIsReadBackWithEveryAllowList() {
        Map<String, Object> vcn = Map.of("id", "ocid1.vcn.oc1.iad.x", "allowlistedIps", List.of("10.0.0.0/16"));
        Map<String, Object> sent = Map.of("networkEndpointType", "PUBLIC",
                "allowlistedHttpIps", List.of("168.122.59.5", "10.20.30.0/26"),
                "allowlistedHttpVcns", List.of(vcn),
                "runtime", Map.of("allowlistedHttpIps", List.of("192.0.2.1")),
                "isIntegrationVcnAllowlisted", true);

        StoredIntegrationInstance instance = service.get(create(details("networkEndpointDetails", sent)));

        Map<String, Object> runtime = new HashMap<>();
        runtime.put("allowlistedHttpIps", List.of("192.0.2.1/32"));
        runtime.put("allowlistedHttpVcns", null);
        Map<String, Object> expected = new HashMap<>();
        expected.put("networkEndpointType", "PUBLIC");
        expected.put("allowlistedHttpIps", List.of("168.122.59.5/32", "10.20.30.0/26"));
        expected.put("allowlistedHttpVcns", List.of(vcn));
        expected.put("runtime", runtime);
        expected.put("designTime", null);
        expected.put("isIntegrationVcnAllowlisted", true);
        expected.put("allowlistedFileServerIps", null);
        expected.put("allowListedFileServerVcns", null);
        assertEquals(expected, instance.getNetworkEndpointDetails());
    }

    @Test
    void networkEndpointRefusesInvalidAddressesAndTypes() {
        for (Object ip : Arrays.asList("300.1.1.1", "10.0.0.0/33", "example.com", "", 5, null)) {
            Map<String, Object> list = new HashMap<>();
            list.put("allowlistedHttpIps", Arrays.asList(ip));
            Map<String, Object> top = new HashMap<>(list);
            top.put("networkEndpointType", "PUBLIC");
            assertRefused("InvalidParameter", 400, () -> service.create(details("networkEndpointDetails", top)));
            assertRefused("InvalidParameter", 400, () -> service.create(details("networkEndpointDetails",
                    Map.of("networkEndpointType", "PUBLIC", "designTime", list))));
        }
        assertRefused("InvalidParameter", 400, () -> service.create(details("networkEndpointDetails",
                Map.of("networkEndpointType", "PRIVATE"))));
        assertRefused("MissingParameter", 400, () -> service.create(details("networkEndpointDetails", Map.of())));
        assertRefused("MissingParameter", 400, () -> service.create(details("networkEndpointDetails",
                Map.of("networkEndpointType", "PUBLIC", "allowlistedHttpVcns", List.of(Map.of())))));
    }

    @Test
    void changeNetworkEndpointReplacesTheConfigurationAndAnEndpointWithoutListsClearsIt() {
        String id = create(details("oic"));
        assertNull(service.get(id).getNetworkEndpointDetails());

        String workRequestId = service.changeNetworkEndpoint(id, Map.of("networkEndpointDetails",
                Map.of("networkEndpointType", "PUBLIC", "allowlistedHttpIps", List.of("192.0.2.1"))), null);

        assertWorkRequest(workRequestId, "UPDATE_INTEGRATION_INSTANCE", "UPDATED", id);
        assertEquals(List.of("192.0.2.1/32"),
                service.get(id).getNetworkEndpointDetails().get("allowlistedHttpIps"));
        assertEquals(false, service.get(id).getNetworkEndpointDetails().get("isIntegrationVcnAllowlisted"));
        assertRefused("InvalidParameter", 400, () -> service.changeNetworkEndpoint(id, Map.of(), null));
        assertNotNull(service.get(id).getNetworkEndpointDetails());
        service.changeNetworkEndpoint(id, Map.of("networkEndpointDetails",
                Map.of("networkEndpointType", "PUBLIC", "allowlistedHttpIps", List.of())), null);
        assertNull(service.get(id).getNetworkEndpointDetails());
        service.changeNetworkEndpoint(id, Map.of("networkEndpointDetails",
                Map.of("networkEndpointType", "PUBLIC", "isIntegrationVcnAllowlisted", true)), null);
        assertEquals(true, service.get(id).getNetworkEndpointDetails().get("isIntegrationVcnAllowlisted"));
    }

    @Test
    void updateChangesOnlyWhatItNames() {
        Map<String, Object> details = details("before");
        details.put("isFileServerEnabled", true);
        details.put("isVisualBuilderEnabled", true);
        details.put("freeformTags", Map.of("team", "apps"));
        details.put("definedTags", Map.of("ops", Map.of("cost", "42")));
        details.put("securityAttributes", Map.of("zpr", Map.of("app", "x")));
        details.put("customEndpoint", Map.of("hostname", "oic.example.com"));
        details.put("alternateCustomEndpoints", List.of(Map.of("hostname", "alt.example.com")));
        String id = create(details);
        StoredIntegrationInstance before = service.get(id);

        String workRequestId = service.update(id, Map.of("displayName", "after"), null);

        assertWorkRequest(workRequestId, "UPDATE_INTEGRATION_INSTANCE", "UPDATED", id);
        StoredIntegrationInstance after = service.get(id);
        assertEquals("after", after.getDisplayName());
        assertNotEquals(before.getEtag(), after.getEtag());
        assertNotEquals(before.getTimeUpdated(), after.getTimeUpdated());
        Map<String, Object> expected = before.toWire();
        expected.put("displayName", "after");
        expected.put("timeUpdated", after.getTimeUpdated());
        assertEquals(expected, after.toWire());
    }

    @Test
    void updateReplacesEverySettingItNames() {
        String id = create(details("oic"));

        service.update(id, Map.of("integrationInstanceType", "ENTERPRISEX", "isByol", true, "messagePacks", 4,
                "isFileServerEnabled", true, "isVisualBuilderEnabled", true, "freeformTags", Map.of("a", "b"),
                "definedTags", Map.of("ops", Map.of("cost", "1")),
                "customEndpoint", Map.of("hostname", "oic.example.com")), null);

        StoredIntegrationInstance instance = service.get(id);
        assertEquals("ENTERPRISEX", instance.getIntegrationInstanceType());
        assertTrue(instance.isByol());
        assertEquals(4, instance.getMessagePacks());
        assertTrue(instance.isFileServerEnabled());
        assertTrue(instance.isVisualBuilderEnabled());
        assertEquals(Map.of("a", "b"), instance.getFreeformTags());
        assertEquals(Map.of("ops", Map.of("cost", "1")), instance.getDefinedTags());
        assertEquals("oic.example.com", instance.getCustomEndpoint().get("hostname"));
    }

    @Test
    void aRefusedUpdateChangesNothing() {
        String id = create(details("oic"));
        Map<String, Object> before = service.get(id).toWire();

        assertRefused("InvalidParameter", 400,
                () -> service.update(id, Map.of("displayName", "new", "messagePacks", 0), null));
        assertRefused("InvalidParameter", 400, () -> service.update(id, Map.of("displayName", " "), null));
        assertRefused("InvalidParameter", 400,
                () -> service.update(id, Map.of("integrationInstanceType", "BASIC"), null));
        assertRefused("NoEtagMatch", 412, () -> service.update(id, Map.of("displayName", "new"), "stale"));

        assertEquals(before, service.get(id).toWire());
        assertDoesNotThrow(() -> service.update(id, Map.of("displayName", "new"), service.get(id).getEtag()));
    }

    @Test
    void stopAndStartMoveBetweenActiveAndInactive() {
        String id = create(details("oic"));
        assertRefused("Conflict", 409, () -> service.start(id, null));

        assertWorkRequest(service.stop(id, null), "STOP_INTEGRATION_INSTANCE", "UPDATED", id);
        assertEquals("INACTIVE", service.get(id).getLifecycleState());
        assertRefused("Conflict", 409, () -> service.stop(id, null));
        OciException e = assertRefused("Conflict", 409, () -> service.update(id, Map.of("displayName", "x"), null));
        assertEquals("Unable to perform integration instance update operation. This operation is only allowed when "
                + "the integration instance is in state [Active], however the current integration instance state is "
                + "[InActive].", e.getMessage());

        assertWorkRequest(service.start(id, null), "START_INTEGRATION_INSTANCE", "UPDATED", id);
        assertEquals("ACTIVE", service.get(id).getLifecycleState());
    }

    @Test
    void extendDataRetentionRecordsThePeriod() {
        String id = create(details("oic"));

        String workRequestId = service.extendDataRetention(id, Map.of("dataRetentionPeriod", "MONTHS_6"), null);

        assertWorkRequest(workRequestId, "EXTEND_DATA_RETENTION", "UPDATED", id);
        assertEquals("MONTHS_6", service.get(id).getDataRetentionPeriod());
        assertRefused("MissingParameter", 400, () -> service.extendDataRetention(id, Map.of(), null));
        assertRefused("InvalidParameter", 400,
                () -> service.extendDataRetention(id, Map.of("dataRetentionPeriod", "MONTHS_2"), null));
    }

    @Test
    void everyEditionButHealthcareCanKeepItsDataForAShorterTime() {
        for (String type : List.of("STANDARD", "ENTERPRISE", "STANDARDX", "ENTERPRISEX")) {
            String id = create(details("integrationInstanceType", type));
            assertEquals("MONTHS_1", service.get(id).getDataRetentionPeriod());

            for (String period : List.of("MONTHS_6", "MONTHS_3", "MONTHS_1")) {
                service.extendDataRetention(id, Map.of("dataRetentionPeriod", period), null);
                assertEquals(period, service.get(id).getDataRetentionPeriod());
            }
        }
    }

    @Test
    void aHealthcareInstanceKeepsItsDataForSixMonths() {
        String id = create(details("integrationInstanceType", "HEALTHCARE"));
        assertEquals("MONTHS_6", service.get(id).getDataRetentionPeriod());

        for (String shorter : List.of("MONTHS_1", "MONTHS_3")) {
            assertRefused("InvalidParameter", 400,
                    () -> service.extendDataRetention(id, Map.of("dataRetentionPeriod", shorter), null));
        }
        service.extendDataRetention(id, Map.of("dataRetentionPeriod", "MONTHS_6"), null);

        assertEquals("MONTHS_6", service.get(id).getDataRetentionPeriod());
    }

    @Test
    void changeCompartmentMovesTheInstanceAndItsUsage() {
        String id = create(details("oic"));
        assertEquals(List.of("integration instance " + id), service.resourcesIn(TENANCY, COMPARTMENT));

        String workRequestId = service.changeCompartment(id, OTHER_COMPARTMENT, null);

        assertWorkRequest(workRequestId, "UPDATE_INTEGRATION_INSTANCE", "UPDATED", id);
        assertEquals(OTHER_COMPARTMENT, workRequests.get(workRequestId).getCompartmentId());
        assertEquals(List.of(), service.resourcesIn(TENANCY, COMPARTMENT));
        assertEquals(1, service.resourcesIn(TENANCY, OTHER_COMPARTMENT).size());
        assertEquals(1, service.list(OTHER_COMPARTMENT, null, null, null, null).size());
        assertEquals(List.of(), service.list(COMPARTMENT, null, null, null, null));
        assertRefused("InvalidParameter", 400, () -> service.changeCompartment(id, OTHER_COMPARTMENT, null));
    }

    @Test
    void aDeletedInstanceIsGone() {
        String id = create(details("oic"));
        assertRefused("RelatedResourceNotAuthorizedOrNotFound", 400, () -> service.delete(id, "stale"));
        assertEquals("ACTIVE", service.get(id).getLifecycleState());

        assertWorkRequest(service.delete(id, service.get(id).getEtag()), "DELETE_INTEGRATION_INSTANCE", "DELETED", id);

        assertEquals(List.of(), service.list(COMPARTMENT, null, null, null, null));
        assertEquals(List.of(), service.list(COMPARTMENT, null, "DELETED", null, null));
        assertEquals(List.of(), service.resourcesIn(TENANCY, COMPARTMENT));
        for (Runnable change : List.<Runnable>of(() -> service.delete(id, null), () -> service.start(id, null),
                () -> service.stop(id, null), () -> service.update(id, Map.of(), null),
                () -> service.changeCompartment(id, OTHER_COMPARTMENT, null), () -> service.get(id))) {
            assertRefused("NotAuthorizedOrNotFound", 404, change);
        }
    }

    @Test
    void listSortsNewestFirstByDefaultAndByNameWhenAsked() {
        create(details("b"));
        create(details("c"));
        service.stop(create(details("a")), null);

        assertEquals(List.of("a", "c", "b"), names(null, null));
        assertEquals(List.of("a", "c", "b"), names("TIMECREATED", null));
        assertEquals(List.of("b", "c", "a"), names(null, "ASC"));
        assertEquals(List.of("a", "b", "c"), names("DISPLAYNAME", null));
        assertEquals(List.of("c", "b", "a"), names("DISPLAYNAME", "DESC"));
        assertEquals(1, service.list(COMPARTMENT, "b", null, null, null).size());
        assertEquals(2, service.list(COMPARTMENT, null, "ACTIVE", null, null).size());
        assertEquals(1, service.list(COMPARTMENT, null, "INACTIVE", null, null).size());
        assertEquals(0, service.list(COMPARTMENT, "B", null, null, null).size());
        assertRefused("NotAuthorizedOrNotFound", 404, () -> names("timeCreated", null));
        assertRefused("NotAuthorizedOrNotFound", 404, () -> names(null, "UP"));
        assertRefused("InvalidParameter", 400, () -> service.list(COMPARTMENT, null, "GONE", null, null));
    }

    private List<String> names(String sortBy, String sortOrder) {
        return service.list(COMPARTMENT, null, null, sortBy, sortOrder).stream()
                .map(StoredIntegrationInstance::getDisplayName).toList();
    }

    @Test
    void addressesFitTheirLimitsForAnyName() {
        StoredIntegrationInstance symbols = service.get(create(details("!!!")));
        String unique = symbols.getId().substring(symbols.getId().length() - 12);
        assertTrue(symbols.getInstanceUrl().startsWith("https://" + unique + "-ia."), symbols.getInstanceUrl());

        StoredIntegrationInstance longName = service.get(create(details("n".repeat(255))));
        String label = longName.getInstanceUrl().substring("https://".length()).split("\\.")[0];
        assertTrue(label.length() <= 63, label);
        assertTrue(label.startsWith("n".repeat(40) + "-"), label);
    }

    @Test
    void clearRemovesEveryInstance() {
        String id = create(details("oic"));

        service.clear();

        assertRefused("NotAuthorizedOrNotFound", 404, () -> service.get(id));
        assertTrue(storage.keys().isEmpty());
    }
}
