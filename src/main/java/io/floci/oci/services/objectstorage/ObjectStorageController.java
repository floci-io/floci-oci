package io.floci.oci.services.objectstorage;

import io.floci.oci.core.common.Etags;
import io.floci.oci.core.common.MediaTypes;
import io.floci.oci.core.common.OciContext;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.common.OciPage;
import io.floci.oci.core.common.Regions;
import io.floci.oci.core.workrequest.StoredWorkRequest;
import io.floci.oci.core.workrequest.WorkRequestService;
import io.floci.oci.services.identity.CompartmentValidator;
import io.floci.oci.services.identity.policy.PolicyEnforcer;
import io.floci.oci.services.identity.policy.PolicyEvaluator.Permission;
import io.floci.oci.services.objectstorage.ObjectStorageService.BatchDeleteResult;
import io.floci.oci.services.objectstorage.model.ContentHeaders;
import io.floci.oci.services.objectstorage.model.StoredBucket;
import io.floci.oci.services.objectstorage.model.StoredLifecyclePolicy;
import io.floci.oci.services.objectstorage.model.StoredLifecycleRule;
import io.floci.oci.services.objectstorage.model.StoredMultipartUpload;
import io.floci.oci.services.objectstorage.model.StoredObjectNameFilter;
import io.floci.oci.services.objectstorage.model.StoredOsObject;
import io.floci.oci.services.objectstorage.model.StoredPar;
import io.floci.oci.services.objectstorage.model.StoredReplicationPolicy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.BeanParam;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HEAD;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * OCI Object Storage API. Unversioned paths: {@code /n/{namespace}/b/{bucket}/o/{object}}.
 */
@Path("/")
@ApplicationScoped
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
public class ObjectStorageController {

    private static final String VERSION_ID = "version-id";
    private static final Pattern BYTE_RANGE = Pattern.compile("bytes=\\s*(\\d*)-(\\d*)\\s*");

    private static final DateTimeFormatter RFC_1123 =
            DateTimeFormatter.RFC_1123_DATE_TIME.withZone(ZoneOffset.UTC).withLocale(Locale.US);

    private final ObjectStorageService service;
    private final CompartmentValidator compartments;
    private final WorkRequestService workRequests;
    private final OciContext ociContext;
    private final PolicyEnforcer policies;

    @Inject
    public ObjectStorageController(ObjectStorageService service, WorkRequestService workRequests,
                                   CompartmentValidator compartments, OciContext ociContext,
                                   PolicyEnforcer policies) {
        this.service = service;
        this.compartments = compartments;
        this.workRequests = workRequests;
        this.ociContext = ociContext;
        this.policies = policies;
    }

    // ── Namespace ──────────────────────────────────────────────────────────────

    @GET
    @Path("/n")
    public Response getNamespace(@QueryParam("compartmentId") String compartmentId) {
        // The body is a bare JSON string.
        return Response.ok("\"" + service.namespaceFor(compartmentId) + "\"", MediaType.APPLICATION_JSON)
                .build();
    }

    @GET
    @Path("/n/{namespaceName}")
    public Response getNamespaceMetadata(@PathParam("namespaceName") String namespaceName) {
        return Response.ok(service.namespaceMetadata(namespaceName)).build();
    }

    // ── Buckets ────────────────────────────────────────────────────────────────

    @POST
    @Path("/n/{namespaceName}/b")
    public Response createBucket(@PathParam("namespaceName") String namespaceName,
                                 Map<String, Object> body) {
        try (CompartmentValidator.Use ignored = compartments.useInBody(str(body, "compartmentId"))) {
            ObjectStoragePermissions.Operation create = ObjectStoragePermissions.BY_METHOD.get("createBucket");
            String name = str(body, "name");
            if (policies.denies(create.name(), create.alternatives(), str(body, "compartmentId"),
                    name == null ? Map.of() : Map.of("target.bucket.name", name))) {
                throw service.bucketAlreadyExists(name);
            }
            StoredBucket b = service.createBucket(namespaceName,
                    str(body, "name"), str(body, "compartmentId"), stringMap(body, "metadata"),
                    str(body, "publicAccessType"), rawText(body, "storageTier"),
                    bool(body, "objectEventsEnabled"), stringMap(body, "freeformTags"), definedTags(body),
                    str(body, "versioning"));
            return Response.ok(b).header("etag", b.getEtag())
                    .header("Location", "/n/" + service.namespace() + "/b/" + b.getName()).build();
        }
    }

    @GET
    @Path("/n/{namespaceName}/b")
    public Response listBuckets(@PathParam("namespaceName") String namespaceName,
                                @QueryParam("compartmentId") String compartmentId,
                                @QueryParam("limit") Integer limit,
                                @QueryParam("page") String page) {
        compartments.requireInQuery(compartmentId);
        List<Map<String, Object>> summaries = service.listBuckets(namespaceName, compartmentId).stream()
                .map(ObjectStorageController::bucketSummary)
                .toList();
        OciPage.Page<Map<String, Object>> result = OciPage.paginate(summaries, limit, page);
        Response.ResponseBuilder builder = Response.ok(result.items());
        if (result.hasNextPage()) {
            builder.header(OciPage.OPC_NEXT_PAGE, result.nextPage());
        }
        return builder.build();
    }

    @GET
    @Path("/n/{namespaceName}/b/{bucketName}")
    public Response getBucket(@PathParam("namespaceName") String namespaceName,
                              @PathParam("bucketName") String bucketName,
                              @HeaderParam("if-match") String ifMatch,
                              @HeaderParam("if-none-match") String ifNoneMatch) {
        StoredBucket b = service.getBucket(namespaceName, bucketName);
        return Response.ok(b).header("etag", b.getEtag()).build();
    }

    @HEAD
    @Path("/n/{namespaceName}/b/{bucketName}")
    public Response headBucket(@PathParam("namespaceName") String namespaceName,
                               @PathParam("bucketName") String bucketName) {
        StoredBucket b = service.getBucket(namespaceName, bucketName);
        return Response.ok().header("etag", b.getEtag()).build();
    }

    @POST
    @Path("/n/{namespaceName}/b/{bucketName}")
    public Response updateBucket(@PathParam("namespaceName") String namespaceName,
                                 @PathParam("bucketName") String bucketName,
                                 @HeaderParam("if-match") String ifMatch,
                                 Map<String, Object> body) {
        StoredBucket b = service.updateBucket(namespaceName, bucketName,
                stringMap(body, "metadata"), str(body, "publicAccessType"),
                bool(body, "objectEventsEnabled"), stringMap(body, "freeformTags"), definedTags(body),
                str(body, "versioning"), ifMatch);
        return Response.ok(b).header("etag", b.getEtag()).build();
    }

    @DELETE
    @Path("/n/{namespaceName}/b/{bucketName}")
    public Response deleteBucket(@PathParam("namespaceName") String namespaceName,
                                 @PathParam("bucketName") String bucketName,
                                 @HeaderParam("if-match") String ifMatch) {
        service.deleteBucket(namespaceName, bucketName, ifMatch);
        return Response.noContent().build();
    }

    // ── Objects ────────────────────────────────────────────────────────────────

    @PUT
    @Path("/n/{namespaceName}/b/{bucketName}/o/{objectName:.+}")
    public Response putObject(@PathParam("namespaceName") String namespaceName,
                              @PathParam("bucketName") String bucketName,
                              @PathParam("objectName") String objectName,
                              @HeaderParam("Content-Type") String contentType,
                              @HeaderParam("Content-MD5") String contentMd5,
                              @HeaderParam("if-match") String ifMatch,
                              @HeaderParam("if-none-match") String ifNoneMatch,
                              @Context HttpHeaders headers,
                              InputStream body) throws IOException {
        byte[] data = body.readAllBytes();
        StoredOsObject o = service.putObject(namespaceName, bucketName, objectName, data,
                contentType, contentHeaders(headers), contentMd5, opcMeta(headers), ifMatch, ifNoneMatch,
                replaces -> refuseIfDenied("PutObject", List.of(List.of(replaces
                        ? ObjectStoragePermissions.OBJECT_OVERWRITE : ObjectStoragePermissions.OBJECT_CREATE)),
                        namespaceName, bucketName, objectName));
        return Response.ok()
                .header("etag", o.getEtag())
                .header("opc-content-md5", o.getMd5())
                .header("last-modified", RFC_1123.format(Instant.parse(o.getTimeModified())))
                .header(VERSION_ID, o.getVersionId())
                .build();
    }

    @GET
    @Path("/n/{namespaceName}/b/{bucketName}/o/{objectName:.+}")
    public Response getObject(@PathParam("namespaceName") String namespaceName,
                              @PathParam("bucketName") String bucketName,
                              @PathParam("objectName") String objectName,
                              @QueryParam("versionId") String versionId,
                              @HeaderParam("Range") String range,
                              @HeaderParam("if-match") String ifMatch,
                              @HeaderParam("if-none-match") String ifNoneMatch,
                              @BeanParam ResponseHeaderOverrides overrides) {
        StoredOsObject o = service.getObject(namespaceName, bucketName, objectName, versionId);
        if (ifMatch != null) {
            Etags.checkIfMatch(ifMatch, o.getEtag());
        }
        return overrides.applyTo(objectResponse(o, range, true));
    }

    @HEAD
    @Path("/n/{namespaceName}/b/{bucketName}/o/{objectName:.+}")
    public Response headObject(@PathParam("namespaceName") String namespaceName,
                               @PathParam("bucketName") String bucketName,
                               @PathParam("objectName") String objectName,
                               @QueryParam("versionId") String versionId) {
        StoredOsObject o = service.getObject(namespaceName, bucketName, objectName, versionId);
        return objectResponse(o, null, false);
    }

    @DELETE
    @Path("/n/{namespaceName}/b/{bucketName}/o/{objectName:.+}")
    public Response deleteObject(@PathParam("namespaceName") String namespaceName,
                                 @PathParam("bucketName") String bucketName,
                                 @PathParam("objectName") String objectName,
                                 @QueryParam("versionId") String versionId,
                                 @HeaderParam("if-match") String ifMatch) {
        ObjectStorageService.ObjectDeletion deletion =
                service.deleteObject(namespaceName, bucketName, objectName, ifMatch, versionId);
        Response.ResponseBuilder builder = Response.noContent()
                .header("last-modified", RFC_1123.format(deletion.lastModified()));
        if (deletion.markerVersionId() != null) {
            builder.header(VERSION_ID, deletion.markerVersionId()).header("is-delete-marker", "true");
        }
        return builder.build();
    }

    @GET
    @Path("/n/{namespaceName}/b/{bucketName}/o")
    public Response listObjects(@PathParam("namespaceName") String namespaceName,
                                @PathParam("bucketName") String bucketName,
                                @QueryParam("prefix") String prefix,
                                @QueryParam("start") String start,
                                @QueryParam("end") String end,
                                @QueryParam("startAfter") String startAfter,
                                @QueryParam("delimiter") String delimiter,
                                @QueryParam("limit") Integer limit,
                                @QueryParam("fields") String fields) {
        ObjectStorageService.ObjectListing listing =
                service.listObjects(namespaceName, bucketName, prefix, start, end, startAfter, delimiter, limit);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("objects", listing.objects().stream()
                .map(o -> objectSummary(o, fields))
                .toList());
        if (!listing.prefixes().isEmpty()) {
            body.put("prefixes", listing.prefixes());
        }
        if (listing.nextStartWith() != null) {
            body.put("nextStartWith", listing.nextStartWith());
        }
        return Response.ok(body).build();
    }

    /**
     * ListObjectVersions: {@code {"items":[...],"prefixes":[...]}}, paged with {@code opc-next-page}. Every
     * item carries name, timeModified, versionId and isDeleteMarker; {@code fields} adds the rest.
     */
    @GET
    @Path("/n/{namespaceName}/b/{bucketName}/objectversions")
    public Response listObjectVersions(@PathParam("namespaceName") String namespaceName,
                                       @PathParam("bucketName") String bucketName,
                                       @QueryParam("prefix") String prefix,
                                       @QueryParam("start") String start,
                                       @QueryParam("end") String end,
                                       @QueryParam("startAfter") String startAfter,
                                       @QueryParam("delimiter") String delimiter,
                                       @QueryParam("limit") Integer limit,
                                       @QueryParam("fields") String fields,
                                       @QueryParam("page") String page) {
        ObjectStorageService.VersionListing listing = service.listObjectVersions(namespaceName, bucketName,
                prefix, start, end, startAfter, delimiter, limit, page);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("items", listing.items().stream().map(o -> versionSummary(o, fields)).toList());
        if (!listing.prefixes().isEmpty()) {
            body.put("prefixes", listing.prefixes());
        }
        Response.ResponseBuilder builder = Response.ok(body);
        if (listing.nextPage() != null) {
            builder.header(OciPage.OPC_NEXT_PAGE, listing.nextPage());
        }
        return builder.build();
    }

    // ── Object actions ─────────────────────────────────────────────────────────

    @POST
    @Path("/n/{namespaceName}/b/{bucketName}/actions/renameObject")
    public Response renameObject(@PathParam("namespaceName") String namespaceName,
                                 @PathParam("bucketName") String bucketName,
                                 Map<String, Object> body) {
        String sourceName = str(body, "sourceName");
        String newName = str(body, "newName");
        if (sourceName == null || newName == null) {
            throw OciException.missingParameter("sourceName and newName are required");
        }
        refuseIfDenied("renameObject", namespaceName, bucketName, sourceName, newName);
        StoredOsObject o = service.renameObject(namespaceName, bucketName, sourceName, newName,
                str(body, "srcObjIfMatchETag"), str(body, "newObjIfMatchETag"),
                str(body, "newObjIfNoneMatchETag"));
        return Response.ok()
                .header("etag", o.getEtag())
                .header("last-modified", RFC_1123.format(Instant.parse(o.getTimeModified())))
                .header(VERSION_ID, o.getVersionId())
                .build();
    }

    @POST
    @Path("/n/{namespaceName}/b/{bucketName}/actions/copyObject")
    public Response copyObject(@PathParam("namespaceName") String namespaceName,
                               @PathParam("bucketName") String bucketName,
                               Map<String, Object> body) {
        String sourceObjectName = str(body, "sourceObjectName");
        String destinationRegion = str(body, "destinationRegion");
        String destinationNamespace = str(body, "destinationNamespace");
        String destinationBucket = str(body, "destinationBucket");
        String destinationObjectName = str(body, "destinationObjectName");
        if (sourceObjectName == null || destinationRegion == null || destinationNamespace == null
                || destinationBucket == null || destinationObjectName == null) {
            throw OciException.missingParameter(
                    "sourceObjectName, destinationRegion, destinationNamespace, destinationBucket"
                            + " and destinationObjectName are required");
        }
        if (Regions.byName(destinationRegion).isEmpty()) {
            throw OciException.invalidParameter("Unknown destinationRegion: " + destinationRegion);
        }
        refuseIfDenied("copyObject", namespaceName, bucketName, sourceObjectName);
        String workRequestId = service.copyObject(namespaceName, bucketName, sourceObjectName,
                destinationRegion, destinationNamespace, destinationBucket, destinationObjectName,
                str(body, "sourceObjectIfMatchETag"), str(body, "sourceVersionId"));
        return Response.accepted().header("opc-work-request-id", workRequestId).build();
    }

    @POST
    @Path("/n/{namespaceName}/b/{bucketName}/actions/batchDeleteObjects")
    public Response batchDeleteObjects(@PathParam("namespaceName") String namespaceName,
                                       @PathParam("bucketName") String bucketName,
                                       Map<String, Object> body) {
        List<ObjectStorageService.BatchDeleteItem> items = batchDeleteItems(body);
        if (items.isEmpty()) {
            throw OciException.missingParameter("objects is required");
        }
        refuseIfDenied("batchDeleteObjects", namespaceName, bucketName,
                items.stream().map(ObjectStorageService.BatchDeleteItem::objectName).toArray(String[]::new));
        boolean skipDeletedResult = body.get("isSkipDeletedResult") instanceof Boolean b && b;
        BatchDeleteResult batchDeleteResult = service.batchDeleteObjects(namespaceName, bucketName, items);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("deleted", skipDeletedResult ? List.of() : batchDeleteResult.deleted().stream()
                .map(d -> {
                    Map<String, Object> entry = new LinkedHashMap<>();
                    entry.put("objectName", d.objectName());
                    entry.put("timeLastModified", d.timeDeleted().toString());
                    return entry;
                })
                .toList());
        if (!batchDeleteResult.failed().isEmpty()) {
            result.put("failed", batchDeleteResult.failed().stream()
                    .map(f -> {
                        Map<String, Object> entry = new LinkedHashMap<>();
                        entry.put("objectName", f.objectName());
                        entry.put("statusCode", f.statusCode());
                        entry.put("errorMessage", f.errorMessage());
                        return entry;
                    })
                    .toList());
        }
        return Response.ok(result).build();
    }

    // ── Multipart uploads ──────────────────────────────────────────────────────

    @POST
    @Path("/n/{namespaceName}/b/{bucketName}/u")
    public Response createMultipartUpload(@PathParam("namespaceName") String namespaceName,
                                          @PathParam("bucketName") String bucketName,
                                          Map<String, Object> body) {
        if (str(body, "object") != null) {
            refuseIfDenied("createMultipartUpload", namespaceName, bucketName, str(body, "object"));
        }
        StoredMultipartUpload u = service.createMultipartUpload(namespaceName, bucketName,
                str(body, "object"), str(body, "contentType"),
                new ContentHeaders(str(body, "cacheControl"), str(body, "contentDisposition"),
                        str(body, "contentEncoding"), str(body, "contentLanguage")),
                stringMap(body, "metadata"));
        return Response.ok(multipartJson(u)).build();
    }

    @PUT
    @Path("/n/{namespaceName}/b/{bucketName}/u/{objectName:.+}")
    public Response uploadPart(@PathParam("namespaceName") String namespaceName,
                               @PathParam("bucketName") String bucketName,
                               @PathParam("objectName") String objectName,
                               @QueryParam("uploadId") String uploadId,
                               @QueryParam("uploadPartNum") Integer uploadPartNum,
                               InputStream body) throws IOException {
        if (uploadId == null || uploadPartNum == null) {
            throw OciException.missingParameter("uploadId and uploadPartNum are required");
        }
        ObjectStorageService.UploadedPart part = service.uploadPart(namespaceName, bucketName,
                objectName, uploadId, uploadPartNum, body.readAllBytes());
        return Response.ok()
                .header("etag", part.etag())
                .header("opc-content-md5", part.md5())
                .build();
    }

    @POST
    @Path("/n/{namespaceName}/b/{bucketName}/u/{objectName:.+}")
    public Response commitMultipartUpload(@PathParam("namespaceName") String namespaceName,
                                          @PathParam("bucketName") String bucketName,
                                          @PathParam("objectName") String objectName,
                                          @QueryParam("uploadId") String uploadId,
                                          Map<String, Object> body) {
        if (uploadId == null) {
            throw OciException.missingParameter("uploadId is required");
        }
        StoredOsObject o = service.commitMultipartUpload(namespaceName, bucketName, objectName,
                uploadId, partsToCommit(body));
        return Response.ok()
                .header("etag", o.getEtag())
                .header("opc-multipart-md5", o.getMultipartMd5())
                .header("last-modified", RFC_1123.format(Instant.parse(o.getTimeModified())))
                .header(VERSION_ID, o.getVersionId())
                .build();
    }

    @DELETE
    @Path("/n/{namespaceName}/b/{bucketName}/u/{objectName:.+}")
    public Response abortMultipartUpload(@PathParam("namespaceName") String namespaceName,
                                         @PathParam("bucketName") String bucketName,
                                         @PathParam("objectName") String objectName,
                                         @QueryParam("uploadId") String uploadId) {
        if (uploadId == null) {
            throw OciException.missingParameter("uploadId is required");
        }
        service.abortMultipartUpload(namespaceName, bucketName, objectName, uploadId);
        return Response.noContent().build();
    }

    @GET
    @Path("/n/{namespaceName}/b/{bucketName}/u")
    public Response listMultipartUploads(@PathParam("namespaceName") String namespaceName,
                                         @PathParam("bucketName") String bucketName,
                                         @QueryParam("limit") Integer limit,
                                         @QueryParam("page") String page) {
        List<Map<String, Object>> items = service.listMultipartUploads(namespaceName, bucketName)
                .stream().map(ObjectStorageController::multipartJson).toList();
        OciPage.Page<Map<String, Object>> result = OciPage.paginate(items, limit, page);
        Response.ResponseBuilder builder = Response.ok(result.items());
        if (result.hasNextPage()) {
            builder.header(OciPage.OPC_NEXT_PAGE, result.nextPage());
        }
        return builder.build();
    }

    @GET
    @Path("/n/{namespaceName}/b/{bucketName}/u/{objectName:.+}")
    public Response listMultipartUploadParts(@PathParam("namespaceName") String namespaceName,
                                             @PathParam("bucketName") String bucketName,
                                             @PathParam("objectName") String objectName,
                                             @QueryParam("uploadId") String uploadId,
                                             @QueryParam("limit") Integer limit,
                                             @QueryParam("page") String page) {
        if (uploadId == null) {
            throw OciException.missingParameter("uploadId is required");
        }
        OciPage.Page<Map.Entry<Integer, StoredMultipartUpload.Part>> result = OciPage.paginate(
                service.listMultipartUploadParts(namespaceName, bucketName, objectName, uploadId), limit, page);
        Response.ResponseBuilder builder = Response.ok(result.items().stream()
                .map(part -> partSummary(part.getKey(), part.getValue()))
                .toList());
        if (result.hasNextPage()) {
            builder.header(OciPage.OPC_NEXT_PAGE, result.nextPage());
        }
        return builder.build();
    }

    // ── Pre-authenticated requests (management plane) ──────────────────────────

    @POST
    @Path("/n/{namespaceName}/b/{bucketName}/p")
    public Response createPar(@PathParam("namespaceName") String namespaceName,
                              @PathParam("bucketName") String bucketName,
                              Map<String, Object> body) {
        StoredPar par = service.createPar(namespaceName, bucketName,
                str(body, "name"), str(body, "accessType"), str(body, "timeExpires"),
                str(body, "objectName"), str(body, "bucketListingAction"));
        return Response.ok(parJson(par, true)).build();
    }

    @GET
    @Path("/n/{namespaceName}/b/{bucketName}/p")
    public Response listPars(@PathParam("namespaceName") String namespaceName,
                             @PathParam("bucketName") String bucketName,
                             @QueryParam("limit") Integer limit,
                             @QueryParam("page") String page) {
        List<Map<String, Object>> items = service.listPars(namespaceName, bucketName).stream()
                .map(p -> parJson(p, false))
                .toList();
        OciPage.Page<Map<String, Object>> result = OciPage.paginate(items, limit, page);
        Response.ResponseBuilder builder = Response.ok(result.items());
        if (result.hasNextPage()) {
            builder.header(OciPage.OPC_NEXT_PAGE, result.nextPage());
        }
        return builder.build();
    }

    @GET
    @Path("/n/{namespaceName}/b/{bucketName}/p/{parId}")
    public Response getPar(@PathParam("namespaceName") String namespaceName,
                           @PathParam("bucketName") String bucketName,
                           @PathParam("parId") String parId) {
        return Response.ok(parJson(service.getParById(namespaceName, bucketName, parId), false))
                .build();
    }

    @DELETE
    @Path("/n/{namespaceName}/b/{bucketName}/p/{parId}")
    public Response deletePar(@PathParam("namespaceName") String namespaceName,
                              @PathParam("bucketName") String bucketName,
                              @PathParam("parId") String parId) {
        service.deletePar(namespaceName, bucketName, parId);
        return Response.noContent().build();
    }

    // ── Retention rules (read-only stub) ───────────────────────────────────────

    /**
     * Retention rules are not emulated, but the Terraform provider's bucket Read calls
     * ListRetentionRules unconditionally — a 404 here makes Terraform silently drop the
     * bucket from state. Answer with an empty collection.
     */
    @GET
    @Path("/n/{namespaceName}/b/{bucketName}/retentionRules")
    public Response listRetentionRules(@PathParam("namespaceName") String namespaceName,
                                       @PathParam("bucketName") String bucketName) {
        service.getBucket(namespaceName, bucketName);
        return Response.ok(Map.of("items", List.of())).build();
    }

    // ── Object lifecycle policies ──────────────────────────────────────────────

    @PUT
    @Path("/n/{namespaceName}/b/{bucketName}/l")
    public Response putObjectLifecyclePolicy(@PathParam("namespaceName") String namespaceName,
                                             @PathParam("bucketName") String bucketName,
                                             @HeaderParam("if-match") String ifMatch,
                                             @HeaderParam("if-none-match") String ifNoneMatch,
                                             Map<String, Object> body) {
        StoredLifecyclePolicy policy = service.putLifecyclePolicy(namespaceName, bucketName,
                body == null ? null : body.get("items"), ifMatch, ifNoneMatch);
        return Response.ok(lifecyclePolicyJson(policy)).header("etag", policy.getEtag()).build();
    }

    @GET
    @Path("/n/{namespaceName}/b/{bucketName}/l")
    public Response getObjectLifecyclePolicy(@PathParam("namespaceName") String namespaceName,
                                             @PathParam("bucketName") String bucketName) {
        StoredLifecyclePolicy policy = service.getLifecyclePolicy(namespaceName, bucketName);
        return Response.ok(lifecyclePolicyJson(policy)).header("etag", policy.getEtag()).build();
    }

    @DELETE
    @Path("/n/{namespaceName}/b/{bucketName}/l")
    public Response deleteObjectLifecyclePolicy(@PathParam("namespaceName") String namespaceName,
                                                @PathParam("bucketName") String bucketName,
                                                @HeaderParam("if-match") String ifMatch) {
        service.deleteLifecyclePolicy(namespaceName, bucketName, ifMatch);
        return Response.noContent().build();
    }

    // ── Replication ────────────────────────────────────────────────────────────

    @POST
    @Path("/n/{namespaceName}/b/{bucketName}/replicationPolicies")
    public Response createReplicationPolicy(@PathParam("namespaceName") String namespaceName,
                                            @PathParam("bucketName") String bucketName,
                                            Map<String, Object> body) {
        StoredReplicationPolicy policy = service.createReplicationPolicy(namespaceName, bucketName,
                str(body, "name"), str(body, "destinationRegionName"), str(body, "destinationBucketName"));
        return Response.ok(replicationPolicyJson(policy)).build();
    }

    @GET
    @Path("/n/{namespaceName}/b/{bucketName}/replicationPolicies/{replicationId}")
    public Response getReplicationPolicy(@PathParam("namespaceName") String namespaceName,
                                         @PathParam("bucketName") String bucketName,
                                         @PathParam("replicationId") String replicationId) {
        return Response.ok(replicationPolicyJson(
                service.getReplicationPolicy(namespaceName, bucketName, replicationId))).build();
    }

    /** A bare JSON array of ReplicationPolicySummary, paged with {@code opc-next-page}. */
    @GET
    @Path("/n/{namespaceName}/b/{bucketName}/replicationPolicies")
    public Response listReplicationPolicies(@PathParam("namespaceName") String namespaceName,
                                            @PathParam("bucketName") String bucketName,
                                            @QueryParam("limit") Integer limit,
                                            @QueryParam("page") String page) {
        List<Map<String, Object>> summaries = service.listReplicationPolicies(namespaceName, bucketName).stream()
                .map(ObjectStorageController::replicationPolicyJson)
                .toList();
        return paged(summaries, limit, page);
    }

    @DELETE
    @Path("/n/{namespaceName}/b/{bucketName}/replicationPolicies/{replicationId}")
    public Response deleteReplicationPolicy(@PathParam("namespaceName") String namespaceName,
                                            @PathParam("bucketName") String bucketName,
                                            @PathParam("replicationId") String replicationId) {
        service.deleteReplicationPolicy(namespaceName, bucketName, replicationId);
        return Response.noContent().build();
    }

    /** A bare JSON array of ReplicationSource, paged with {@code opc-next-page}. */
    @GET
    @Path("/n/{namespaceName}/b/{bucketName}/replicationSources")
    public Response listReplicationSources(@PathParam("namespaceName") String namespaceName,
                                           @PathParam("bucketName") String bucketName,
                                           @QueryParam("limit") Integer limit,
                                           @QueryParam("page") String page) {
        List<Map<String, Object>> sources = service.listReplicationSources(namespaceName, bucketName).stream()
                .map(ObjectStorageController::replicationSourceJson)
                .toList();
        return paged(sources, limit, page);
    }

    @POST
    @Path("/n/{namespaceName}/b/{bucketName}/actions/makeBucketWritable")
    public Response makeBucketWritable(@PathParam("namespaceName") String namespaceName,
                                       @PathParam("bucketName") String bucketName) {
        service.makeBucketWritable(namespaceName, bucketName);
        return Response.ok().build();
    }

    // ── Work requests (Object Storage exposes them unversioned at the root) ────

    @GET
    @Path("/workRequests/{workRequestId}")
    public Response getWorkRequest(@PathParam("workRequestId") String workRequestId) {
        StoredWorkRequest wr = workRequests.get("objectstorage", workRequestId);
        return Response.ok(wr.toWire()).build();
    }

    @GET
    @Path("/workRequests")
    public Response listWorkRequests(@QueryParam("compartmentId") String compartmentId,
                                     @QueryParam("limit") Integer limit,
                                     @QueryParam("page") String page) {
        compartments.requireInQuery(compartmentId);
        OciPage.Page<Map<String, Object>> result = OciPage.paginate(
                workRequests.list("objectstorage", compartmentId).stream()
                        .map(StoredWorkRequest::toWire).toList(), limit, page);
        Response.ResponseBuilder builder = Response.ok(result.items());
        if (result.hasNextPage()) {
            builder.header(OciPage.OPC_NEXT_PAGE, result.nextPage());
        }
        return builder.build();
    }

    @GET
    @Path("/workRequests/{workRequestId}/errors")
    public Response listWorkRequestErrors(@PathParam("workRequestId") String workRequestId) {
        workRequests.get("objectstorage", workRequestId);
        return Response.ok(List.of()).build();
    }

    @GET
    @Path("/workRequests/{workRequestId}/logs")
    public Response listWorkRequestLogs(@PathParam("workRequestId") String workRequestId) {
        workRequests.get("objectstorage", workRequestId);
        return Response.ok(List.of()).build();
    }

    // ── Shared response builders ───────────────────────────────────────────────

    static Response objectResponse(StoredOsObject o, String range, boolean includeBody) {
        byte[] data = o.getData();
        int status = 200;
        String contentRange = null;
        if (range != null && range.startsWith("bytes=")) {
            int[] bounds = parseRange(range, data.length);
            byte[] slice = new byte[bounds[1] - bounds[0] + 1];
            System.arraycopy(data, bounds[0], slice, 0, slice.length);
            contentRange = "bytes " + bounds[0] + "-" + bounds[1] + "/" + data.length;
            data = slice;
            status = 206;
        }
        Response.ResponseBuilder builder = Response.status(status)
                .header("etag", o.getEtag())
                .header("last-modified", RFC_1123.format(Instant.parse(o.getTimeModified())))
                .header("storage-tier", o.getStorageTier())
                .header(VERSION_ID, o.getVersionId());
        if (o.getMultipartMd5() != null) {
            builder.header("opc-multipart-md5", o.getMultipartMd5());
        } else {
            builder.header("content-md5", o.getMd5());
        }
        if (contentRange != null) {
            builder.header("content-range", contentRange);
        }
        addContentHeaders(builder, o);
        if (o.getMetadata() != null) {
            o.getMetadata().forEach((k, v) -> builder.header("opc-meta-" + k, v));
        }
        if (includeBody) {
            builder.entity(data).type(o.getContentType());
        } else {
            builder.header("content-length", String.valueOf(data.length))
                    .type(o.getContentType());
        }
        return builder.build();
    }

    /**
     * The first and last position of a single {@code a-b}, {@code a-} or {@code -n} range. A malformed range is
     * {@code 400 InvalidParameter}; a well-formed one that holds no byte of the object is {@code 416}.
     */
    private static int[] parseRange(String range, int size) {
        Matcher spec = BYTE_RANGE.matcher(range);
        if (!spec.matches() || (spec.group(1).isEmpty() && spec.group(2).isEmpty())) {
            throw OciException.invalidParameter("Invalid Range: " + range);
        }
        long from;
        long to;
        try {
            if (spec.group(1).isEmpty()) {
                from = Math.max(0, size - Long.parseLong(spec.group(2)));
                to = size - 1;
            } else {
                from = Long.parseLong(spec.group(1));
                to = spec.group(2).isEmpty() ? Long.MAX_VALUE : Long.parseLong(spec.group(2));
                if (from > to) {
                    throw OciException.invalidParameter("Invalid Range: " + range);
                }
            }
        } catch (NumberFormatException e) {
            throw OciException.invalidParameter("Invalid Range: " + range);
        }
        if (from >= size) {
            throw OciException.invalidRange("The requested range is not satisfiable: " + range);
        }
        return new int[]{(int) from, (int) Math.min(to, size - 1)};
    }

    private static Map<String, Object> partSummary(int partNumber, StoredMultipartUpload.Part part) {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("etag", part.getEtag());
        summary.put("md5", ObjectStorageService.partMd5(part));
        summary.put("size", part.getData().length);
        summary.put("partNumber", partNumber);
        return summary;
    }

    private static Map<String, Object> bucketSummary(StoredBucket b) {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("namespace", b.getNamespace());
        summary.put("name", b.getName());
        summary.put("compartmentId", b.getCompartmentId());
        summary.put("createdBy", b.getCreatedBy());
        summary.put("timeCreated", b.getTimeCreated());
        summary.put("etag", b.getEtag());
        if (b.getFreeformTags() != null) {
            summary.put("freeformTags", b.getFreeformTags());
        }
        if (b.getDefinedTags() != null) {
            summary.put("definedTags", b.getDefinedTags());
        }
        return summary;
    }

    private static Map<String, Object> objectSummary(StoredOsObject o, String fields) {
        Map<String, Object> summary = new LinkedHashMap<>();
        // Default fields are name,size,timeCreated,md5; extra requested fields are additive.
        boolean all = fields == null || fields.isBlank();
        List<String> requested = all ? List.of("name", "size", "timeCreated", "md5")
                : List.of(fields.split(","));
        summary.put("name", o.getName());
        if (requested.contains("size")) {
            summary.put("size", o.getData().length);
        }
        if (requested.contains("timeCreated")) {
            summary.put("timeCreated", o.getTimeCreated());
        }
        if (requested.contains("md5")) {
            summary.put("md5", o.getMd5());
        }
        if (requested.contains("etag")) {
            summary.put("etag", o.getEtag());
        }
        if (requested.contains("timeModified")) {
            summary.put("timeModified", o.getTimeModified());
        }
        if (requested.contains("storageTier")) {
            summary.put("storageTier", o.getStorageTier());
        }
        return summary;
    }

    /** An ObjectVersionSummary. A delete marker has only the four fields every item carries. */
    private static Map<String, Object> versionSummary(StoredOsObject o, String fields) {
        Set<String> requested = new HashSet<>();
        if (fields != null) {
            for (String field : fields.split(",")) {
                requested.add(field.trim().toLowerCase(Locale.ROOT));
            }
        }
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("name", o.getName());
        if (!o.isDeleteMarker()) {
            if (requested.contains("size")) {
                summary.put("size", o.getData().length);
            }
            if (requested.contains("timecreated")) {
                summary.put("timeCreated", o.getTimeCreated());
            }
        }
        summary.put("timeModified", o.getTimeModified());
        if (!o.isDeleteMarker()) {
            if (requested.contains("etag")) {
                summary.put("etag", o.getEtag());
            }
            if (requested.contains("storagetier")) {
                summary.put("storageTier", o.getStorageTier());
            }
        }
        summary.put("versionId", o.getVersionId());
        summary.put("isDeleteMarker", o.isDeleteMarker());
        if (!o.isDeleteMarker() && requested.contains("md5")) {
            summary.put("md5", o.getMd5());
        }
        return summary;
    }

    private static Map<String, Object> multipartJson(StoredMultipartUpload u) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("namespace", u.getNamespace());
        json.put("bucket", u.getBucket());
        json.put("object", u.getObject());
        json.put("uploadId", u.getUploadId());
        json.put("timeCreated", u.getTimeCreated());
        return json;
    }

    private Map<String, Object> parJson(StoredPar par, boolean includeUri) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("id", par.getId());
        json.put("name", par.getName());
        json.put("accessType", par.getAccessType());
        json.put("timeExpires", par.getTimeExpires());
        json.put("timeCreated", par.getTimeCreated());
        if (par.getObjectName() != null) {
            json.put("objectName", par.getObjectName());
        }
        if (par.getBucketListingAction() != null) {
            json.put("bucketListingAction", par.getBucketListingAction());
        }
        String accessPath = "/p/" + par.getToken() + "/n/" + par.getNamespace()
                + "/b/" + par.getBucket() + "/o/"
                + (par.getObjectName() != null ? par.getObjectName() : "");
        // Only CreatePreauthenticatedRequest returns the URL: Get and List answer with
        // PreauthenticatedRequestSummary, which carries neither field, and the token
        // cannot be retrieved after creation.
        if (includeUri) {
            json.put("accessUri", accessPath);
            json.put("fullPath", ociContext.baseUrl() + accessPath);
        }
        return json;
    }

    private static Map<String, Object> replicationPolicyJson(StoredReplicationPolicy policy) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("id", policy.getId());
        json.put("name", policy.getName());
        json.put("destinationRegionName", policy.getDestinationRegionName());
        json.put("destinationBucketName", policy.getDestinationBucketName());
        json.put("timeCreated", policy.getTimeCreated());
        // Mandatory in the model, yet null on real OCI until the first change is replicated.
        json.put("timeLastSync", policy.getTimeLastSync());
        json.put("status", policy.getStatus());
        json.put("statusMessage", policy.getStatusMessage());
        return json;
    }

    private static Map<String, Object> replicationSourceJson(StoredReplicationPolicy policy) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("policyName", policy.getName());
        json.put("sourceRegionName", policy.getSourceRegionName());
        json.put("sourceBucketName", policy.getSourceBucketName());
        return json;
    }

    private static Response paged(List<Map<String, Object>> all, Integer limit, String page) {
        OciPage.Page<Map<String, Object>> result = OciPage.paginate(all, limit, page);
        Response.ResponseBuilder builder = Response.ok(result.items());
        if (result.hasNextPage()) {
            builder.header(OciPage.OPC_NEXT_PAGE, result.nextPage());
        }
        return builder.build();
    }

    static ContentHeaders contentHeaders(HttpHeaders headers) {
        return new ContentHeaders(headers.getHeaderString("Cache-Control"),
                headers.getHeaderString("Content-Disposition"), headers.getHeaderString("Content-Encoding"),
                headers.getHeaderString("Content-Language"));
    }

    static void addContentHeaders(Response.ResponseBuilder builder, StoredOsObject o) {
        ContentHeaders contentHeaders = o.getContentHeaders();
        if (contentHeaders != null) {
            builder.header("cache-control", contentHeaders.cacheControl())
                    .header("content-disposition", contentHeaders.contentDisposition())
                    .header("content-encoding", contentHeaders.contentEncoding())
                    .header("content-language", contentHeaders.contentLanguage());
        }
    }

    private static Map<String, String> opcMeta(HttpHeaders headers) {
        Map<String, String> meta = new LinkedHashMap<>();
        headers.getRequestHeaders().forEach((name, values) -> {
            String lower = name.toLowerCase(Locale.ROOT);
            if (lower.startsWith("opc-meta-") && !values.isEmpty()) {
                meta.put(lower.substring("opc-meta-".length()), values.get(0));
            }
        });
        return meta;
    }

    /** ObjectLifecyclePolicy: {@code timeCreated} and the rules, each field as the client sent it. */
    private static Map<String, Object> lifecyclePolicyJson(StoredLifecyclePolicy policy) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("timeCreated", policy.getTimeCreated());
        json.put("items", policy.getItems().stream().map(ObjectStorageController::lifecycleRuleJson).toList());
        return json;
    }

    private static Map<String, Object> lifecycleRuleJson(StoredLifecycleRule rule) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("name", rule.getName());
        json.put("action", rule.getAction());
        json.put("timeAmount", rule.getTimeAmount());
        json.put("timeUnit", rule.getTimeUnit());
        json.put("isEnabled", rule.isEnabled());
        if (rule.getTarget() != null) {
            json.put("target", rule.getTarget());
        }
        StoredObjectNameFilter filter = rule.getObjectNameFilter();
        if (filter != null) {
            Map<String, Object> filterJson = new LinkedHashMap<>();
            if (filter.getInclusionPrefixes() != null) {
                filterJson.put("inclusionPrefixes", filter.getInclusionPrefixes());
            }
            if (filter.getInclusionPatterns() != null) {
                filterJson.put("inclusionPatterns", filter.getInclusionPatterns());
            }
            if (filter.getExclusionPatterns() != null) {
                filterJson.put("exclusionPatterns", filter.getExclusionPatterns());
            }
            json.put("objectNameFilter", filterJson);
        }
        return json;
    }

    /** For an object that the request body names: the policy filter sees only the names in the path. */
    private void refuseIfDenied(String method, String namespaceName, String bucketName, String... objectNames) {
        ObjectStoragePermissions.Operation operation = ObjectStoragePermissions.BY_METHOD.get(method);
        for (String objectName : objectNames) {
            refuseIfDenied(operation.name(), operation.alternatives(), namespaceName, bucketName, objectName);
        }
    }

    private void refuseIfDenied(String operation, List<List<Permission>> alternatives, String namespaceName,
                                String bucketName, String objectName) {
        if (policies.enabled() && policies.denies(operation, alternatives,
                service.getBucket(namespaceName, bucketName).getCompartmentId(),
                Map.of("target.bucket.name", bucketName, "target.object.name", objectName))) {
            throw service.bucketNotFound(bucketName);
        }
    }

    private static String str(Map<String, Object> body, String key) {
        if (body == null) {
            return null;
        }
        Object value = body.get(key);
        return value instanceof String s && !s.isBlank() ? s : null;
    }

    private static String rawText(Map<String, Object> body, String key) {
        if (body == null || body.get(key) == null) {
            return null;
        }
        return String.valueOf(body.get(key));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> stringMap(Map<String, Object> body, String key) {
        return body != null && body.get(key) instanceof Map<?, ?> m ? (Map<String, String>) m : null;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Map<String, Object>> definedTags(Map<String, Object> body) {
        return body != null && body.get("definedTags") instanceof Map<?, ?> m
                ? (Map<String, Map<String, Object>>) m : null;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> partsToCommit(Map<String, Object> body) {
        if (body == null || !(body.get("partsToCommit") instanceof List<?> list)) {
            return null;
        }
        return (List<Map<String, Object>>) list;
    }

    @SuppressWarnings("unchecked")
    static List<ObjectStorageService.BatchDeleteItem> batchDeleteItems(Map<String, Object> body) {
        if (body == null || !(body.get("objects") instanceof List<?> list)) {
            throw OciException.invalidParameter("malformed objects");
        }
        return list.stream()
                .map(entry -> {
                    if (!(entry instanceof Map<?, ?>)) {
                        throw OciException.invalidParameter("each object must be an object");
                    }
                    Map<String, Object> object = (Map<String, Object>) entry;
                    String objectName = str(object, "objectName");
                    if (objectName == null) {
                        throw OciException.missingParameter("objectName is required for each object");
                    }
                    String ifMatch = str(object, "ifMatch");
                    if (object.containsKey("ifMatch") && ifMatch == null) {
                        throw OciException.invalidParameter("ifMatch must be a non-blank string");
                    }
                    return new ObjectStorageService.BatchDeleteItem(objectName, ifMatch);
                })
                .toList();
    }

    private static Boolean bool(Map<String, Object> body, String key) {
        return body != null && body.get(key) instanceof Boolean b ? b : null;
    }

}
