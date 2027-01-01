package io.floci.oci.services.compute;

import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.common.RequestContextPropagation;
import io.floci.oci.services.compute.model.StoredInstance;
import io.floci.oci.services.networking.NetworkingService;
import io.floci.oci.services.networking.model.StoredNetworkResource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Where traffic for an instance or private IP goes. */
class ComputeBackendTargetsTest {

    private static final String TENANCY = "ocid1.tenancy.oc1..test";
    private static final String REGION = "us-ashburn-1";
    private static final String INSTANCE = "ocid1.instance.oc1.iad.web";
    private static final String VNIC = "ocid1.vnic.oc1.iad.web";
    private static final String PRIVATE_IP = "ocid1.privateip.oc1.iad.web";

    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final ComputeService compute = mock(ComputeService.class);
    private final NetworkingService networking = mock(NetworkingService.class);
    private final RequestContextPropagation partitions = mock(RequestContextPropagation.class);
    private final StoredInstance instance = new StoredInstance();
    private ComputeBackendTargets targets;

    @BeforeEach
    void setUp() {
        when(config.services().compute().enabled()).thenReturn(true);
        when(config.services().networking().enabled()).thenReturn(true);
        instance.setId(INSTANCE);
        instance.setRegion(REGION);
        instance.setPrivateIp("10.0.0.2");
        when(compute.liveInstance(any(), any())).thenReturn(Optional.empty());
        when(compute.liveInstanceOfVnic(any(), any())).thenReturn(Optional.empty());
        when(compute.liveInstance(TENANCY, INSTANCE)).thenReturn(Optional.of(instance));
        when(networking.getPrivateIp(any())).thenThrow(OciException.notAuthorizedOrNotFound("missing"));
        StoredNetworkResource privateIp = new StoredNetworkResource();
        privateIp.setAttributes(Map.of("vnicId", VNIC, "ipAddress", "10.0.0.7"));
        doReturn(privateIp).when(networking).getPrivateIp(PRIVATE_IP);
        doAnswer(call -> {
            call.getArgument(2, Runnable.class).run();
            return null;
        }).when(partitions).runAs(eq(TENANCY), eq(REGION), any());
        targets = new ComputeBackendTargets(config, compute, networking, partitions);
    }

    @Test
    void anInstanceIsReachedAtItsContainerAndOtherwiseAtItsPrivateIp() {
        assertEquals(Optional.of("10.0.0.2"), targets.address(TENANCY, REGION, INSTANCE));

        instance.setContainerIp("172.17.0.5");

        assertEquals(Optional.of("172.17.0.5"), targets.address(TENANCY, REGION, INSTANCE));
    }

    @Test
    void aPrivateIpIsReachedAtTheContainerOfItsInstance() {
        assertEquals(Optional.of("10.0.0.7"), targets.address(TENANCY, REGION, PRIVATE_IP));

        instance.setContainerIp("172.17.0.5");
        when(compute.liveInstanceOfVnic(TENANCY, VNIC)).thenReturn(Optional.of(instance));

        assertEquals(Optional.of("172.17.0.5"), targets.address(TENANCY, REGION, PRIVATE_IP));
    }

    @Test
    void whatIsGoneOrInAnotherRegionHasNoAddress() {
        assertEquals(Optional.empty(), targets.address(TENANCY, "us-phoenix-1", INSTANCE));
        assertEquals(Optional.empty(), targets.address("ocid1.tenancy.oc1..other", REGION, INSTANCE));
        assertEquals(Optional.empty(), targets.address(TENANCY, REGION, "ocid1.privateip.oc1.iad.gone"));
    }

    @Test
    void onlyKnownTargetsAreAcceptedUnlessTheirServiceIsOff() {
        targets.requireTarget(TENANCY, REGION, INSTANCE);
        targets.requireTarget(TENANCY, REGION, PRIVATE_IP);
        assertUnknown(REGION, "ocid1.instance.oc1.iad.gone");
        assertUnknown("us-phoenix-1", INSTANCE);
        assertUnknown(REGION, "ocid1.privateip.oc1.iad.gone");
        assertUnknown(REGION, VNIC);

        when(config.services().compute().enabled()).thenReturn(false);
        when(config.services().networking().enabled()).thenReturn(false);

        targets.requireTarget(TENANCY, REGION, "ocid1.instance.oc1.iad.gone");
        targets.requireTarget(TENANCY, REGION, "ocid1.privateip.oc1.iad.gone");
        assertUnknown(REGION, VNIC);
    }

    private void assertUnknown(String region, String targetId) {
        OciException refused = assertThrows(OciException.class,
                () -> targets.requireTarget(TENANCY, region, targetId));
        assertEquals("RelatedResourceNotAuthorizedOrNotFound", refused.getCode());
        assertEquals(400, refused.getHttpStatus());
    }
}
