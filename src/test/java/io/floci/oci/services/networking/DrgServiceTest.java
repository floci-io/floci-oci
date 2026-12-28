package io.floci.oci.services.networking;

import io.floci.core.storage.InMemoryStorage;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.workrequest.WorkRequestService;
import io.floci.oci.services.networking.model.StoredNetworkResource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;

/** DRG statuses, codes and messages are the ones real OCI answered, unless a test says inferred. */
class DrgServiceTest {

    private static final String COMPARTMENT = "ocid1.compartment.oc1..drgtest";
    private static final String VCN_COMPARTMENT = "ocid1.compartment.oc1..drgvcn";
    private static final String RULES_MESSAGE = "Rules in the route table must use a local peering gateway (LPG),"
            + " Service Gateway or private IP as a target. Or the route table can be empty (no rules).";
    private static final String NOT_FOUND = "Authorization failed or requested resource not found.";

    private NetworkingService service;
    private StoredNetworkResource drg;
    private StoredNetworkResource vcn;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = mock(EmulatorConfig.class);
        lenient().when(config.defaultRealm()).thenReturn("oc1");
        lenient().when(config.defaultRegion()).thenReturn("us-ashburn-1");
        lenient().when(config.effectiveBaseUrl()).thenReturn("http://localhost:4599");
        service = new NetworkingService(new InMemoryStorage<>(), config,
                new WorkRequestService(new InMemoryStorage<>(), config));
        drg = drg();
        vcn = vcn("10.0.0.0/16");
    }

    private StoredNetworkResource drg() {
        return service.create(NetworkKind.DRG, Map.of("compartmentId", COMPARTMENT));
    }

    private StoredNetworkResource vcn(String cidr) {
        return service.create(NetworkKind.VCN, Map.of("compartmentId", VCN_COMPARTMENT, "cidrBlock", cidr));
    }

    private StoredNetworkResource attach(StoredNetworkResource toDrg, StoredNetworkResource network) {
        return service.createDrgAttachment(Map.of("drgId", toDrg.getId(), "vcnId", network.getId()));
    }

    private StoredNetworkResource routeTable(StoredNetworkResource in, String... targets) {
        List<Map<String, String>> rules = List.of(targets).stream().map(DrgServiceTest::rule).toList();
        return service.create(NetworkKind.ROUTE_TABLE, Map.of("compartmentId", VCN_COMPARTMENT,
                "vcnId", in.getId(), "routeRules", rules));
    }

    private static Map<String, String> rule(String target) {
        return Map.of("destination", "192.168.0.0/16", "networkEntityId", target);
    }

    private StoredNetworkResource gateway(NetworkKind kind) {
        Map<String, Object> body = new HashMap<>(Map.of("compartmentId", VCN_COMPARTMENT, "vcnId", vcn.getId()));
        if (kind == NetworkKind.INTERNET_GATEWAY) {
            body.put("isEnabled", true);
        }
        if (kind == NetworkKind.SERVICE_GATEWAY) {
            body.put("services", List.of());
        }
        return service.create(kind, body);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> tables(StoredNetworkResource of) {
        return (Map<String, String>) of.getAttributes().get("defaultDrgRouteTables");
    }

    private static void refused(int status, String code, String message, Executable call) {
        OciException e = assertThrows(OciException.class, call);
        assertEquals(status + " " + code + " " + message, e.getHttpStatus() + " " + e.getCode() + " " + e.getMessage());
    }

    @Test
    void newDrgHasTwoDefaultRouteTablesAndAnExportDistribution() {
        Map<String, String> tables = tables(drg);

        assertEquals("AVAILABLE", drg.getLifecycleState());
        assertTrue(drg.getDisplayName().matches("drg\\d{14}"), drg.getDisplayName());
        assertEquals(Set.of("vcn", "ipsecTunnel", "virtualCircuit", "remotePeeringConnection"), tables.keySet());
        assertTrue(tables.get("vcn").startsWith("ocid1.drgroutetable.oc1.iad."));
        assertNotEquals(tables.get("vcn"), tables.get("ipsecTunnel"));
        assertEquals(tables.get("ipsecTunnel"), tables.get("virtualCircuit"));
        assertEquals(tables.get("ipsecTunnel"), tables.get("remotePeeringConnection"));
        assertTrue(((String) drg.getAttributes().get("defaultExportDrgRouteDistributionId"))
                .startsWith("ocid1.drgroutedistribution.oc1.iad."));
    }

    @Test
    void drgWithoutACompartmentIsNotFound() {
        refused(404, "NotAuthorizedOrNotFound", NOT_FOUND, () -> service.create(NetworkKind.DRG, Map.of()));
        refused(404, "NotAuthorizedOrNotFound", NOT_FOUND,
                () -> service.changeCompartment(NetworkKind.DRG, drg.getId(), null, null));
    }

    @Test
    void otherKindsWithoutACompartmentKeepMissingParameter() {
        refused(400, "MissingParameter", "compartmentId is required",
                () -> service.create(NetworkKind.VCN, Map.of("cidrBlock", "10.9.0.0/16")));
    }

    @Test
    void defaultRouteTableCanChangeToAnotherTableOfTheDrgAndBack() {
        String vcnTable = tables(drg).get("vcn");
        String otherTable = tables(drg).get("ipsecTunnel");

        StoredNetworkResource changed = service.update(NetworkKind.DRG, drg.getId(),
                Map.of("defaultDrgRouteTables", Map.of("vcn", otherTable)), null);
        assertEquals(otherTable, tables(changed).get("vcn"));
        assertEquals(otherTable, attach(drg, vcn).getAttributes().get("drgRouteTableId"));

        // No default names the first table any more, but it is still the DRG's.
        StoredNetworkResource back = service.update(NetworkKind.DRG, drg.getId(),
                Map.of("defaultDrgRouteTables", Map.of("vcn", vcnTable)), null);
        assertEquals(vcnTable, tables(back).get("vcn"));
        assertEquals(otherTable, tables(back).get("ipsecTunnel"));
    }

    @Test
    void routeTableOfAnotherDrgIsInvalid() {
        String foreign = tables(drg()).get("vcn");
        String message = "The requested DRG Route Table " + foreign
                + " is invalid: becauseit is scoped to a different DRG than the DRG Attachment.";
        String attachment = attach(drg, vcn).getId();
        StoredNetworkResource second = vcn("10.1.0.0/16");

        refused(400, "InvalidParameter", message, () -> service.update(NetworkKind.DRG, drg.getId(),
                Map.of("defaultDrgRouteTables", Map.of("vcn", foreign)), null));
        refused(400, "InvalidParameter", message, () -> service.createDrgAttachment(
                Map.of("drgId", drg.getId(), "vcnId", second.getId(), "drgRouteTableId", foreign)));
        refused(400, "InvalidParameter", message,
                () -> service.updateDrgAttachment(attachment, Map.of("drgRouteTableId", foreign), null));
    }

    @Test
    void staleEtagIsA400OnDrgsAndAttachments() {
        String attachment = attach(drg, vcn).getId();

        refused(400, "InvalidParameter", "Invalid ETag provided",
                () -> service.update(NetworkKind.DRG, drg.getId(), Map.of(), "stale"));
        refused(400, "InvalidParameter", "Invalid ETag provided",
                () -> service.updateDrgAttachment(attachment, Map.of(), "stale"));
        refused(400, "InvalidParameter", "Invalid ETag provided",
                () -> service.deleteDrgAttachment(attachment, "stale"));
        service.deleteDrgAttachment(attachment, service.get(NetworkKind.DRG_ATTACHMENT, attachment).getEtag());
        refused(400, "InvalidParameter", "Invalid ETag provided",
                () -> service.delete(NetworkKind.DRG, drg.getId(), "stale"));
        service.delete(NetworkKind.DRG, drg.getId(), drg.getEtag());
    }

    @Test
    void staleEtagStaysA412OnOtherKinds() {
        OciException e = assertThrows(OciException.class,
                () -> service.update(NetworkKind.VCN, vcn.getId(), Map.of(), "stale"));
        assertEquals(412, e.getHttpStatus());
    }

    @Test
    void movingADrgIsAWorkRequestAndNotToItsOwnCompartment() {
        refused(409, "IncorrectState", "Drg already belongs to the destination compartment",
                () -> service.changeCompartment(NetworkKind.DRG, drg.getId(), COMPARTMENT, null));

        NetworkingService.CompartmentMove move =
                service.changeCompartment(NetworkKind.DRG, drg.getId(), VCN_COMPARTMENT, null);
        assertEquals(VCN_COMPARTMENT, move.resource().getCompartmentId());
        assertTrue(move.workRequestId().startsWith("ocid1."));
    }

    @Test
    void attachmentTakesTheDefaultsAndTheVcnsCompartment() {
        StoredNetworkResource attachment = attach(drg, vcn);

        assertEquals("ATTACHED", attachment.getLifecycleState());
        assertTrue(attachment.getDisplayName().matches("drgattachment\\d{14}"), attachment.getDisplayName());
        assertEquals(VCN_COMPARTMENT, attachment.getCompartmentId());
        assertEquals("SUBNET_CIDRS", attachment.getAttributes().get("vcnRouteType"));
        assertEquals(tables(drg).get("vcn"), attachment.getAttributes().get("drgRouteTableId"));
        assertNull(attachment.getAttributes().get("routeTableId"));
    }

    /** Inferred: an attachment has no move of its own, so it follows its VCN and not its DRG. */
    @Test
    void attachmentMovesWithItsVcnAndNotWithItsDrg() {
        String target = "ocid1.compartment.oc1..drgmoved";
        StoredNetworkResource attachment = attach(drg, vcn);
        String etag = attachment.getEtag();
        StoredNetworkResource other = attach(drg, vcn("10.1.0.0/16"));

        service.changeCompartment(NetworkKind.DRG, drg.getId(), target, null);
        assertEquals(Set.of(attachment.getId(), other.getId()), attachmentsIn(VCN_COMPARTMENT));

        service.changeCompartment(NetworkKind.VCN, vcn.getId(), target, null);
        assertEquals(Set.of(attachment.getId()), attachmentsIn(target));
        assertEquals(Set.of(other.getId()), attachmentsIn(VCN_COMPARTMENT));
        assertNotEquals(etag, service.get(NetworkKind.DRG_ATTACHMENT, attachment.getId()).getEtag());
    }

    private Set<String> attachmentsIn(String compartmentId) {
        return service.list(NetworkKind.DRG_ATTACHMENT, compartmentId, null, null, null, null, null).stream()
                .map(StoredNetworkResource::getId)
                .collect(Collectors.toSet());
    }

    @Test
    void attachmentRequestMustNameOneDrgAndOneNetwork() {
        Map<String, Object> network = Map.of("type", "VCN", "id", vcn.getId());

        refused(400, "InvalidParameter", "drgId must not be null", () -> service.createDrgAttachment(null));
        refused(400, "InvalidParameter", "drgId must not be null",
                () -> service.createDrgAttachment(Map.of("vcnId", vcn.getId())));
        refused(400, "InvalidParameter", "The requested Either networkDetails or vcnId must be specified 'null'"
                + " is invalid for this request type.",
                () -> service.createDrgAttachment(Map.of("drgId", drg.getId())));
        refused(400, "InvalidParameter", "It is an error to set both networkDetails and vcnId, one of either parameter"
                + " must be specified", () -> service.createDrgAttachment(
                Map.of("drgId", drg.getId(), "vcnId", vcn.getId(), "networkDetails", network)));
        refused(400, "MissingParameter", "Missing Parameter", () -> service.createDrgAttachment(
                Map.of("drgId", drg.getId(), "networkDetails", Map.of("type", "VCN"))));
    }

    @Test
    void attachingAnUnknownDrgOrVcnIsNotFound() {
        refused(404, "NotAuthorizedOrNotFound", NOT_FOUND, () -> service.createDrgAttachment(
                Map.of("drgId", "ocid1.drg.oc1.iad.unknown", "vcnId", vcn.getId())));
        refused(404, "NotAuthorizedOrNotFound", NOT_FOUND, () -> service.createDrgAttachment(
                Map.of("drgId", vcn.getId(), "vcnId", vcn.getId())));
        refused(404, "NotAuthorizedOrNotFound", NOT_FOUND, () -> service.createDrgAttachment(
                Map.of("drgId", drg.getId(), "vcnId", "ocid1.vcn.oc1.iad.unknown")));
    }

    @Test
    void networkTypeMissingOrUnknownCannotBeParsed() {
        Map<String, Object> noType = Map.of("id", vcn.getId());
        refused(400, "InvalidParameter", "Unable to process JSON input", () -> service.createDrgAttachment(
                Map.of("drgId", drg.getId(), "networkDetails", noType)));
        refused(400, "InvalidParameter", "Unable to process JSON input", () -> service.createDrgAttachment(
                Map.of("drgId", drg.getId(), "networkDetails", Map.of("type", "NOPE", "id", vcn.getId()))));

        String attachment = attach(drg, vcn).getId();
        refused(400, "InvalidParameter", "Unknown Attachment Type", () -> service.updateDrgAttachment(attachment,
                Map.of("networkDetails", Map.of("vcnRouteType", "VCN_CIDRS")), null));
    }

    @ParameterizedTest
    @CsvSource({"IPSEC_TUNNEL, 400", "VIRTUAL_CIRCUIT, 400", "REMOTE_PEERING_CONNECTION, 400", "LOOPBACK, 501"})
    void otherAttachmentTypesAreRefused(String type, int status) {
        OciException e = assertThrows(OciException.class, () -> service.createDrgAttachment(
                Map.of("drgId", drg.getId(), "networkDetails", Map.of("type", type, "id", vcn.getId()))));
        assertEquals(status, e.getHttpStatus());
        assertTrue(e.getMessage().toUpperCase(Locale.ROOT).contains(type), e.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"drgNatPolicyId", "exportDrgRouteDistributionId", "doesPreserveOriginalRoutesWithNat"})
    void unemulatedAttachmentMembersAre501(String member) {
        Object value = member.startsWith("does") ? Boolean.TRUE : "ocid1.any.oc1.iad.x";
        OciException e = assertThrows(OciException.class, () -> service.createDrgAttachment(
                Map.of("drgId", drg.getId(), "vcnId", vcn.getId(), member, value)));
        assertEquals(501, e.getHttpStatus());
        assertTrue(service.list(NetworkKind.DRG_ATTACHMENT, null, null, null, null, null, null).isEmpty());
    }

    @Test
    void vcnHasOneAttachmentAndADrgHasMany() {
        attach(drg, vcn);
        String message = "Network " + vcn.getId() + " is associated with one or more entities that are in use";

        refused(409, "IncorrectState", message, () -> attach(drg, vcn));
        refused(409, "IncorrectState", message, () -> attach(drg(), vcn));
        // OCI accepts VCNs with overlapping CIDR blocks on one DRG.
        attach(drg, vcn("10.0.0.0/17"));
        assertEquals(2, service.list(NetworkKind.DRG_ATTACHMENT, null, null, null, null, null, null).size());
    }

    @Test
    void attachmentUpdateChangesNameRoutingAndTags() {
        StoredNetworkResource attachment = attach(drg, vcn);
        StoredNetworkResource table = routeTable(vcn);
        String otherTable = tables(drg).get("ipsecTunnel");

        StoredNetworkResource updated = service.updateDrgAttachment(attachment.getId(), Map.of(
                "displayName", "renamed", "drgRouteTableId", otherTable, "freeformTags", Map.of("a", "b"),
                "definedTags", Map.of("ns", Map.of("k", "v")),
                "networkDetails", Map.of("type", "VCN", "routeTableId", table.getId(), "vcnRouteType", "VCN_CIDRS")),
                attachment.getEtag());

        assertEquals("renamed", updated.getDisplayName());
        assertEquals(otherTable, updated.getAttributes().get("drgRouteTableId"));
        assertEquals(table.getId(), updated.getAttributes().get("routeTableId"));
        assertEquals("VCN_CIDRS", updated.getAttributes().get("vcnRouteType"));
        assertEquals(Map.of("a", "b"), updated.getFreeformTags());
        assertEquals(Map.of("ns", Map.of("k", "v")), updated.getDefinedTags());
        assertNotEquals(attachment.getEtag(), updated.getEtag());
        refused(400, "InvalidParameter", "Invalid VcnRouteType: NOPE", () -> service.updateDrgAttachment(
                attachment.getId(), Map.of("networkDetails", Map.of("type", "VCN", "vcnRouteType", "NOPE")), null));
    }

    @Test
    void routeTableCannotBeTakenOffAnAttachment() {
        StoredNetworkResource table = routeTable(vcn);
        String attachment = service.createDrgAttachment(Map.of("drgId", drg.getId(), "vcnId", vcn.getId(),
                "routeTableId", table.getId())).getId();
        Map<String, Object> nullTable = new HashMap<>();
        nullTable.put("routeTableId", null);

        assertEquals(table.getId(), service.updateDrgAttachment(attachment, nullTable, null)
                .getAttributes().get("routeTableId"));
        refused(400, "InvalidParameter", "routeTableId size must be between 1 and 255",
                () -> service.updateDrgAttachment(attachment, Map.of("routeTableId", ""), null));
        refused(409, "Conflict", "routetable " + table.getId() + " is still in use.",
                () -> service.delete(NetworkKind.ROUTE_TABLE, table.getId(), null));
    }

    @Test
    void twoDifferentRouteTablesAreRefused() {
        // Inferred: OCI was not asked.
        String attachment = attach(drg, vcn).getId();
        refused(400, "InvalidParameter", "routeTableId and networkDetails.routeTableId must not differ",
                () -> service.updateDrgAttachment(attachment, Map.of("routeTableId", routeTable(vcn).getId(),
                        "networkDetails", Map.of("type", "VCN", "routeTableId", routeTable(vcn).getId())), null));
    }

    @Test
    void routeTableOfAnotherVcnIsInvalid() {
        StoredNetworkResource foreign = routeTable(vcn("10.1.0.0/16"));
        refused(400, "InvalidParameter", "The Route Table with ID " + foreign.getId()
                + " is not contained within this VCN.", () -> service.createDrgAttachment(
                Map.of("drgId", drg.getId(), "vcnId", vcn.getId(), "routeTableId", foreign.getId())));
    }

    @Test
    void attachmentRouteTableMayOnlyTargetServiceGatewaysPeeringAndPrivateIps() {
        String internetGateway = gateway(NetworkKind.INTERNET_GATEWAY).getId();
        List<String> allowed = List.of(gateway(NetworkKind.SERVICE_GATEWAY).getId(),
                "ocid1.localpeeringgateway.oc1.iad.x", "ocid1.privateip.oc1.iad.x");
        StoredNetworkResource good = routeTable(vcn, allowed.toArray(String[]::new));
        StoredNetworkResource bad = routeTable(vcn, allowed.get(0), internetGateway);
        String attachment = attach(drg, vcn).getId();

        refused(400, "InvalidParameter", RULES_MESSAGE,
                () -> service.updateDrgAttachment(attachment, Map.of("routeTableId", bad.getId()), null));
        service.updateDrgAttachment(attachment, Map.of("routeTableId", good.getId()), null);

        for (String target : List.of(internetGateway, drg.getId())) {
            refused(400, "InvalidParameter", RULES_MESSAGE, () -> service.update(NetworkKind.ROUTE_TABLE,
                    good.getId(), Map.of("routeRules", List.of(rule(target))), null));
        }
        assertEquals(3, ((List<?>) service.get(NetworkKind.ROUTE_TABLE, good.getId())
                .getAttributes().get("routeRules")).size());
        // A table the attachment does not use keeps its freedom.
        service.update(NetworkKind.ROUTE_TABLE, bad.getId(), Map.of("routeRules", List.of(rule(drg.getId()))), null);
    }

    @Test
    void routeRuleNeedsAnExistingDrgButNoAttachment() {
        StoredNetworkResource table = routeTable(vcn, drg.getId());
        assertEquals(1, ((List<?>) table.getAttributes().get("routeRules")).size());

        String unknown = "ocid1.drg.oc1.iad.unknown";
        refused(400, "InvalidParameter", "Route Target Dynamic Routing Gateway(DRG) with ID " + unknown
                + " does not exist.", () -> routeTable(vcn, unknown));
    }

    @Test
    void attachedDrgAndVcnCannotBeDeletedButARouteRuleHoldsNeither() {
        StoredNetworkResource table = routeTable(vcn, drg.getId());
        String attachment = attach(drg, vcn).getId();

        refused(409, "IncorrectState", "Drg " + drg.getId() + " is associated with one or more entities that are in"
                + " use.", () -> service.delete(NetworkKind.DRG, drg.getId(), null));
        refused(409, "IncorrectState", vcn.getId() + " is associated with DRG Attachment that is in use",
                () -> service.delete(NetworkKind.VCN, vcn.getId(), null));
        service.delete(NetworkKind.DRG, drg().getId(), null);

        service.deleteDrgAttachment(attachment, null);
        service.delete(NetworkKind.DRG, drg.getId(), null);
        assertThrows(OciException.class, () -> service.get(NetworkKind.DRG_ATTACHMENT, attachment));
        assertThrows(OciException.class, () -> service.get(NetworkKind.DRG, drg.getId()));
        assertEquals(1, ((List<?>) service.get(NetworkKind.ROUTE_TABLE, table.getId())
                .getAttributes().get("routeRules")).size());
        service.delete(NetworkKind.ROUTE_TABLE, table.getId(), null);
        service.delete(NetworkKind.VCN, vcn.getId(), null);
    }
}
