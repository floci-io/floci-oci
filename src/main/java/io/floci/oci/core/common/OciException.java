package io.floci.oci.core.common;

/**
 * Domain exception carrying the OCI service error code and HTTP status.
 * Rendered on the wire by {@link OciExceptionMapper} as
 * {@code {"code": "...", "message": "..."}} plus the {@code opc-request-id} header.
 *
 * <p>OCI SDKs retry 429/500/502/503/504 by default — do not emit those statuses casually.
 */
public class OciException extends RuntimeException {

    private final String code;
    private final int httpStatus;

    public OciException(String code, String message, int httpStatus) {
        super(message);
        this.code = code;
        this.httpStatus = httpStatus;
    }

    public String getCode() {
        return code;
    }

    public int getHttpStatus() {
        return httpStatus;
    }

    public static OciException notAuthenticated(String message) {
        return new OciException("NotAuthenticated", message, 401);
    }

    /** OCI deliberately reports missing resources and denied access identically. */
    public static OciException notAuthorizedOrNotFound(String message) {
        return new OciException("NotAuthorizedOrNotFound", message, 404);
    }

    public static OciException invalidParameter(String message) {
        return new OciException("InvalidParameter", message, 400);
    }

    public static OciException missingParameter(String message) {
        return new OciException("MissingParameter", message, 400);
    }

    public static OciException conflict(String message) {
        return new OciException("Conflict", message, 409);
    }

    /** The resource is in a lifecycle state that does not allow the operation (409 in Oracle's catalog). */
    public static OciException incorrectState(String message) {
        return new OciException("IncorrectState", message, 409);
    }

    public static OciException relatedResourceNotAuthorizedOrNotFound(String message) {
        return new OciException("RelatedResourceNotAuthorizedOrNotFound", message, 400);
    }

    public static OciException noEtagMatch(String message) {
        return new OciException("NoEtagMatch", message, 412);
    }

    public static OciException ifNoneMatchFailed(String message) {
        return new OciException("IfNoneMatchFailed", message, 412);
    }

    public static OciException limitExceeded(String message) {
        return new OciException("LimitExceeded", message, 400);
    }

    public static OciException tooManyRequests(String message) {
        return new OciException("TooManyRequests", message, 429);
    }

    public static OciException methodNotAllowed(String message) {
        return new OciException("MethodNotAllowed", message, 405);
    }

    public static OciException internalServerError(String message) {
        return new OciException("InternalServerError", message, 500);
    }

    public static OciException serviceUnavailable(String message) {
        return new OciException("ServiceUnavailable", message, 503);
    }

    /**
     * A feature floci-oci does not emulate. {@code MethodNotImplemented} is the only 501 in Oracle's
     * error catalog, and the only 5xx the Go SDK does not retry by default.
     */
    public static OciException notImplemented(String message) {
        return new OciException("MethodNotImplemented", message, 501);
    }

    // Object Storage specific codes

    public static OciException namespaceNotFound(String message) {
        return new OciException("NamespaceNotFound", message, 404);
    }

    public static OciException bucketNotFound(String message) {
        return new OciException("BucketNotFound", message, 404);
    }

    public static OciException objectNotFound(String message) {
        return new OciException("ObjectNotFound", message, 404);
    }

    /**
     * A byte range that holds no byte of the object. Not in Oracle's global error catalog: Oracle's Python
     * download manager expects the 416 (oci-python-sdk DownloadConfiguration.py), and the code is the one of
     * the S3 Compatibility API, not confirmed for the native one.
     */
    public static OciException invalidRange(String message) {
        return new OciException("InvalidRange", message, 416);
    }

    public static OciException bucketAlreadyExists(String message) {
        return new OciException("BucketAlreadyExists", message, 409);
    }

    /**
     * Deleting a bucket that still holds objects or object versions. Not in Oracle's global error catalog;
     * the Terraform provider stops retrying a 409 that carries this code (tfresource/retry.go).
     */
    public static OciException bucketNotEmpty(String message) {
        return new OciException("BucketNotEmpty", message, 409);
    }

    /**
     * A bucket with no object lifecycle policy. Not in Oracle's global error catalog: the code is the one
     * Oracle's showoci example tolerates on GetObjectLifecyclePolicy (oci-python-sdk showoci_service.py), and
     * the Terraform provider's destroy check expects a 404 (objectstorage_object_lifecycle_policy_test.go).
     */
    public static OciException lifecyclePolicyNotFound(String message) {
        return new OciException("LifecyclePolicyNotFound", message, 404);
    }

    /**
     * An unknown multipart upload. Not in Oracle's global error catalog: the code is the one real OCI sent for
     * ListMultipartUploadParts (oci-cli object_storage_multipart_test_resume_with_unknown_upload_id.yml).
     */
    public static OciException uploadNotFound(String message) {
        return new OciException("UploadNotFound", message, 404);
    }

    /** A replication policy conflicts with another: the real code for a second policy on one source bucket. */
    public static OciException replicationPolicyConflict(String message) {
        return new OciException("ReplicationPolicyConflict", message, 409);
    }

    /** Deleting a bucket that is the source of a replication policy. */
    public static OciException bucketReplicationEnabled(String bucketName) {
        return new OciException("BucketReplicationEnabled",
                "Bucket named '" + bucketName + "' has replication enabled. ", 403);
    }
}
