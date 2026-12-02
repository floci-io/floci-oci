package io.floci.oci.services.compute;

import io.floci.oci.core.auth.SecurityTokenAuthority;
import io.floci.oci.services.compute.model.StoredInstance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ComputeMetadataTest {

    private ComputeMetadataController controller;
    private ComputeService service;
    private StoredInstance instance;

    @BeforeEach
    void setUp() {
        ComputeVnics vnics = mock(ComputeVnics.class);
        when(vnics.metadata("ocid1.vnic.oc1.iad.x")).thenReturn(Map.of("vnicId", "ocid1.vnic.oc1.iad.x",
                "privateIp", "10.0.0.2"));
        when(vnics.metadata("ocid1.vnic.oc1.iad.y")).thenReturn(Map.of("vnicId", "ocid1.vnic.oc1.iad.y",
                "privateIp", "10.0.1.7"));
        service = mock(ComputeService.class);
        controller = new ComputeMetadataController(service, vnics, null, new ComputeInstancePrincipals(new SecurityTokenAuthority()));
        instance = new StoredInstance();
        instance.setId("ocid1.instance.oc1.iad.x");
        instance.setTenancyId("ocid1.tenancy.oc1..t");
        instance.setRegion("us-ashburn-1");
        instance.setCompartmentId("ocid1.compartment.oc1..c");
        instance.setDisplayName("web");
        instance.setAvailabilityDomain("Floc:US-ASHBURN-AD-1");
        instance.setFaultDomain("FAULT-DOMAIN-2");
        instance.setShape("VM.Standard.E4.Flex");
        instance.setImageId("ocid1.image.oc1.iad.i");
        instance.setLifecycleState("RUNNING");
        instance.setTimeCreated("2026-11-29T10:00:00Z");
        instance.setVnicId("ocid1.vnic.oc1.iad.x");
        instance.setMetadata(Map.of("ssh_authorized_keys", "ssh-ed25519 AAAA", "role", "web"));
        instance.getAttributes().put("shapeConfig", Map.of("ocpus", 1.0));
        when(service.attachedVnicIds(instance)).thenReturn(List.of("ocid1.vnic.oc1.iad.x"));
    }

    @Test
    void instanceDocumentCarriesTheIdentityAndTheRegion() {
        Object document = controller.render(instance, "instance/");
        Map<?, ?> json = assertInstanceOf(Map.class, document);
        assertEquals("ocid1.instance.oc1.iad.x", json.get("id"));
        assertEquals("iad", json.get("region"));
        assertEquals("us-ashburn-1", json.get("canonicalRegionName"));
        assertEquals(Map.of("ssh_authorized_keys", "ssh-ed25519 AAAA", "role", "web"), json.get("metadata"));
    }

    @Test
    void fieldsAndMetadataKeysAreTextAndBlocksAreJson() {
        assertEquals("ocid1.instance.oc1.iad.x", controller.render(instance, "instance/id"));
        assertEquals("iad", controller.render(instance, "instance/region"));
        assertEquals("web", controller.render(instance, "instance/metadata/role"));
        assertEquals("us-ashburn-1", controller.render(instance, "instance/regionInfo/regionIdentifier"));
        assertEquals("IAD", controller.render(instance, "instance/regionInfo/regionKey"));
        assertEquals("oc1", controller.render(instance, "instance/regionInfo/realmKey"));
        assertEquals("1.0", controller.render(instance, "instance/shapeConfig/ocpus"));
        assertEquals(List.of(Map.of("vnicId", "ocid1.vnic.oc1.iad.x", "privateIp", "10.0.0.2")),
                controller.render(instance, "vnics/"));
        assertEquals("10.0.0.2", controller.render(instance, "vnics/0/privateIp"));
    }

    @Test
    void vnicsListsEverySecondaryVnicAfterThePrimaryOne() {
        when(service.attachedVnicIds(instance)).thenReturn(List.of("ocid1.vnic.oc1.iad.x", "ocid1.vnic.oc1.iad.y"));

        assertEquals("10.0.0.2", controller.render(instance, "vnics/0/privateIp"));
        assertEquals("ocid1.vnic.oc1.iad.y", controller.render(instance, "vnics/1/vnicId"));
        assertEquals("10.0.1.7", controller.render(instance, "vnics/1/privateIp"));
    }

    @Test
    void unknownPathsAreNotServed() {
        assertNull(controller.render(instance, "instance/nope"));
        assertNull(controller.render(instance, "identity/other.pem"));
        assertNull(controller.render(instance, "identity/cert.pem/x"));
        assertNull(controller.render(instance, ""));
    }

    @Test
    void identityServesTheInstancePrincipalCertificatesAsPem() {
        assertTrue(String.valueOf(controller.render(instance, "identity/cert.pem")).startsWith("-----BEGIN CERTIFICATE-----"));
        assertTrue(String.valueOf(controller.render(instance, "identity/key.pem")).startsWith("-----BEGIN RSA PRIVATE KEY-----"));
        assertTrue(String.valueOf(controller.render(instance, "identity/intermediate.pem"))
                .startsWith("-----BEGIN CERTIFICATE-----"));
    }
}
