package io.floci.oci.services.identity;

import io.floci.oci.core.common.OciEvents;
import io.floci.oci.services.identity.model.StoredGroup;
import io.floci.oci.services.identity.model.StoredPolicy;
import io.floci.oci.services.identity.model.StoredUser;
import io.floci.oci.services.identity.model.StoredUserGroupMembership;

import java.util.Map;

/**
 * The events the IAM resources emit (Events/Reference/eventsproducers.htm). Oracle lists none for compartments.
 * Its table spells the types {@code identityControlPlane} and some of its examples
 * {@code identitycontrolplane}: the table's spelling is used.
 */
final class IdentityEvents {

    private static final String PRODUCER = "identityControlPlane";

    private final OciEvents events;

    IdentityEvents(OciEvents events) {
        this.events = events;
    }

    void user(String operation, StoredUser user) {
        emit(operation, user.getCompartmentId(), user.getName(), user.getId(), user.getFreeformTags(),
                user.getDefinedTags(), null);
    }

    void group(String operation, StoredGroup group) {
        emit(operation, group.getCompartmentId(), group.getName(), group.getId(), group.getFreeformTags(),
                group.getDefinedTags(), null);
    }

    void policy(String operation, StoredPolicy policy) {
        emit(operation, policy.getCompartmentId(), policy.getName(), policy.getId(), policy.getFreeformTags(),
                policy.getDefinedTags(), null);
    }

    /** Oracle's example names the group, with the membership's OCID as the resource. */
    void membership(String operation, StoredGroup group, StoredUserGroupMembership membership) {
        emit(operation, membership.getCompartmentId(), group.getName(), membership.getId(), null, null,
                Map.of("userId", membership.getUserId(), "groupId", membership.getGroupId()));
    }

    /** Oracle's example names the user, with the credential's id as the resource. */
    void credential(String operation, StoredUser user, String credentialId) {
        emit(operation, user.getCompartmentId(), user.getName(), credentialId, null, null,
                Map.of("userId", user.getId()));
    }

    private void emit(String operation, String compartmentId, String name, String id,
                      Map<String, String> freeformTags, Map<String, Map<String, Object>> definedTags,
                      Map<String, Object> details) {
        events.emit(new OciEvents.Event("com.oraclecloud." + PRODUCER + "." + operation, PRODUCER, compartmentId,
                name, id, null, freeformTags, definedTags, details));
    }
}
