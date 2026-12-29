package io.floci.oci.services.notifications;

import io.floci.oci.core.common.OciEvents;
import io.floci.oci.services.notifications.model.StoredSubscription;
import io.floci.oci.services.notifications.model.StoredTopic;

/** The events topics and subscriptions emit (Events/Reference/eventsproducers.htm), whose examples have no tags. */
final class NotificationEvents {

    private static final String PRODUCER = "notification";
    /** A subscription has no name of its own: Oracle's example calls it this. */
    private static final String SUBSCRIPTION_NAME = "ons-subscription";

    private final OciEvents events;

    NotificationEvents(OciEvents events) {
        this.events = events;
    }

    void topic(String operation, StoredTopic topic) {
        emit(operation, topic.getCompartmentId(), topic.getName(), topic.getTopicId());
    }

    void subscription(String operation, StoredSubscription subscription) {
        emit(operation, subscription.getCompartmentId(), SUBSCRIPTION_NAME, subscription.getId());
    }

    private void emit(String operation, String compartmentId, String name, String id) {
        events.emit(new OciEvents.Event("com.oraclecloud." + PRODUCER + "." + operation, PRODUCER, compartmentId,
                name, id, null, null, null, null));
    }
}
