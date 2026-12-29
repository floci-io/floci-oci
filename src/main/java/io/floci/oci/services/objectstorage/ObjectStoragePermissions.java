package io.floci.oci.services.objectstorage;

import io.floci.oci.services.identity.policy.PolicyEvaluator.Permission;

import java.util.List;
import java.util.Map;

/**
 * The IAM permissions each Object Storage operation needs, from Oracle's "Details for Object Storage
 * and Archive Storage" policy reference: the only place OCI publishes them.
 *
 * <p>Not modelled: the permissions the {@code objectstorage-<region>} service principal needs, the Vault
 * key permissions of a bucket encrypted with a customer-managed key, and the destination bucket of
 * CopyObject.
 */
final class ObjectStoragePermissions {

    private static final String FAMILY = "object-family";

    static final Permission NAMESPACE_READ = namespaces("OBJECTSTORAGE_NAMESPACE_READ", "read");
    static final Permission BUCKET_INSPECT = buckets("BUCKET_INSPECT", "inspect");
    static final Permission BUCKET_READ = buckets("BUCKET_READ", "read");
    static final Permission BUCKET_UPDATE = buckets("BUCKET_UPDATE", "use");
    static final Permission BUCKET_CREATE = buckets("BUCKET_CREATE", "manage");
    static final Permission BUCKET_DELETE = buckets("BUCKET_DELETE", "manage");
    static final Permission PAR_MANAGE = buckets("PAR_MANAGE", "manage");
    static final Permission OBJECT_INSPECT = objects("OBJECT_INSPECT", "inspect");
    static final Permission OBJECT_READ = objects("OBJECT_READ", "read");
    static final Permission OBJECT_OVERWRITE = objects("OBJECT_OVERWRITE", "use");
    static final Permission OBJECT_CREATE = objects("OBJECT_CREATE", "manage");
    static final Permission OBJECT_DELETE = objects("OBJECT_DELETE", "manage");
    static final Permission OBJECT_VERSION_DELETE = objects("OBJECT_VERSION_DELETE", "manage");
    static final Permission OBJECT_RESTORE = objects("OBJECT_RESTORE", "manage");

    private static final List<Permission> REPLICATION = List.of(OBJECT_READ, OBJECT_CREATE, OBJECT_OVERWRITE,
            OBJECT_INSPECT, OBJECT_DELETE, OBJECT_RESTORE, BUCKET_READ, BUCKET_UPDATE);

    /**
     * An operation and the permission sets that each allow it.
     *
     * @param name the OCI operation name, as {@code request.operation} sees it
     */
    record Operation(String name, List<List<Permission>> alternatives) {
    }

    /**
     * By {@link ObjectStorageController} method name. GetNamespace and the work request operations are
     * absent: the first needs no permission, and a work request names no bucket to find a compartment by.
     * BatchDeleteObjects is not in Oracle's table; it deletes objects, so it needs what DeleteObject needs.
     */
    static final Map<String, Operation> BY_METHOD = Map.ofEntries(
            Map.entry("getNamespaceMetadata", all("GetNamespaceMetadata", NAMESPACE_READ)),
            Map.entry("createBucket", all("CreateBucket", BUCKET_CREATE)),
            Map.entry("listBuckets", all("ListBuckets", BUCKET_INSPECT)),
            Map.entry("getBucket", all("GetBucket", BUCKET_READ)),
            Map.entry("headBucket", all("HeadBucket", BUCKET_INSPECT)),
            Map.entry("updateBucket", all("UpdateBucket", BUCKET_UPDATE)),
            Map.entry("deleteBucket", all("DeleteBucket", BUCKET_DELETE)),
            Map.entry("putObject", all("PutObject", OBJECT_CREATE)),
            Map.entry("getObject", all("GetObject", OBJECT_READ)),
            Map.entry("headObject", any("HeadObject", OBJECT_READ, OBJECT_INSPECT)),
            Map.entry("deleteObject", all("DeleteObject", OBJECT_DELETE)),
            Map.entry("listObjects", all("ListObjects", OBJECT_INSPECT)),
            Map.entry("listObjectVersions", all("ListObjectVersions", OBJECT_INSPECT)),
            Map.entry("renameObject", all("RenameObject", OBJECT_CREATE, OBJECT_OVERWRITE)),
            Map.entry("copyObject", all("CopyObject", OBJECT_READ)),
            Map.entry("batchDeleteObjects", all("BatchDeleteObjects", OBJECT_DELETE)),
            Map.entry("createMultipartUpload", all("CreateMultipartUpload", OBJECT_CREATE, OBJECT_OVERWRITE)),
            Map.entry("uploadPart", all("UploadPart", OBJECT_CREATE, OBJECT_OVERWRITE)),
            Map.entry("commitMultipartUpload",
                    all("CommitMultipartUpload", BUCKET_READ, OBJECT_CREATE, OBJECT_READ, OBJECT_OVERWRITE)),
            Map.entry("abortMultipartUpload", all("AbortMultipartUpload", OBJECT_DELETE)),
            Map.entry("listMultipartUploads", all("ListMultipartUploads", BUCKET_READ)),
            Map.entry("listMultipartUploadParts", all("ListMultipartUploadParts", OBJECT_INSPECT)),
            Map.entry("createPar", all("CreatePreauthenticatedRequest", PAR_MANAGE)),
            Map.entry("listPars", any("ListPreauthenticatedRequests", PAR_MANAGE, BUCKET_READ)),
            Map.entry("getPar", any("GetPreauthenticatedRequest", PAR_MANAGE, BUCKET_READ)),
            Map.entry("deletePar", all("DeletePreauthenticatedRequest", PAR_MANAGE)),
            Map.entry("listRetentionRules", all("ListRetentionRules", BUCKET_READ)),
            Map.entry("putObjectLifecyclePolicy",
                    all("PutObjectLifecyclePolicy", BUCKET_UPDATE, OBJECT_CREATE, OBJECT_DELETE)),
            Map.entry("getObjectLifecyclePolicy", all("GetObjectLifecyclePolicy", BUCKET_READ)),
            Map.entry("deleteObjectLifecyclePolicy", all("DeleteObjectLifecyclePolicy", BUCKET_UPDATE)),
            Map.entry("createReplicationPolicy", new Operation("CreateReplicationPolicy", List.of(REPLICATION))),
            Map.entry("getReplicationPolicy", all("GetReplicationPolicy", BUCKET_READ)),
            Map.entry("listReplicationPolicies", all("ListReplicationPolicies", BUCKET_READ)),
            Map.entry("deleteReplicationPolicy", new Operation("DeleteReplicationPolicy", List.of(REPLICATION))),
            Map.entry("listReplicationSources", all("ListReplicationSources", BUCKET_READ)),
            Map.entry("makeBucketWritable", all("MakeBucketWritable", OBJECT_READ, OBJECT_CREATE,
                    OBJECT_OVERWRITE, OBJECT_INSPECT, OBJECT_DELETE, BUCKET_READ, BUCKET_UPDATE)));

    private ObjectStoragePermissions() {
    }

    private static Operation all(String name, Permission... permissions) {
        return new Operation(name, List.of(List.of(permissions)));
    }

    private static Operation any(String name, Permission... permissions) {
        return new Operation(name, List.of(permissions).stream().map(List::of).toList());
    }

    private static Permission namespaces(String name, String verb) {
        return new Permission(name, "objectstorage-namespaces", FAMILY, verb);
    }

    private static Permission buckets(String name, String verb) {
        return new Permission(name, "buckets", FAMILY, verb);
    }

    private static Permission objects(String name, String verb) {
        return new Permission(name, "objects", FAMILY, verb);
    }
}
