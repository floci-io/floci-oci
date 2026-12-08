package io.floci.oci.services.networking;

import io.floci.core.storage.InMemoryStorage;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.NetworkReferences;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.workrequest.WorkRequestService;
import io.floci.oci.services.networking.model.StoredNetworkResource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class NetworkingPrivateIpTest {

    private static final String COMPARTMENT = "ocid1.compartment.oc1..privateiptest";
    private static final String INSTANCE = "ocid1.instance.oc1.iad.privateiptest";

    private NetworkingService service;
    private String vcnId;
    private String subnetId;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        lenient().when(config.defaultRealm()).thenReturn("oc1");
        lenient().when(config.defaultRegion()).thenReturn("us-ashburn-1");
        lenient().when(config.services().networking().enabled()).thenReturn(true);
        service = new NetworkingService(new InMemoryStorage<>(), config,
                new WorkRequestService(new InMemoryStorage<>(), config));
        vcnId = service.create(NetworkKind.VCN, Map.of("compartmentId", COMPARTMENT,
                "cidrBlocks", List.of("10.0.0.0/16"))).getId();
        subnetId = subnet("10.0.0.0/24");
    }

    private String subnet(String cidr) {
        return service.create(NetworkKind.SUBNET, Map.of("compartmentId", COMPARTMENT, "vcnId", vcnId,
                "cidrBlock", cidr)).getId();
    }

    private String vnic(String subnet, String privateIp, boolean allocate) {
        return service.attachVnic(new NetworkReferences.VnicRequest(INSTANCE, COMPARTMENT, "Floc:US-ASHBURN-AD-1",
                subnet, "eth0", "web", List.of(), null, privateIp, allocate, false, null, null));
    }

    private StoredNetworkResource secondary(String vnicId, String ipAddress) {
        Map<String, Object> body = new HashMap<>();
        body.put("vnicId", vnicId);
        body.put("displayName", "extra");
        if (ipAddress != null) {
            body.put("ipAddress", ipAddress);
        }
        return service.createPrivateIp(body);
    }

    @Test
    void theVnicsPrimaryPrivateIpIsAViewOfTheVnic() {
        String vnicId = vnic(subnetId, null, true);

        List<StoredNetworkResource> ips = service.listPrivateIps(null, null, vnicId, null, null, null);

        assertEquals(1, ips.size());
        StoredNetworkResource primary = ips.get(0);
        assertTrue(primary.getId().startsWith("ocid1.privateip.oc1.iad."));
        assertEquals("10.0.0.2", primary.getAttributes().get("ipAddress"));
        assertEquals(true, primary.getAttributes().get("isPrimary"));
        assertEquals("web", primary.getAttributes().get("hostnameLabel"));
        assertEquals(vnicId, primary.getAttributes().get("vnicId"));
        assertEquals(subnetId, primary.getAttributes().get("subnetId"));
        assertEquals("ASSIGNED", primary.getAttributes().get("ipState"));
        assertEquals("EPHEMERAL", primary.getAttributes().get("lifetime"));
        assertEquals(COMPARTMENT, primary.getCompartmentId());
        assertEquals(primary.getId(), service.getPrivateIp(primary.getId()).getId());
        assertEquals(service.get(NetworkKind.VNIC, vnicId).getEtag(), service.getPrivateIp(primary.getId()).getEtag());
    }

    @Test
    void aVnicWithoutAnAddressYetHasNoPrimaryPrivateIp() {
        String vnicId = vnic(subnetId, null, false);

        assertEquals(List.of(), service.listPrivateIps(null, subnetId, null, null, null, null));
        service.setVnicPrivateIp(vnicId, "10.0.0.9");
        assertEquals("10.0.0.9", service.listPrivateIps(null, subnetId, null, null, null, null).get(0)
                .getAttributes().get("ipAddress"));
    }

    @Test
    void secondaryPrivateIpsTakeFreeAddressesAndListAfterThePrimaryOne() {
        String vnicId = vnic(subnetId, null, true);

        StoredNetworkResource next = secondary(vnicId, null);
        StoredNetworkResource requested = secondary(vnicId, "10.0.0.40");

        assertEquals("10.0.0.3", next.getAttributes().get("ipAddress"));
        assertEquals(false, next.getAttributes().get("isPrimary"));
        assertEquals("extra", next.getDisplayName());
        assertEquals(COMPARTMENT, next.getCompartmentId());
        assertEquals(List.of("10.0.0.2", "10.0.0.3", "10.0.0.40"), addresses(
                service.listPrivateIps(null, null, vnicId, null, null, null)));
        assertEquals(List.of("10.0.0.40"), addresses(service.listPrivateIps("10.0.0.40", subnetId, null, null, null,
                null)));
        assertEquals(List.of(), service.listPrivateIps(null, null, null, "ocid1.vlan.oc1.iad.x", null, null));
        // A VNIC attached later does not take an address a secondary private IP holds.
        assertEquals("10.0.0.4", service.get(NetworkKind.VNIC, vnic(subnetId, null, true)).getAttributes()
                .get("privateIp"));
    }

    @Test
    void createRefusesWhatItCannotCreate() {
        String vnicId = vnic(subnetId, null, true);

        assertEquals("MissingParameter", assertThrows(OciException.class,
                () -> service.createPrivateIp(Map.of("displayName", "x"))).getCode());
        assertEquals("RelatedResourceNotAuthorizedOrNotFound", assertThrows(OciException.class,
                () -> service.createPrivateIp(Map.of("vnicId", "ocid1.vnic.oc1.iad.nope"))).getCode());
        assertEquals("Conflict", assertThrows(OciException.class, () -> secondary(vnicId, "10.0.0.2")).getCode());
        assertEquals("InvalidParameter", assertThrows(OciException.class, () -> secondary(vnicId, "10.9.0.5")).getCode());
        assertEquals("InvalidParameter", assertThrows(OciException.class,
                () -> service.createPrivateIp(Map.of("vnicId", vnicId, "lifetime", "PERMANENT"))).getCode());
        assertEquals("MethodNotImplemented", assertThrows(OciException.class,
                () -> service.createPrivateIp(Map.of("vnicId", vnicId, "routeTableId", "ocid1.routetable.oc1.iad.x")))
                .getCode());
        assertEquals("MissingParameter", assertThrows(OciException.class,
                () -> service.createPrivateIp(Map.of("lifetime", "RESERVED"))).getCode());
        assertEquals("MissingParameter", assertThrows(OciException.class,
                () -> service.createPrivateIp(Map.of("subnetId", subnetId))).getCode());
        assertEquals("RelatedResourceNotAuthorizedOrNotFound", assertThrows(OciException.class,
                () -> service.createPrivateIp(Map.of("subnetId", "ocid1.subnet.oc1.iad.nope", "lifetime", "RESERVED")))
                .getCode());
        assertEquals("MissingParameter", assertThrows(OciException.class,
                () -> service.listPrivateIps(null, null, null, null, null, null)).getCode());
        for (int i = 0; i < NetworkingService.MAX_SECONDARY_PRIVATE_IPS; i++) {
            secondary(vnicId, null);
        }
        assertEquals("LimitExceeded", assertThrows(OciException.class, () -> secondary(vnicId, null)).getCode());
    }

    @Test
    void updateChangesASecondaryPrivateIpAndMovesItWithinItsSubnet() {
        String vnicId = vnic(subnetId, null, true);
        String otherVnic = vnic(subnetId, null, true);
        String foreignVnic = vnic(subnet("10.0.1.0/24"), null, true);
        StoredNetworkResource ip = secondary(vnicId, null);

        assertEquals("NoEtagMatch", assertThrows(OciException.class,
                () -> service.updatePrivateIp(ip.getId(), Map.of("displayName", "y"), "stale")).getCode());
        StoredNetworkResource updated = service.updatePrivateIp(ip.getId(), Map.of("displayName", "renamed",
                "hostnameLabel", "extra", "vnicId", otherVnic, "freeformTags", Map.of("k", "v")), ip.getEtag());

        assertEquals("renamed", updated.getDisplayName());
        assertEquals("extra", updated.getAttributes().get("hostnameLabel"));
        assertEquals(otherVnic, updated.getAttributes().get("vnicId"));
        assertEquals(Map.of("k", "v"), updated.getFreeformTags());
        assertNotEquals(ip.getEtag(), updated.getEtag());
        assertEquals("InvalidParameter", assertThrows(OciException.class,
                () -> service.updatePrivateIp(ip.getId(), Map.of("vnicId", foreignVnic), null)).getCode());
        String primaryId = service.listPrivateIps(null, null, vnicId, null, null, null).get(0).getId();
        assertEquals("InvalidParameter", assertThrows(OciException.class,
                () -> service.updatePrivateIp(primaryId, Map.of("displayName", "x"), null)).getCode());
    }

    @Test
    void movingASecondaryPrivateIpRespectsTheDestinationVnicsLimit() {
        String full = vnic(subnetId, null, true);
        String other = vnic(subnetId, null, true);
        for (int i = 0; i < NetworkingService.MAX_SECONDARY_PRIVATE_IPS; i++) {
            secondary(full, null);
        }
        StoredNetworkResource moving = secondary(other, null);

        OciException refused = assertThrows(OciException.class,
                () -> service.updatePrivateIp(moving.getId(), Map.of("vnicId", full), null));

        assertEquals("LimitExceeded", refused.getCode());
        assertEquals(400, refused.getHttpStatus());
        assertEquals(other, service.getPrivateIp(moving.getId()).getAttributes().get("vnicId"));
        assertEquals(NetworkingService.MAX_SECONDARY_PRIVATE_IPS + 1,
                service.listPrivateIps(null, null, full, null, null, null).size());
        // Staying on its own VNIC is not a move, whatever that VNIC holds.
        assertEquals("kept", service.updatePrivateIp(service.listPrivateIps(null, null, full, null, null, null).get(1)
                .getId(), Map.of("vnicId", full, "displayName", "kept"), null).getDisplayName());
    }

    @Test
    void deleteRemovesASecondaryPrivateIpAndDetachRemovesThemAll() {
        String vnicId = vnic(subnetId, null, true);
        StoredNetworkResource first = secondary(vnicId, null);
        StoredNetworkResource second = secondary(vnicId, null);

        service.deletePrivateIp(first.getId(), first.getEtag());
        assertEquals("NotAuthorizedOrNotFound", assertThrows(OciException.class,
                () -> service.getPrivateIp(first.getId())).getCode());
        String primaryId = service.listPrivateIps(null, null, vnicId, null, null, null).get(0).getId();
        assertEquals("Conflict", assertThrows(OciException.class,
                () -> service.deletePrivateIp(primaryId, null)).getCode());

        service.detachVnic(vnicId);
        assertEquals("NotAuthorizedOrNotFound", assertThrows(OciException.class,
                () -> service.getPrivateIp(second.getId())).getCode());
        assertEquals("NotAuthorizedOrNotFound", assertThrows(OciException.class,
                () -> service.getPrivateIp(primaryId)).getCode());
    }

    @Test
    void aReservedPrivateIpIsHeldOnItsSubnetAssignedDetachedAndDeleted() {
        String vnicId = vnic(subnetId, null, true);
        StoredNetworkResource reserved = service.createPrivateIp(Map.of("subnetId", subnetId, "lifetime", "RESERVED",
                "displayName", "keep"));

        assertEquals("AVAILABLE", reserved.getAttributes().get("ipState"));
        assertEquals("RESERVED", reserved.getAttributes().get("lifetime"));
        assertNull(reserved.getAttributes().get("vnicId"));
        assertEquals(COMPARTMENT, reserved.getCompartmentId());
        assertEquals("10.0.0.3", reserved.getAttributes().get("ipAddress"));
        assertEquals(List.of("10.0.0.2", "10.0.0.3"), addresses(service.listPrivateIps(null, subnetId, null, null,
                null, null)));
        assertEquals(List.of("10.0.0.3"), addresses(service.listPrivateIps(null, subnetId, null, null, "AVAILABLE",
                "RESERVED")));
        assertEquals(List.of("10.0.0.2"), addresses(service.listPrivateIps(null, null, vnicId, null, null, null)));
        // A VNIC attached later does not take the reserved address.
        assertEquals("10.0.0.4", service.get(NetworkKind.VNIC, vnic(subnetId, null, true)).getAttributes()
                .get("privateIp"));
        assertEquals("InvalidParameter", assertThrows(OciException.class,
                () -> service.updatePrivateIp(reserved.getId(), Map.of("lifetime", "EPHEMERAL"), null)).getCode());

        StoredNetworkResource assigned = service.updatePrivateIp(reserved.getId(), Map.of("vnicId", vnicId,
                "lifetime", "RESERVED"), reserved.getEtag());
        assertEquals("ASSIGNED", assigned.getAttributes().get("ipState"));
        assertEquals(vnicId, assigned.getAttributes().get("vnicId"));
        assertEquals(List.of("10.0.0.2", "10.0.0.3"), addresses(service.listPrivateIps(null, null, vnicId, null,
                null, null)));

        assertEquals("NoEtagMatch", assertThrows(OciException.class,
                () -> service.detachPrivateIp(reserved.getId(), reserved.getEtag())).getCode());
        StoredNetworkResource detached = service.detachPrivateIp(reserved.getId(), assigned.getEtag());
        assertEquals("AVAILABLE", detached.getAttributes().get("ipState"));
        assertNull(detached.getAttributes().get("vnicId"));
        assertNotEquals(assigned.getEtag(), detached.getEtag());
        assertEquals(detached.getEtag(), service.detachPrivateIp(reserved.getId(), null).getEtag());

        service.deletePrivateIp(reserved.getId(), null);
        assertEquals("NotAuthorizedOrNotFound", assertThrows(OciException.class,
                () -> service.getPrivateIp(reserved.getId())).getCode());
    }

    @Test
    void aReservedPrivateIpCreatedOnAVnicOutlivesTheVnicButNotTheSubnetDelete() {
        String vnicId = vnic(subnetId, null, true);
        StoredNetworkResource ephemeral = secondary(vnicId, null);
        StoredNetworkResource reserved = service.createPrivateIp(Map.of("vnicId", vnicId, "lifetime", "RESERVED"));
        assertEquals("ASSIGNED", reserved.getAttributes().get("ipState"));
        assertEquals("InvalidParameter", assertThrows(OciException.class,
                () -> service.detachPrivateIp(ephemeral.getId(), null)).getCode());

        service.detachVnic(vnicId);

        assertEquals("NotAuthorizedOrNotFound", assertThrows(OciException.class,
                () -> service.getPrivateIp(ephemeral.getId())).getCode());
        StoredNetworkResource kept = service.getPrivateIp(reserved.getId());
        assertEquals("AVAILABLE", kept.getAttributes().get("ipState"));
        assertNull(kept.getAttributes().get("vnicId"));
        assertEquals("Conflict", assertThrows(OciException.class,
                () -> service.delete(NetworkKind.SUBNET, subnetId, null)).getCode());
        service.deletePrivateIp(reserved.getId(), null);
        service.delete(NetworkKind.SUBNET, subnetId, null);
    }

    @Test
    void anAddressWithLeadingZerosIsStoredCanonicallyAndConflictsWithItsPlainSpelling() {
        String vnicId = vnic(subnetId, null, true);
        StoredNetworkResource reserved = service.createPrivateIp(Map.of("subnetId", subnetId, "lifetime", "RESERVED",
                "ipAddress", "10.0.0.010"));

        assertEquals("10.0.0.10", reserved.getAttributes().get("ipAddress"));
        assertEquals("Conflict", assertThrows(OciException.class, () -> secondary(vnicId, "10.0.0.10")).getCode());
        assertEquals("Conflict", assertThrows(OciException.class, () -> service.createPrivateIp(Map.of(
                "subnetId", subnetId, "lifetime", "RESERVED", "ipAddress", "10.0.0.10"))).getCode());
    }

    @Test
    void aReservedPrivateIpTakesTheCompartmentOfWhatHoldsIt() {
        String tenancy = "ocid1.tenancy.oc1..privateiptest";
        String other = "ocid1.compartment.oc1..privateipother";
        String moved = "ocid1.compartment.oc1..privateipmoved";
        String vnicId = service.attachVnic(new NetworkReferences.VnicRequest(INSTANCE, other, "Floc:US-ASHBURN-AD-1",
                subnetId, "eth0", "web", List.of(), null, null, true, false, null, null));
        StoredNetworkResource reserved = service.createPrivateIp(Map.of("subnetId", subnetId, "lifetime", "RESERVED"));
        assertEquals(COMPARTMENT, reserved.getCompartmentId());

        StoredNetworkResource assigned = service.updatePrivateIp(reserved.getId(), Map.of("vnicId", vnicId), null);
        assertEquals(other, assigned.getCompartmentId());
        assertEquals(COMPARTMENT, service.detachPrivateIp(reserved.getId(), null).getCompartmentId());

        service.updatePrivateIp(reserved.getId(), Map.of("vnicId", vnicId), null);
        service.detachVnic(vnicId);
        assertEquals(COMPARTMENT, service.getPrivateIp(reserved.getId()).getCompartmentId());
        assertTrue(service.resourcesIn(tenancy, other).isEmpty());

        service.changeCompartment(NetworkKind.SUBNET, subnetId, moved, null);
        assertEquals(moved, service.getPrivateIp(reserved.getId()).getCompartmentId());
        assertFalse(service.resourcesIn(tenancy, COMPARTMENT).stream().anyMatch(r -> r.contains(reserved.getId())));
    }

    @Test
    void aVnicTakesItsSixtyFourthSecondaryPrivateIpButNotASixtyFifth() {
        String vnicId = vnic(subnetId, null, true);
        for (int i = 0; i < 63; i++) {
            secondary(vnicId, null);
        }
        StoredNetworkResource reserved = service.createPrivateIp(Map.of("subnetId", subnetId, "lifetime", "RESERVED"));
        service.updatePrivateIp(reserved.getId(), Map.of("vnicId", vnicId), null);
        StoredNetworkResource spare = service.createPrivateIp(Map.of("subnetId", subnetId, "lifetime", "RESERVED"));

        assertEquals("LimitExceeded", assertThrows(OciException.class,
                () -> service.updatePrivateIp(spare.getId(), Map.of("vnicId", vnicId), null)).getCode());
        assertEquals("LimitExceeded", assertThrows(OciException.class, () -> secondary(vnicId, null)).getCode());
    }

    private static List<Object> addresses(List<StoredNetworkResource> ips) {
        return ips.stream().map(ip -> ip.getAttributes().get("ipAddress")).toList();
    }
}
