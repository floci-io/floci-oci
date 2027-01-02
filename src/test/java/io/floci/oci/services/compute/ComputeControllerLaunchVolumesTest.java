package io.floci.oci.services.compute;

import io.floci.oci.core.common.OciException;
import io.floci.oci.services.compute.model.StoredInstance;
import io.floci.oci.services.identity.CompartmentValidator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ComputeControllerLaunchVolumesTest {

    private ComputeService service;
    private CompartmentValidator compartments;
    private ComputeController controller;

    @BeforeEach
    void setUp() {
        service = mock(ComputeService.class);
        compartments = mock(CompartmentValidator.class);
        controller = new ComputeController(service, null, null, compartments, null);
    }

    @Test
    void launchValidatesAndReleasesDistinctLaunchVolumeCompartments() {
        CompartmentValidator.Use instUse = mock(CompartmentValidator.Use.class);
        CompartmentValidator.Use volUse = mock(CompartmentValidator.Use.class);
        when(compartments.useInBody("ocid1.compartment.oc1..a")).thenReturn(instUse);
        when(compartments.useInBody("ocid1.compartment.oc1..b")).thenReturn(volUse);

        StoredInstance instance = new StoredInstance();
        instance.setId("ocid1.instance.oc1.iad.1");
        instance.setRegion("us-ashburn-1");
        instance.setEtag("e1");
        when(service.launch(anyMap())).thenReturn(new ComputeService.Changed(instance, "wr-1"));

        Map<String, Object> body = new HashMap<>();
        body.put("compartmentId", "ocid1.compartment.oc1..a");
        body.put("launchVolumeAttachments", List.of(Map.of(
                "type", "paravirtualized",
                "launchCreateVolumeDetails", Map.of(
                        "volumeCreationType", "ATTRIBUTES",
                        "sizeInGBs", 50,
                        "compartmentId", "ocid1.compartment.oc1..b"))));

        controller.launch(body);

        verify(compartments).useInBody("ocid1.compartment.oc1..a");
        verify(compartments).useInBody("ocid1.compartment.oc1..b");
        verify(service).launch(body);
        verify(instUse).close();
        verify(volUse).close();
    }

    @Test
    void launchClosesEarlierCompartmentLockWhenVolumeCompartmentIsInvalid() {
        CompartmentValidator.Use instUse = mock(CompartmentValidator.Use.class);
        when(compartments.useInBody("ocid1.compartment.oc1..a")).thenReturn(instUse);
        when(compartments.useInBody("ocid1.compartment.oc1..missing"))
                .thenThrow(OciException.relatedResourceNotAuthorizedOrNotFound("missing"));

        Map<String, Object> body = new HashMap<>();
        body.put("compartmentId", "ocid1.compartment.oc1..a");
        body.put("launchVolumeAttachments", List.of(Map.of(
                "type", "paravirtualized",
                "launchCreateVolumeDetails", Map.of(
                        "volumeCreationType", "ATTRIBUTES",
                        "sizeInGBs", 50,
                        "compartmentId", "ocid1.compartment.oc1..missing"))));

        OciException error = assertThrows(OciException.class, () -> controller.launch(body));
        assertEquals(400, error.getHttpStatus());
        verify(instUse).close();
        verify(service, never()).launch(anyMap());
    }

    @Test
    void terminateForwardsPreserveDataVolumesCreatedAtLaunch() {
        when(service.terminate("ocid1.instance.oc1.iad.1", "etag-1", true, false)).thenReturn("wr-2");

        controller.terminate("ocid1.instance.oc1.iad.1", "etag-1", true, false);

        verify(service).terminate("ocid1.instance.oc1.iad.1", "etag-1", true, false);
    }
}
