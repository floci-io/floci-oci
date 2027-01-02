package io.floci.oci.services.compute;

import io.floci.core.storage.PersistentStorage;
import io.floci.oci.services.compute.model.StoredVnicAttachment;
import io.floci.oci.services.compute.model.StoredVolumeAttachment;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ComputeAttachmentStorageTest {

    private static final TypeReference<Map<String, StoredVnicAttachment>> VNICS = new TypeReference<>() {};
    private static final TypeReference<Map<String, StoredVolumeAttachment>> VOLUMES = new TypeReference<>() {};

    @TempDir
    Path tempDir;

    @Test
    void aVnicAttachmentSurvivesARestart() throws IOException {
        StoredVnicAttachment attachment = new StoredVnicAttachment("attachment", "instance", "compartment", "ad-1",
                "subnet", "vnic", null, 0, "ATTACHED", "2026-12-29T10:00:00Z");

        assertEquals(attachment, reloaded(VNICS, attachment));
    }

    @Test
    void aVolumeAttachmentSurvivesARestart() throws IOException {
        StoredVolumeAttachment attachment = new StoredVolumeAttachment("attachment", "instance", "volume",
                "compartment", "ad-1", "paravirtualized", "/dev/oracleoci/oraclevdb", null, false, false, false,
                "/mnt/volume", "ATTACHED", "2026-12-29T10:00:00Z", null, true);

        StoredVolumeAttachment reloaded = reloaded(VOLUMES, attachment);
        assertEquals(attachment, reloaded);
        assertTrue(reloaded.volumeCreatedDuringLaunch());
    }

    @Test
    void anOldVolumeAttachmentWithoutLaunchFlagLoadsAsFalse() throws IOException {
        Path file = tempDir.resolve("old-volume-attachments.json");
        Files.writeString(file, """
                {"attachment": {"id": "attachment", "instanceId": "instance", "volumeId": "volume",
                 "compartmentId": "compartment", "availabilityDomain": "ad-1", "attachmentType": "paravirtualized",
                 "device": "/dev/oracleoci/oraclevdb", "displayName": null, "readOnly": false, "shareable": false,
                 "pvEncryptionInTransitEnabled": false, "mountPath": "/mnt/oraclevdb", "lifecycleState": "ATTACHED",
                 "timeCreated": "2026-12-29T10:00:00Z", "workRequestId": null}}
                """);

        StoredVolumeAttachment loaded = load(file, VOLUMES).get("attachment").orElseThrow();
        assertFalse(loaded.volumeCreatedDuringLaunch());
        assertEquals("volume", loaded.volumeId());
    }

    @Test
    void anAttachmentWrittenWithItsDerivedStateStillLoads() throws IOException {
        Path file = tempDir.resolve("attachments.json");
        Files.writeString(file, """
                {"attachment": {"id": "attachment", "instanceId": "instance", "compartmentId": "compartment",
                 "availabilityDomain": "ad-1", "subnetId": "subnet", "vnicId": "vnic", "displayName": null,
                 "nicIndex": 0, "lifecycleState": "ATTACHED", "timeCreated": "2026-12-29T10:00:00Z", "live": true}}
                """);

        assertEquals("vnic", load(file, VNICS).get("attachment").orElseThrow().vnicId());
    }

    private <T> T reloaded(TypeReference<Map<String, T>> type, T value) throws IOException {
        Path file = tempDir.resolve("attachments.json");
        new PersistentStorage<>(file, type).put("attachment", value);
        assertFalse(Files.readString(file).contains("\"live\""));
        return load(file, type).get("attachment").orElseThrow();
    }

    private static <T> PersistentStorage<String, T> load(Path file, TypeReference<Map<String, T>> type) {
        PersistentStorage<String, T> storage = new PersistentStorage<>(file, type);
        storage.load();
        return storage;
    }
}
