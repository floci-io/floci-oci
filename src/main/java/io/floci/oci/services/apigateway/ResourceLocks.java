package io.floci.oci.services.apigateway;

import io.floci.oci.core.common.OciException;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Resource locks on gateways and deployments (oci-go-sdk/apigateway ResourceLock). A {@code FULL}
 * lock refuses every change and the delete, a {@code DELETE} lock only the delete, unless the
 * request sets {@code isLockOverride=true}; a refused request is 409 {@code ResourceLocked}, the
 * catalog's code for a locked resource. A resource keeps at most one lock of each type (inferred).
 */
final class ResourceLocks {

    /** ResourceLockTypeEnum and AddResourceLockDetailsTypeEnum. */
    static final Set<String> TYPES = Set.of("FULL", "DELETE");

    private ResourceLocks() {
    }

    /** The locks a create body asks for, as ResourceLocks. */
    static List<Map<String, Object>> fromCreate(Map<String, Object> body, Instant now) {
        List<Map<String, Object>> locks = new ArrayList<>();
        List<?> requested = ApiGatewayRequests.list(body.get("locks"), "locks");
        if (requested != null) {
            for (Object item : requested) {
                add(locks, ApiGatewayRequests.object(item, "locks[]"), now);
            }
        }
        return locks;
    }

    /** Adds the lock AddResourceLockDetails describes, replacing one of the same type. */
    static void add(List<Map<String, Object>> locks, Map<String, Object> details, Instant now) {
        String type = type(details);
        locks.removeIf(lock -> type.equals(lock.get("type")));
        Map<String, Object> lock = new LinkedHashMap<>();
        lock.put("type", type);
        String message = ApiGatewayRequests.string(details, "message");
        if (message != null) {
            lock.put("message", message);
        }
        lock.put("timeCreated", now.toString());
        locks.add(lock);
    }

    /** Removes the lock of the type RemoveResourceLockDetails names; removing an absent one changes nothing. */
    static void remove(List<Map<String, Object>> locks, Map<String, Object> details) {
        String type = type(details);
        locks.removeIf(lock -> type.equals(lock.get("type")));
    }

    /** Refuses a change to a resource with a FULL lock. */
    static void checkUpdate(List<Map<String, Object>> locks, Boolean override, String resource) {
        check(locks, override, resource, Set.of("FULL"));
    }

    /** Refuses the delete of a resource with any lock. */
    static void checkDelete(List<Map<String, Object>> locks, Boolean override, String resource) {
        check(locks, override, resource, TYPES);
    }

    private static void check(List<Map<String, Object>> locks, Boolean override, String resource,
                              Set<String> blocking) {
        if (Boolean.TRUE.equals(override) || locks == null) {
            return;
        }
        for (Map<String, Object> lock : locks) {
            if (blocking.contains(String.valueOf(lock.get("type")))) {
                throw new OciException("ResourceLocked", resource + " has a " + lock.get("type")
                        + " lock; remove it or set isLockOverride=true", 409);
            }
        }
    }

    private static String type(Map<String, Object> details) {
        String type = ApiGatewayRequests.requireString(details, "type");
        ApiGatewayRequests.requireEnum(type, TYPES, "type");
        return type;
    }
}
