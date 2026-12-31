package io.floci.oci.services.networking;

import io.floci.oci.core.common.OciEvents;
import io.floci.oci.services.networking.model.StoredNetworkResource;

import java.util.Locale;
import java.util.Set;

/**
 * The events the network resources emit (Events/Reference/eventsproducers.htm). Oracle lists no event for
 * moving a VCN, a subnet or a DRG to another compartment, and gives only the deletion of a service gateway
 * a {@code .begin} and an {@code .end}.
 */
final class NetworkEvents {

    private static final Set<NetworkKind> NO_MOVE_EVENT = Set.of(NetworkKind.VCN, NetworkKind.SUBNET, NetworkKind.DRG);

    private final OciEvents events;

    NetworkEvents(OciEvents events) {
        this.events = events;
    }

    void created(StoredNetworkResource resource) {
        emit("create" + resource.getKind().ocidType(), resource);
    }

    void updated(StoredNetworkResource resource) {
        emit("update" + resource.getKind().ocidType(), resource);
    }

    void deleted(StoredNetworkResource resource) {
        String operation = "delete" + resource.getKind().ocidType();
        if (resource.getKind() == NetworkKind.SERVICE_GATEWAY) {
            emit(operation + ".begin", resource);
            emit(operation + ".end", resource);
        } else {
            emit(operation, resource);
        }
    }

    void moved(StoredNetworkResource resource) {
        if (!NO_MOVE_EVENT.contains(resource.getKind())) {
            emit("change" + resource.getKind().ocidType() + "compartment", resource);
        }
    }

    void serviceAttached(StoredNetworkResource gateway) {
        emit("attachserviceid", gateway);
    }

    void serviceDetached(StoredNetworkResource gateway) {
        emit("detachserviceid", gateway);
    }

    private void emit(String operation, StoredNetworkResource resource) {
        String producer = switch (resource.getKind()) {
            case NAT_GATEWAY -> "natgateway";
            case SERVICE_GATEWAY -> "servicegateway";
            default -> "virtualNetwork";
        };
        String type = "com.oraclecloud." + producer.toLowerCase(Locale.ROOT);
        events.emit(new OciEvents.Event(type + "." + operation, producer, resource.getCompartmentId(),
                resource.getDisplayName(), resource.getId(),
                (String) resource.getAttributes().get("availabilityDomain"), resource.getFreeformTags(),
                resource.getDefinedTags(), null));
    }
}
