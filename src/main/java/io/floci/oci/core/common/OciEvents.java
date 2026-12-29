package io.floci.oci.core.common;

import jakarta.enterprise.inject.Instance;

import java.util.Map;

/**
 * Receives the events other services emit (Object Storage and Compute state changes), so the
 * Events service can match them against rules without those services depending on it. Emitting
 * never fails the request that caused the event: an implementation logs and moves on.
 */
public interface OciEvents {

    /** Drops every event: the Events service is not there. */
    OciEvents NONE = event -> {
    };

    /** The availability domain of an event whose payload has no {@code availabilityDomain} at all. */
    String NO_AVAILABILITY_DOMAIN = "";

    void emit(Event event);

    /** The resolvable implementation, or {@link #NONE}. */
    static OciEvents of(Instance<OciEvents> instance) {
        return instance != null && instance.isResolvable() ? instance.get() : NONE;
    }

    /**
     * One state change, before it is wrapped in the CloudEvents envelope. {@code tags} carries
     * the resource's freeform and defined tags; Oracle's bucket example names the freeform field
     * {@code freeFormTags}, so the envelope builder decides the spelling. {@code availabilityDomain}
     * is null for a resource of the whole region and {@link #NO_AVAILABILITY_DOMAIN} for an event without
     * one; a null {@code resourceName} is left out too.
     */
    record Event(String eventType, String source, String compartmentId, String resourceName,
                 String resourceId, String availabilityDomain, Map<String, String> freeformTags,
                 Map<String, Map<String, Object>> definedTags, Map<String, Object> additionalDetails) {
    }
}
