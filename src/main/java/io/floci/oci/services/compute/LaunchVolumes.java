package io.floci.oci.services.compute;

import io.floci.oci.core.common.OciException;
import io.floci.oci.services.compute.model.StoredVolume;
import io.floci.oci.services.compute.model.StoredVolumeAttachment;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * Parses and validates {@code launchVolumeAttachments} of LaunchInstanceDetails
 * (oci-go-sdk/core/launch_attach_volume_details.go and launch_create_volume_from_attributes.go).
 */
final class LaunchVolumes {

    private static final Pattern DEVICE = Pattern.compile("/dev/oracleoci/oraclevd[a-z]{1,2}");

    private LaunchVolumes() {
    }

    record CreateDetails(long sizeInGBs, String compartmentId, String displayName, String kmsKeyId, Long vpusPerGB) {

        Map<String, Object> toCreateVolumeBody(String instanceCompartmentId, String availabilityDomain) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("compartmentId", compartmentId != null ? compartmentId : instanceCompartmentId);
            body.put("availabilityDomain", availabilityDomain);
            body.put("sizeInGBs", sizeInGBs);
            if (displayName != null) {
                body.put("displayName", displayName);
            }
            if (kmsKeyId != null) {
                body.put("kmsKeyId", kmsKeyId);
            }
            if (vpusPerGB != null) {
                body.put("vpusPerGB", vpusPerGB);
            }
            return body;
        }
    }

    record Entry(String attachmentType, String device, String displayName, boolean readOnly, boolean shareable,
                 boolean pvEncryptionInTransitEnabled, String volumeId, CreateDetails createDetails) {

        boolean createsVolume() {
            return createDetails != null;
        }

        String mountPath() {
            return ComputeService.MOUNT_ROOT + device.substring(device.lastIndexOf('/') + 1);
        }

        Entry withDevice(String assignedDevice) {
            return new Entry(attachmentType, assignedDevice, displayName, readOnly, shareable,
                    pvEncryptionInTransitEnabled, volumeId, createDetails);
        }
    }

    static String attachmentType(String type) {
        return switch (type) {
            case "paravirtualized", "iscsi", "emulated" -> type;
            case "service_determined" -> "paravirtualized";
            case "nvme" -> throw OciException.notImplemented("nvme volume attachments are not emulated by floci-oci");
            default -> throw OciException.invalidParameter("Invalid type: " + type);
        };
    }

    static void requireValidDevice(String device) {
        if (!DEVICE.matcher(device).matches()) {
            throw OciException.invalidParameter("Invalid device: " + device);
        }
    }

    /** The first of {@code /dev/oracleoci/oraclevdb} to {@code oraclevdz} not in {@code used} (inferred). */
    static String nextDevice(Set<String> used) {
        for (char letter = 'b'; letter <= 'z'; letter++) {
            String device = ComputeService.DEVICE_PREFIX + letter;
            if (!used.contains(device)) {
                return device;
            }
        }
        throw OciException.limitExceeded("No free device path is left on the instance");
    }

    /**
     * Distinct non-null compartment OCIDs referenced by the instance and any volume created at launch,
     * sorted so multiple compartment locks are always acquired in the same order.
     */
    static List<String> compartmentIds(Map<String, Object> launchBody) {
        Set<String> ids = new TreeSet<>();
        String instanceCompartment = ComputeRequests.string(launchBody, "compartmentId");
        if (instanceCompartment != null) {
            ids.add(instanceCompartment);
        }
        if (launchBody != null && launchBody.get("launchVolumeAttachments") instanceof List<?> rawEntries) {
            for (Object rawEntry : rawEntries) {
                if (rawEntry instanceof Map<?, ?> entry
                        && entry.get("launchCreateVolumeDetails") instanceof Map<?, ?> createDetails
                        && createDetails.get("compartmentId") instanceof String volumeCompartment) {
                    ids.add(volumeCompartment);
                }
            }
        }
        return new ArrayList<>(ids);
    }

    static List<Entry> parse(Map<String, Object> launchBody, String instanceId, String availabilityDomain,
                             Function<String, StoredVolume> availableVolume,
                             List<StoredVolumeAttachment> existingAttachments) {
        Object raw = launchBody.get("launchVolumeAttachments");
        if (raw == null) {
            return List.of();
        }
        if (!(raw instanceof List<?> items)) {
            throw OciException.invalidParameter("launchVolumeAttachments must be a list");
        }
        if (items.isEmpty()) {
            return List.of();
        }
        List<Entry> entries = new ArrayList<>(items.size());
        Set<String> usedDevices = new HashSet<>();
        Map<String, Boolean> seenVolumes = new HashMap<>();
        for (int i = 0; i < items.size(); i++) {
            Object item = items.get(i);
            if (!(item instanceof Map<?, ?> rawMap)) {
                throw OciException.invalidParameter("launchVolumeAttachments[" + i + "] must be an object");
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> entry = (Map<String, Object>) rawMap;
            entries.add(parseEntry(entry, i, instanceId, availabilityDomain, availableVolume,
                    existingAttachments, usedDevices, seenVolumes));
        }
        List<Entry> resolved = new ArrayList<>(entries.size());
        for (Entry entry : entries) {
            if (entry.device() == null) {
                String assigned = nextDevice(usedDevices);
                usedDevices.add(assigned);
                resolved.add(entry.withDevice(assigned));
            } else {
                resolved.add(entry);
            }
        }
        return resolved;
    }

    private static Entry parseEntry(Map<String, Object> entry, int index, String instanceId,
                                    String availabilityDomain, Function<String, StoredVolume> availableVolume,
                                    List<StoredVolumeAttachment> existingAttachments, Set<String> usedDevices,
                                    Map<String, Boolean> seenVolumes) {
        String type = ComputeRequests.requireString(entry, "type", "launchVolumeAttachments[" + index + "].type");
        String attachmentType = attachmentType(type);
        String device = ComputeRequests.string(entry, "device");
        if (device != null) {
            requireValidDevice(device);
            if (!usedDevices.add(device)) {
                throw OciException.conflict("Device " + device + " is in use on instance " + instanceId);
            }
        }
        String displayName = ComputeRequests.string(entry, "displayName");
        boolean readOnly = Boolean.TRUE.equals(entry.get("isReadOnly"));
        boolean shareable = Boolean.TRUE.equals(entry.get("isShareable"));
        boolean pvEncryption = Boolean.TRUE.equals(entry.get("isPvEncryptionInTransitEnabled"));

        String volumeId = ComputeRequests.string(entry, "volumeId");
        Map<String, Object> rawCreate = ComputeRequests.map(entry, "launchCreateVolumeDetails");
        if (volumeId != null && rawCreate != null) {
            throw OciException.invalidParameter("Specify either volumeId or launchCreateVolumeDetails, not both");
        }
        if ((volumeId == null || volumeId.isBlank()) && rawCreate == null) {
            throw OciException.missingParameter("Missing required parameter: volumeId or launchCreateVolumeDetails");
        }

        if (volumeId != null) {
            validateExistingVolume(volumeId, instanceId, availabilityDomain, shareable, availableVolume,
                    existingAttachments, seenVolumes);
            return new Entry(attachmentType, device, displayName, readOnly, shareable, pvEncryption, volumeId, null);
        }

        CreateDetails createDetails = parseCreateDetails(rawCreate);
        return new Entry(attachmentType, device, displayName, readOnly, shareable, pvEncryption, null, createDetails);
    }

    private static void validateExistingVolume(String volumeId, String instanceId, String availabilityDomain,
                                               boolean shareable, Function<String, StoredVolume> availableVolume,
                                               List<StoredVolumeAttachment> existingAttachments,
                                               Map<String, Boolean> seenVolumes) {
        StoredVolume volume = availableVolume.apply(volumeId);
        if (!volume.getAvailabilityDomain().equalsIgnoreCase(availabilityDomain)) {
            throw OciException.invalidParameter("Volume " + volumeId + " is in " + volume.getAvailabilityDomain()
                    + " and instance " + instanceId + " in " + availabilityDomain);
        }
        for (StoredVolumeAttachment existing : existingAttachments) {
            if (existing.isLive() && volumeId.equals(existing.volumeId())
                    && (!shareable || !existing.shareable())) {
                throw OciException.conflict("Volume " + volumeId + " is already attached to instance "
                        + existing.instanceId());
            }
        }
        Boolean earlierShareable = seenVolumes.get(volumeId);
        if (earlierShareable != null && (!shareable || !earlierShareable)) {
            throw OciException.conflict("Volume " + volumeId + " is already attached to instance " + instanceId);
        }
        seenVolumes.put(volumeId, shareable);
    }

    private static CreateDetails parseCreateDetails(Map<String, Object> rawCreate) {
        String creationType = ComputeRequests.requireString(rawCreate, "volumeCreationType",
                "launchCreateVolumeDetails.volumeCreationType");
        if (!"ATTRIBUTES".equals(creationType)) {
            throw OciException.invalidParameter(
                    "Invalid launchCreateVolumeDetails.volumeCreationType: " + creationType);
        }
        Long sizeInGBs = ComputeRequests.longValue(rawCreate, "sizeInGBs");
        if (sizeInGBs == null) {
            throw OciException.missingParameter("Missing required parameter: launchCreateVolumeDetails.sizeInGBs");
        }
        ComputeService.requireVolumeSize(sizeInGBs, "sizeInGBs");
        Long vpusPerGB = ComputeRequests.longValue(rawCreate, "vpusPerGB");
        if (vpusPerGB != null) {
            ComputeService.requireVpus(vpusPerGB);
        }
        String compartmentId = ComputeRequests.string(rawCreate, "compartmentId");
        if (compartmentId != null && compartmentId.isBlank()) {
            throw OciException.missingParameter(
                    "Missing required parameter: launchCreateVolumeDetails.compartmentId");
        }
        String displayName = ComputeRequests.string(rawCreate, "displayName");
        String kmsKeyId = ComputeRequests.string(rawCreate, "kmsKeyId");
        return new CreateDetails(sizeInGBs, compartmentId, displayName, kmsKeyId, vpusPerGB);
    }
}
