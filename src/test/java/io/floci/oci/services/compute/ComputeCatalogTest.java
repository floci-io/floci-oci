package io.floci.oci.services.compute;

import io.floci.oci.core.common.OciException;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class ComputeCatalogTest {

    @Test
    void imageOcidsAreStablePerRegionAndDistinct() {
        Set<String> ids = new HashSet<>();
        for (ComputeCatalog.Image image : ComputeCatalog.IMAGES) {
            String id = image.id("oc1", "iad");
            assertEquals(id, image.id("oc1", "iad"));
            assertTrue(id.startsWith("ocid1.image.oc1.iad."));
            assertEquals(60, id.substring("ocid1.image.oc1.iad.".length()).length());
            assertNotEquals(id, image.id("oc1", "phx"));
            ids.add(id);
        }
        assertEquals(ComputeCatalog.IMAGES.size(), ids.size());
    }

    @Test
    void theDefaultUsersFollowThePlatformImagesPage() {
        for (ComputeCatalog.Image image : ComputeCatalog.IMAGES) {
            assertEquals(image.family() == ComputeCatalog.Family.UBUNTU ? "ubuntu" : "opc", image.defaultUser());
        }
    }

    @Test
    void aFlexibleShapeDefaultsItsMemoryAndChecksTheBounds() {
        ComputeCatalog.Shape e4 = ComputeCatalog.shape("VM.Standard.E4.Flex").orElseThrow();
        Map<String, Object> config = ComputeCatalog.shapeConfig(e4, Map.of("ocpus", 2));
        assertEquals(2.0, config.get("ocpus"));
        assertEquals(32.0, config.get("memoryInGBs"));
        assertEquals(4, config.get("vcpus"));
        assertEquals(1.0, ComputeCatalog.shapeConfig(e4, null).get("ocpus"));
        assertThrows(OciException.class, () -> ComputeCatalog.shapeConfig(e4, Map.of("ocpus", 65)));
        assertThrows(OciException.class, () -> ComputeCatalog.shapeConfig(e4, Map.of("ocpus", 1, "memoryInGBs", 65)));
        assertThrows(OciException.class, () -> ComputeCatalog.shapeConfig(e4, Map.of("ocpus", "two")));
    }

    @Test
    void aFixedShapeHasExactlyItsOwnSize() {
        ComputeCatalog.Shape micro = ComputeCatalog.shape("VM.Standard.E2.1.Micro").orElseThrow();
        Map<String, Object> config = ComputeCatalog.shapeConfig(micro, null);
        assertEquals(1.0, config.get("ocpus"));
        assertEquals(1.0, config.get("memoryInGBs"));
        assertThrows(OciException.class, () -> ComputeCatalog.shapeConfig(micro, Map.of("ocpus", 2)));
        assertEquals(false, micro.toWire().get("isFlexible"));
        assertNull(micro.toWire().get("ocpuOptions"));
    }
}
