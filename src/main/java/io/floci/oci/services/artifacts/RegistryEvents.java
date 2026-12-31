package io.floci.oci.services.artifacts;

import io.floci.oci.core.common.OciEvents;
import io.floci.oci.services.artifacts.model.StoredContainerRepository;

import java.util.Map;

/**
 * The events the container configuration, repositories and images emit
 * (Events/Reference/eventsproducers.htm). Of the types Oracle marks as legacy, none is sent.
 */
final class RegistryEvents {

    private final OciEvents events;

    RegistryEvents(OciEvents events) {
        this.events = events;
    }

    /** Oracle's example has no resource name or id, and the setting as a string. */
    void configurationUpdated(String tenancyId, Object createdOnFirstPush) {
        emit("updatecontainerconfiguration", tenancyId, "", "",
                Map.of("isRepositoryCreatedOnFirstPush", String.valueOf(createdOnFirstPush)));
    }

    void repository(String operation, StoredContainerRepository repository) {
        events.emit(new OciEvents.Event("com.oraclecloud.artifacts." + operation, "OCIRegistry",
                repository.getCompartmentId(), repository.getDisplayName(), repository.getId(), null,
                repository.getFreeformTags(), repository.getDefinedTags(), null));
    }

    void image(String operation, StoredContainerRepository repository, String name, String imageId, String digest) {
        emit(operation, repository.getCompartmentId(), name, imageId,
                Map.of("path", repository.getNamespace() + "/" + repository.getDisplayName(), "digest", digest));
    }

    private void emit(String operation, String compartmentId, String name, String id, Map<String, Object> details) {
        events.emit(new OciEvents.Event("com.oraclecloud.artifacts." + operation, "OCIRegistry", compartmentId,
                name, id, null, null, null, details));
    }
}
