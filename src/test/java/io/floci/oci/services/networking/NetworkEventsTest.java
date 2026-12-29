package io.floci.oci.services.networking;

import io.floci.core.storage.InMemoryStorage;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.NetworkReferences;
import io.floci.oci.core.common.OciEvents;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.workrequest.WorkRequestService;
import io.floci.oci.services.networking.model.StoredNetworkResource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;

class NetworkEventsTest {

    private static final String COMPARTMENT = "ocid1.compartment.oc1..networkevents";
    private static final String OTHER = "ocid1.compartment.oc1..networkeventsother";
    private static final String AD = "Floc:US-ASHBURN-AD-1";

    private final List<OciEvents.Event> events = new ArrayList<>();
    private NetworkingService service;
    private StoredNetworkResource vcn;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        lenient().when(config.defaultRealm()).thenReturn("oc1");
        lenient().when(config.defaultRegion()).thenReturn("us-ashburn-1");
        lenient().when(config.effectiveBaseUrl()).thenReturn("http://localhost:4599");
        lenient().when(config.services().networking().enabled()).thenReturn(true);
        service = new NetworkingService(new InMemoryStorage<>(), config,
                new WorkRequestService(new InMemoryStorage<>(), config), List.of(), List.of(), events::add);
        vcn = service.create(NetworkKind.VCN, Map.of("compartmentId", COMPARTMENT, "cidrBlock", "10.0.0.0/16"));
    }

    @Test
    void aVcnEmitsOneEventPerChangeAndNoneForItsDefaultsOrItsMove() {
        service.update(NetworkKind.VCN, vcn.getId(),
                Map.of("displayName", "main", "freeformTags", Map.of("env", "dev")), null);
        service.changeCompartment(NetworkKind.VCN, vcn.getId(), OTHER, null);
        service.delete(NetworkKind.VCN, vcn.getId(), null);

        assertEquals(List.of("virtualnetwork.createvcn", "virtualnetwork.updatevcn", "virtualnetwork.deletevcn"),
                emitted());
        assertEquals(new OciEvents.Event("com.oraclecloud.virtualnetwork.updatevcn", "virtualNetwork", COMPARTMENT,
                "main", vcn.getId(), null, Map.of("env", "dev"), Map.of(), null), events.get(1));
        assertEquals(OTHER, events.get(2).compartmentId());
    }

    @ParameterizedTest
    @EnumSource(value = NetworkKind.class, names = {"INTERNET_GATEWAY", "ROUTE_TABLE", "SECURITY_LIST",
            "NETWORK_SECURITY_GROUP", "DHCP_OPTIONS", "NAT_GATEWAY"})
    void aVcnResourceEmitsItsLifecycle(NetworkKind kind) {
        events.clear();
        String id = lifecycle(kind);

        String prefix = kind == NetworkKind.NAT_GATEWAY ? "natgateway." : "virtualnetwork.";
        assertEquals(List.of(prefix + "create" + kind.ocidType(), prefix + "update" + kind.ocidType(),
                prefix + "change" + kind.ocidType() + "compartment", prefix + "delete" + kind.ocidType()), emitted());
        assertEquals(id, events.getFirst().resourceId());
    }

    @Test
    void aServiceGatewayAlsoEmitsItsServicesAndBothEndsOfItsDelete() {
        events.clear();
        String serviceId = (String) service.listServices().getFirst().get("id");
        String id = service.create(NetworkKind.SERVICE_GATEWAY, body(NetworkKind.SERVICE_GATEWAY)).getId();
        service.attachService(id, serviceId, true, null);
        service.attachService(id, serviceId, false, null);
        service.delete(NetworkKind.SERVICE_GATEWAY, id, null);

        assertEquals(List.of("servicegateway.createservicegateway", "servicegateway.attachserviceid",
                "servicegateway.detachserviceid", "servicegateway.deleteservicegateway.begin",
                "servicegateway.deleteservicegateway.end"), emitted());
        assertEquals("servicegateway", events.getFirst().source());
    }

    @Test
    void drgsAndTheirAttachmentsEmitTheirEvents() {
        events.clear();
        String drg = service.create(NetworkKind.DRG, Map.of("compartmentId", COMPARTMENT)).getId();
        String attachment = service.createDrgAttachment(Map.of("drgId", drg, "vcnId", vcn.getId())).getId();
        service.updateDrgAttachment(attachment, Map.of("displayName", "hub"), null);
        service.deleteDrgAttachment(attachment, null);
        service.changeCompartment(NetworkKind.DRG, drg, OTHER, null);
        service.delete(NetworkKind.DRG, drg, null);

        assertEquals(List.of("virtualnetwork.createdrg", "virtualnetwork.createdrgattachment",
                "virtualnetwork.updatedrgattachment", "virtualnetwork.deletedrgattachment",
                "virtualnetwork.deletedrg"), emitted());
    }

    @Test
    void onlyWhatACallerAsksOfAVnicEmitsAnEvent() {
        String subnet = service.create(NetworkKind.SUBNET, Map.of("compartmentId", COMPARTMENT,
                "vcnId", vcn.getId(), "cidrBlock", "10.0.0.0/24", "availabilityDomain", AD)).getId();
        assertEquals(AD, events.getLast().availabilityDomain());
        events.clear();
        String vnic = service.attachVnic(new NetworkReferences.VnicRequest("ocid1.instance.oc1..x", COMPARTMENT, AD,
                subnet, "nic", null, List.of(), null, null, true, false, Map.of(), Map.of(), false));
        service.updateVnic(vnic, Map.of("displayName", "eth0"), null);
        String ip = service.createPrivateIp(Map.of("vnicId", vnic)).getId();
        service.updatePrivateIp(ip, Map.of("displayName", "second"), null);
        service.deletePrivateIp(ip, null);
        service.detachVnic(vnic);

        assertEquals(List.of("virtualnetwork.updatevnic", "virtualnetwork.createprivateip",
                "virtualnetwork.updateprivateip", "virtualnetwork.deleteprivateip"), emitted());
    }

    @Test
    void aRefusedRequestEmitsNoEvent() {
        service.create(NetworkKind.DHCP_OPTIONS, body(NetworkKind.DHCP_OPTIONS));
        events.clear();

        assertThrows(OciException.class, () -> service.delete(NetworkKind.VCN, vcn.getId(), null));
        assertThrows(OciException.class, () -> service.update(NetworkKind.VCN, vcn.getId(), Map.of(), "stale"));
        assertEquals(List.of(), emitted());
    }

    private String lifecycle(NetworkKind kind) {
        String id = service.create(kind, body(kind)).getId();
        service.update(kind, id, Map.of("displayName", "renamed"), null);
        service.changeCompartment(kind, id, OTHER, null);
        service.delete(kind, id, null);
        return id;
    }

    private Map<String, Object> body(NetworkKind kind) {
        Map<String, Object> body = new HashMap<>();
        body.put("compartmentId", COMPARTMENT);
        body.put("vcnId", vcn.getId());
        switch (kind) {
            case INTERNET_GATEWAY -> body.put("isEnabled", true);
            case SERVICE_GATEWAY -> body.put("services", List.of());
            case ROUTE_TABLE -> body.put("routeRules", List.of());
            case SECURITY_LIST -> {
                body.put("ingressSecurityRules", List.of());
                body.put("egressSecurityRules", List.of());
            }
            case DHCP_OPTIONS -> body.put("options",
                    List.of(Map.of("type", "DomainNameServer", "serverType", "VcnLocalPlusInternet")));
            default -> body.put("displayName", "made");
        }
        return body;
    }

    private List<String> emitted() {
        return events.stream().map(event -> event.eventType().replace("com.oraclecloud.", "")).toList();
    }
}
