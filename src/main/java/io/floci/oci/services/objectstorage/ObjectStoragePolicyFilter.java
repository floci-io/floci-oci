package io.floci.oci.services.objectstorage;

import io.floci.oci.core.common.OciErrorResponse;
import io.floci.oci.core.common.OciException;
import io.floci.oci.services.identity.policy.PolicyEnforcer;
import io.floci.oci.services.identity.policy.PolicyEvaluator.Permission;
import io.floci.oci.services.objectstorage.ObjectStoragePermissions.Operation;
import io.floci.oci.services.objectstorage.model.StoredBucket;
import jakarta.annotation.Priority;
import jakarta.inject.Inject;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.Provider;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Refuses an Object Storage request that an IAM deny policy matches, when
 * {@code floci-oci.auth.policy-enforcement} is on. The check keys on the matched
 * {@link ObjectStorageController} method, so each operation in {@link ObjectStoragePermissions} is
 * covered without a call of its own. CreateBucket is the exception: its compartment is in the request
 * body, so the controller asks.
 *
 * <p>A bucket is judged in its own compartment. A request for a bucket that does not exist is left to
 * the controller, which answers as it always does. The S3 Compatibility API and pre-authenticated
 * requests are not evaluated.
 */
@Provider
@Priority(Priorities.USER + 200)
public class ObjectStoragePolicyFilter implements ContainerRequestFilter {

    @Context
    ResourceInfo resourceInfo;

    /** Injected lazily: this filter is instantiated during Quarkus static init. */
    @Inject
    // Qualified: jakarta.ws.rs.ext.Provider is imported for the @Provider annotation.
    jakarta.inject.Provider<PolicyEnforcer> policies;

    @Inject
    jakarta.inject.Provider<ObjectStorageService> service;

    @Override
    public void filter(ContainerRequestContext ctx) {
        if (resourceInfo == null || resourceInfo.getResourceClass() != ObjectStorageController.class
                || !policies.get().enabled()) {
            return;
        }
        String method = resourceInfo.getResourceMethod().getName();
        Operation operation = ObjectStoragePermissions.BY_METHOD.get(method);
        if (operation == null || method.equals("createBucket")) {
            return;
        }
        MultivaluedMap<String, String> path = ctx.getUriInfo().getPathParameters();
        MultivaluedMap<String, String> query = ctx.getUriInfo().getQueryParameters();
        String bucketName = path.getFirst("bucketName");
        if (bucketName == null) {
            if (policies.get().denies(operation.name(), operation.alternatives(), query.getFirst("compartmentId"),
                    Map.of())) {
                ctx.abortWith(refusal(OciException.notAuthorizedOrNotFound(
                        "Authorization failed or requested resource not found.")));
            }
            return;
        }
        String objectName = path.getFirst("objectName");
        StoredBucket bucket;
        try {
            bucket = service.get().getBucket(path.getFirst("namespaceName"), bucketName);
        } catch (OciException missing) {
            return;
        }
        Map<String, String> target = new HashMap<>();
        target.put("target.bucket.name", bucketName);
        if (objectName != null) {
            target.put("target.object.name", objectName);
        }
        List<List<Permission>> alternatives = switch (method) {
            case "putObject" -> List.of(List.of(exists(bucket, objectName)
                    ? ObjectStoragePermissions.OBJECT_OVERWRITE : ObjectStoragePermissions.OBJECT_CREATE));
            case "deleteObject" -> query.containsKey("versionId")
                    ? List.of(List.of(ObjectStoragePermissions.OBJECT_VERSION_DELETE)) : operation.alternatives();
            default -> operation.alternatives();
        };
        if (policies.get().denies(operation.name(), alternatives, bucket.getCompartmentId(), target)) {
            ctx.abortWith(refusal(service.get().bucketNotFound(bucketName)));
        }
    }

    private boolean exists(StoredBucket bucket, String objectName) {
        try {
            service.get().getObject(bucket.getNamespace(), bucket.getName(), objectName);
            return true;
        } catch (OciException missing) {
            return false;
        }
    }

    private static Response refusal(OciException error) {
        return Response.status(error.getHttpStatus())
                .type(MediaType.APPLICATION_JSON)
                .entity(new OciErrorResponse(error.getCode(), error.getMessage()))
                .build();
    }
}
