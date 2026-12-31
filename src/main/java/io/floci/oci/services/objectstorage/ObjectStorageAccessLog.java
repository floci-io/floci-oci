package io.floci.oci.services.objectstorage;

import io.floci.oci.core.common.OciContext;
import io.floci.oci.core.common.OciErrorResponse;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.common.RequestContext;
import io.floci.oci.core.common.ServiceLogs;
import io.floci.oci.services.objectstorage.ObjectStoragePermissions.Operation;
import io.floci.oci.services.objectstorage.model.StoredBucket;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.net.SocketAddress;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.HttpMethod;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.ext.Provider;
import org.jboss.logging.Logger;
import org.w3c.dom.Element;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Writes the {@code read} and {@code write} logs of a bucket, one entry for each request to it over the native API,
 * the Amazon S3 Compatibility API or a pre-authenticated request
 * (<a href="https://docs.oracle.com/en-us/iaas/Content/Logging/Reference/details_for_object_storage.htm">Details for
 * Object Storage</a>).
 */
@Provider
public class ObjectStorageAccessLog implements ContainerRequestFilter, ContainerResponseFilter {

    private static final Logger LOG = Logger.getLogger(ObjectStorageAccessLog.class);
    private static final String SERVICE = "objectstorage";
    private static final String STARTED = ObjectStorageAccessLog.class.getName() + ".started";
    private static final String BUCKET = ObjectStorageAccessLog.class.getName() + ".bucket";
    /** Not logged over either API: on OCI a log is enabled for a bucket that exists. */
    private static final String CREATION = "CreateBucket";
    private static final Set<String> READS = Set.of(HttpMethod.GET, HttpMethod.HEAD);
    /** The messages Oracle's examples show; it documents none for the other operations. */
    private static final Map<String, String> MESSAGES =
            Map.of("GetObject", "Object retrieved.", "PutObject", "Object uploaded.");

    @Context
    ResourceInfo resourceInfo;

    @Context
    HttpServerRequest http;

    /**
     * Injected lazily: this filter is instantiated during Quarkus static init. Qualified, since
     * {@code jakarta.ws.rs.ext.Provider} is imported for the annotation.
     */
    @Inject
    jakarta.inject.Provider<ObjectStorageService> service;

    @Inject
    Instance<ServiceLogs> logs;

    @Inject
    jakarta.inject.Provider<OciContext> ociContext;

    @Inject
    RequestContext requestContext;

    /** Keeps the bucket as the request finds it, for the entry of the request that deletes it. */
    @Override
    public void filter(ContainerRequestContext request) {
        String name = bucketName(request);
        if (name == null) {
            return;
        }
        request.setProperty(STARTED, Instant.now());
        if (receives(request, name)) {
            request.setProperty(BUCKET, bucket(request, name));
        }
    }

    @Override
    public void filter(ContainerRequestContext request, ContainerResponseContext response) {
        if (request.getProperty(STARTED) == null) {
            return;
        }
        String name = bucketName(request);
        if (!receives(request, name)) {
            return;
        }
        StoredBucket bucket = bucket(request, name);
        if (bucket == null) {
            bucket = (StoredBucket) request.getProperty(BUCKET);
        }
        if (bucket == null) {
            return;
        }
        String operation = operation(request);
        if (CREATION.equals(operation)) {
            return;
        }
        String object = objectName(request);
        Instant ended = Instant.now();
        ServiceLogs.of(logs).write(SERVICE, category(request), name, List.of(new ServiceLogs.Entry(
                "com.oraclecloud.objectstorage." + operation.toLowerCase(Locale.ROOT), name, object, ended,
                data(request, response, bucket, operation, object, ended))));
    }

    private Map<String, Object> data(ContainerRequestContext request, ContainerResponseContext response,
                                     StoredBucket bucket, String operation, String object, Instant ended) {
        Map<String, Object> details = new LinkedHashMap<>();
        putIfPresent(details, "versionId", firstHeader(response, "version-id", "x-amz-version-id"));
        if ("true".equals(firstHeader(response, "is-delete-marker", "x-amz-delete-marker"))) {
            details.put("isDeleteMarker", true);
        }
        boolean par = isPar();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("additionalDetails", details);
        data.put("apiType", s3() ? "s3-compatible" : "native");
        String principal = par ? null : requestContext.getUserId();
        if (principal != null) {
            data.put("authenticationType", authenticationType(principal));
        }
        putIfPresent(data, "bucketCreator", bucket.getCreatedBy());
        putIfPresent(data, "bucketId", bucket.getId());
        data.put("bucketName", bucket.getName());
        SocketAddress client = http.remoteAddress();
        putIfPresent(data, "clientIpAddress", client == null ? null : client.hostAddress());
        data.put("compartmentId", bucket.getCompartmentId());
        data.put("endTime", ended.toString());
        putIfPresent(data, "eTag", firstHeader(response, "etag"));
        data.put("isPar", par);
        if (response.getStatus() >= 400) {
            error(response.getEntity(), data);
        } else {
            putIfPresent(data, "message", MESSAGES.get(operation));
        }
        data.put("namespaceName", bucket.getNamespace());
        putIfPresent(data, "objectName", object);
        data.put("opcRequestId", ociContext.get().requestId());
        putIfPresent(data, "principalId", principal);
        data.put("region", ociContext.get().region());
        data.put("requestAction", request.getMethod());
        data.put("requestResourcePath", path(request));
        data.put("startTime", request.getProperty(STARTED).toString());
        data.put("statusCode", response.getStatus());
        data.put("tenantId", ociContext.get().tenancyId());
        putIfPresent(data, "userAgent", request.getHeaderString(HttpHeaders.USER_AGENT));
        return data;
    }

    private static void error(Object entity, Map<String, Object> data) {
        if (entity instanceof OciErrorResponse error) {
            data.put("errorCode", error.code());
            data.put("message", error.message());
        } else if (entity instanceof String xml) {
            try {
                Element error = S3Xml.parse(xml.getBytes(StandardCharsets.UTF_8)).getDocumentElement();
                putIfPresent(data, "errorCode", S3Xml.childText(error, "Code"));
                putIfPresent(data, "message", S3Xml.childText(error, "Message"));
            } catch (Exception e) {
                LOG.debugv("The error answer has no S3 code to log: {0}", e.getMessage());
            }
        }
    }

    /** Oracle's {@code user}, {@code instance} or {@code resource}, by the OCID the request is signed as. */
    private static String authenticationType(String principal) {
        if (principal.startsWith("ocid1.instance.")) {
            return "instance";
        }
        return principal.startsWith("ocid1.user.") ? "user" : "resource";
    }

    private boolean receives(ContainerRequestContext request, String bucketName) {
        return ServiceLogs.of(logs).receives(SERVICE, category(request), bucketName);
    }

    private static String category(ContainerRequestContext request) {
        return READS.contains(request.getMethod()) ? "read" : "write";
    }

    private StoredBucket bucket(ContainerRequestContext request, String name) {
        MultivaluedMap<String, String> path = request.getUriInfo().getPathParameters();
        String namespace = path.getFirst(s3() ? "namespace" : "namespaceName");
        try {
            StoredBucket bucket = service.get().getBucket(namespace, name);
            return bucket.getNamespace().equals(namespace) ? bucket : null;
        } catch (OciException missing) {
            return null;
        }
    }

    private boolean s3() {
        return resourceInfo.getResourceClass() == S3CompatResource.class;
    }

    private boolean isPar() {
        return resourceInfo.getResourceClass() == ParAccessController.class;
    }

    /** The bucket the path names, or null for a request that is not about one. */
    private String bucketName(ContainerRequestContext request) {
        MultivaluedMap<String, String> path = request.getUriInfo().getPathParameters();
        if (s3()) {
            return path.getFirst("bucket");
        }
        return resourceInfo.getResourceClass() == ObjectStorageController.class
                || isPar() ? path.getFirst("bucketName") : null;
    }

    private String objectName(ContainerRequestContext request) {
        return request.getUriInfo().getPathParameters().getFirst(s3() ? "key" : "objectName");
    }

    /**
     * The path of the resource: without the internal root an S3 request is rewritten onto, and without the token of a
     * pre-authenticated request, which would let whoever reads the log make the same request.
     */
    private String path(ContainerRequestContext request) {
        String path = request.getUriInfo().getRequestUri().getRawPath();
        if (isPar()) {
            return path.substring(path.indexOf("/n/"));
        }
        if (!s3() || !path.startsWith(S3CompatHostFilter.ROOT)) {
            return path;
        }
        return path.substring(path.indexOf('/', S3CompatHostFilter.ROOT.length()));
    }

    private String operation(ContainerRequestContext request) {
        String method = resourceInfo.getResourceMethod().getName();
        if (s3()) {
            return s3Operation(method, request.getUriInfo().getQueryParameters(),
                    request.getHeaderString("x-amz-copy-source") != null);
        }
        Operation operation = ObjectStoragePermissions.BY_METHOD.get(method);
        return operation != null ? operation.name() : method;
    }

    /** The native operation an S3 request amounts to. */
    static String s3Operation(String method, MultivaluedMap<String, String> query, boolean copy) {
        return switch (method) {
            case "putBucket" -> query.containsKey("tagging") ? "UpdateBucket" : CREATION;
            case "deleteBucket" -> query.containsKey("tagging") ? "UpdateBucket" : "DeleteBucket";
            case "getBucket" -> {
                if (query.containsKey("uploads")) {
                    yield "ListMultipartUploads";
                }
                yield query.containsKey("location") || query.containsKey("tagging") || query.containsKey("versioning")
                        ? "GetBucket" : "ListObjects";
            }
            case "postBucket" -> "BatchDeleteObjects";
            case "putObject" -> {
                if (query.containsKey("uploadId")) {
                    yield "UploadPart";
                }
                yield copy ? "CopyObject" : "PutObject";
            }
            case "getObject" -> query.containsKey("uploadId") ? "ListMultipartUploadParts" : "GetObject";
            case "deleteObject" -> query.containsKey("uploadId") ? "AbortMultipartUpload" : "DeleteObject";
            case "postObject" -> query.containsKey("uploads") ? "CreateMultipartUpload" : "CommitMultipartUpload";
            default -> method;
        };
    }

    private static String firstHeader(ContainerResponseContext response, String... names) {
        for (String name : names) {
            String value = response.getHeaderString(name);
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    private static void putIfPresent(Map<String, Object> data, String key, String value) {
        if (value != null) {
            data.put(key, value);
        }
    }
}
