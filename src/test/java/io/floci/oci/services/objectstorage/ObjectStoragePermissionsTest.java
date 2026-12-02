package io.floci.oci.services.objectstorage;

import jakarta.ws.rs.HttpMethod;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ObjectStoragePermissionsTest {

    /** Operations no deny policy is evaluated for: see {@link ObjectStoragePermissions#BY_METHOD}. */
    private static final Set<String> NOT_EVALUATED = Set.of("getNamespace", "getWorkRequest", "listWorkRequests",
            "listWorkRequestErrors", "listWorkRequestLogs");

    @Test
    void everyControllerOperationHasItsPermissionsOrIsListedAsNotEvaluated() {
        Set<String> operations = Arrays.stream(ObjectStorageController.class.getDeclaredMethods())
                .filter(method -> Arrays.stream(method.getAnnotations())
                        .anyMatch(annotation -> annotation.annotationType().isAnnotationPresent(HttpMethod.class)))
                .map(Method::getName)
                .collect(Collectors.toCollection(TreeSet::new));

        Set<String> covered = new TreeSet<>(ObjectStoragePermissions.BY_METHOD.keySet());
        covered.addAll(NOT_EVALUATED);
        assertEquals(operations, covered);
    }
}
