package io.floci.oci.services.recovery;

import io.floci.core.storage.InMemoryStorage;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.NetworkClaims;
import io.floci.oci.core.common.NetworkReferences;
import io.floci.oci.core.common.OciContext;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.workrequest.StoredWorkRequest;
import io.floci.oci.core.workrequest.WorkRequestService;
import io.floci.oci.services.recovery.model.StoredRecoveryServiceSubnet;
import io.floci.oci.testing.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;

class RecoveryServiceTest {

    private static final String TENANCY = "ocid1.tenancy.oc1..recoverytesttenancy";
    private static final String COMPARTMENT = "ocid1.compartment.oc1..recoverytestcompartment";
    private static final String VCN = "ocid1.vcn.oc1.iad.recoverytestvcn";
    private static final String SUBNET = "ocid1.subnet.oc1.iad.recoverytestsubnet";
    private static final String OTHER_SUBNET = "ocid1.subnet.oc1.iad.recoverytestother";
    private static final String NSG = "ocid1.networksecuritygroup.oc1.iad.recoverytestnsg";

    /** Knows {@link #VCN} and VCNs named after it, its {@link #SUBNET} and {@link #OTHER_SUBNET}, and {@link #NSG}. */
    private static final NetworkReferences ONE_VCN = new NetworkReferences() {
        @Override
        public void requireVcn(String vcnId) {
            if (!vcnId.startsWith(VCN)) {
                throw OciException.relatedResourceNotAuthorizedOrNotFound(
                        "Authorization failed or requested resource not found: vcn " + vcnId);
            }
        }

        @Override
        public void requireSubnets(Collection<String> subnetIds) {
            for (String id : subnetIds) {
                if (!SUBNET.equals(id) && !OTHER_SUBNET.equals(id)) {
                    throw OciException.relatedResourceNotAuthorizedOrNotFound(
                            "Authorization failed or requested resource not found: subnet " + id);
                }
            }
        }

        @Override
        public void requireNsgs(Collection<String> nsgIds) {
            for (String id : nsgIds) {
                if (!NSG.equals(id)) {
                    throw OciException.relatedResourceNotAuthorizedOrNotFound(
                            "Authorization failed or requested resource not found: networksecuritygroup " + id);
                }
            }
        }

        @Override
        public String attachVnic(VnicRequest request) {
            throw new UnsupportedOperationException("Recovery Service subnets attach no VNICs");
        }

        @Override
        public void setVnicPrivateIp(String vnicId, String privateIp) {
            throw new UnsupportedOperationException("Recovery Service subnets attach no VNICs");
        }

        @Override
        public void detachVnic(String vnicId) {
            throw new UnsupportedOperationException("Recovery Service subnets attach no VNICs");
        }
    };

    private RecoveryService service;
    private WorkRequestService workRequests;
    private MutableClock clock;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        lenient().when(config.defaultTenancyId()).thenReturn(TENANCY);
        lenient().when(config.defaultRealm()).thenReturn("oc1");
        lenient().when(config.defaultRegion()).thenReturn("us-ashburn-1");
        lenient().when(config.hostname()).thenReturn(Optional.empty());
        workRequests = new WorkRequestService(new InMemoryStorage<>(), config);
        clock = new MutableClock();
        service = new RecoveryService(new InMemoryStorage<>(), config, null, workRequests,
                OciContext.fromConfig(config), ONE_VCN, clock);
    }

    private static Map<String, Object> createDetails(String displayName) {
        return createDetails(displayName, VCN);
    }

    private static Map<String, Object> createDetails(String displayName, String vcnId) {
        Map<String, Object> details = new HashMap<>();
        details.put("compartmentId", COMPARTMENT);
        details.put("displayName", displayName);
        details.put("vcnId", vcnId);
        details.put("subnets", List.of(SUBNET));
        return details;
    }

    @Test
    void createRecordsASucceededWorkRequestNamingTheNewSubnet() {
        RecoveryService.Created created = service.createRecoveryServiceSubnet(createDetails("rss"));

        StoredRecoveryServiceSubnet subnet = created.subnet();
        assertTrue(subnet.getId().startsWith("ocid1.recoveryservicesubnet.oc1.iad."), subnet.getId());
        assertEquals("ACTIVE", subnet.getLifecycleState());
        assertEquals(SUBNET, subnet.getSubnetId());
        assertEquals(List.of(SUBNET), subnet.getSubnets());
        StoredWorkRequest workRequest = workRequests.get(RecoveryService.WR_SERVICE, created.workRequestId());
        assertEquals("CREATE_RECOVERY_SERVICE_SUBNET", workRequest.getOperationType());
        assertEquals("SUCCEEDED", workRequest.getStatus());
        assertNotNull(workRequest.getTimeFinished());
        assertEquals(subnet.getId(), workRequest.getResources().getFirst().getIdentifier());
        assertEquals("CREATED", workRequest.getResources().getFirst().getActionType());
    }

    @Test
    void aRefusedCreateStoresNothingAndReleasesItsNetworkClaims() {
        Map<String, Object> details = createDetails("rss");
        details.put("nsgIds", List.of("ocid1.networksecuritygroup.oc1.iad.unknown"));

        OciException refused = assertThrows(OciException.class, () -> service.createRecoveryServiceSubnet(details));

        assertEquals("RelatedResourceNotAuthorizedOrNotFound", refused.getCode());
        assertTrue(service.listRecoveryServiceSubnets(COMPARTMENT, null, null, null, null, null, null).isEmpty());
        assertEquals(0, NetworkClaims.pending(SUBNET));
        assertEquals(0, NetworkClaims.pending(VCN));
    }

    @Test
    void theNetworkIsInUseUntilTheSubnetIsDeleted() {
        Map<String, Object> details = createDetails("rss");
        details.put("nsgIds", List.of(NSG));
        String id = service.createRecoveryServiceSubnet(details).subnet().getId();

        for (String networkId : List.of(VCN, SUBNET, NSG)) {
            assertEquals(List.of("recovery service subnet " + id), service.resourcesUsing(networkId), networkId);
        }
        assertEquals(List.of("recovery service subnet " + id), service.resourcesIn(TENANCY, COMPARTMENT));

        service.deleteRecoveryServiceSubnet(id, null);

        assertTrue(service.resourcesUsing(SUBNET).isEmpty());
        assertTrue(service.resourcesIn(TENANCY, COMPARTMENT).isEmpty());
        assertEquals("DELETED", service.getRecoveryServiceSubnet(id).getLifecycleState());
    }

    @Test
    void aRefusedUpdateChangesNothing() {
        String id = service.createRecoveryServiceSubnet(createDetails("rss")).subnet().getId();
        String etag = service.getRecoveryServiceSubnet(id).getEtag();

        assertThrows(OciException.class, () -> service.updateRecoveryServiceSubnet(id,
                Map.of("displayName", "renamed", "nsgIds", List.of("ocid1.networksecuritygroup.oc1.iad.unknown")),
                null));
        OciException empty = assertThrows(OciException.class, () -> service.updateRecoveryServiceSubnet(id,
                Map.of("subnets", List.of()), null));
        assertEquals("InvalidParameter", empty.getCode());
        assertEquals("Subnets is missing, at least one must be provided.", empty.getMessage());
        OciException stale = assertThrows(OciException.class, () -> service.updateRecoveryServiceSubnet(id,
                Map.of("displayName", "renamed"), "stale"));
        assertEquals(412, stale.getHttpStatus());

        StoredRecoveryServiceSubnet unchanged = service.getRecoveryServiceSubnet(id);
        assertEquals("rss", unchanged.getDisplayName());
        assertEquals(etag, unchanged.getEtag());
    }

    @Test
    void aDeletedSubnetCannotBeChangedAgain() {
        String id = service.createRecoveryServiceSubnet(createDetails("rss")).subnet().getId();
        service.deleteRecoveryServiceSubnet(id, null);

        OciException deleteAgain = assertThrows(OciException.class,
                () -> service.deleteRecoveryServiceSubnet(id, null));
        assertEquals(405, deleteAgain.getHttpStatus());
        assertEquals("MethodNotAllowed", deleteAgain.getCode());
        for (Runnable change : List.<Runnable>of(
                () -> service.updateRecoveryServiceSubnet(id, Map.of("displayName", "late"), null),
                () -> service.changeCompartment(id, COMPARTMENT, null))) {
            OciException refused = assertThrows(OciException.class, change::run);
            assertEquals(404, refused.getHttpStatus());
        }
    }

    @Test
    void listSortsNewestFirstByDefaultAndByNameAlphabetically() {
        service.createRecoveryServiceSubnet(createDetails("b", VCN + "b"));
        clock.advance(Duration.ofSeconds(1));
        service.createRecoveryServiceSubnet(createDetails("c", VCN + "c"));
        clock.advance(Duration.ofSeconds(1));
        service.createRecoveryServiceSubnet(createDetails("a", VCN + "a"));

        assertEquals(List.of("a", "c", "b"), names(service.listRecoveryServiceSubnets(
                COMPARTMENT, null, null, null, null, null, null)));
        assertEquals(List.of("a", "b", "c"), names(service.listRecoveryServiceSubnets(
                COMPARTMENT, null, null, null, null, "displayName", null)));
        assertEquals(List.of("c", "b", "a"), names(service.listRecoveryServiceSubnets(
                COMPARTMENT, null, null, null, null, "displayName", "DESC")));
    }

    private static List<String> names(List<StoredRecoveryServiceSubnet> subnets) {
        return subnets.stream().map(StoredRecoveryServiceSubnet::getDisplayName).toList();
    }
}
