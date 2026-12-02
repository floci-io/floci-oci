package io.floci.oci.services.redis;

import io.floci.oci.core.common.MediaTypes;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.workrequest.StoredWorkRequest;
import io.floci.oci.core.workrequest.WorkRequestService;
import io.floci.oci.services.identity.CompartmentValidator;
import io.floci.oci.services.redis.model.StoredRedisCluster;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * OCI Cache (RedisClusterClient in oci-go-sdk/redis), API version {@code 20220315}. Create
 * returns the RedisCluster body with {@code etag} and {@code opc-work-request-id}; update, delete
 * and changeCompartment answer {@code 202} with only {@code opc-work-request-id}. Lists are
 * wrapped in {@code {"items": [...]}} and paged with {@code opc-next-page}.
 */
@Path(RedisService.API_PREFIX)
@ApplicationScoped
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class RedisClusterController {

    private static final String WORK_REQUEST_ID = "opc-work-request-id";
    private static final Set<String> WORK_REQUEST_STATUSES = Set.of("ACCEPTED", "IN_PROGRESS", "WAITING",
            "NEEDS_ATTENTION", "FAILED", "SUCCEEDED", "CANCELING", "CANCELED");

    private final RedisService service;
    private final WorkRequestService workRequests;
    private final CompartmentValidator compartments;

    @Inject
    public RedisClusterController(RedisService service, WorkRequestService workRequests,
                                  CompartmentValidator compartments) {
        this.service = service;
        this.workRequests = workRequests;
        this.compartments = compartments;
    }

    // ── Clusters ───────────────────────────────────────────────────────────────

    @POST
    @Path("/redisClusters")
    public Response createRedisCluster(Map<String, Object> body) {
        Map<String, Object> details = body(body);
        String compartmentId = RedisRequests.string(details, "compartmentId");
        try (CompartmentValidator.Use ignored = compartments.useInBody(compartmentId)) {
            RedisService.Created created = service.createCluster(details);
            return Response.ok(created.cluster().toWire())
                    .header("etag", created.cluster().getEtag())
                    .header(WORK_REQUEST_ID, created.workRequestId())
                    .build();
        }
    }

    @GET
    @Path("/redisClusters/{redisClusterId}")
    public Response getRedisCluster(@PathParam("redisClusterId") String redisClusterId) {
        StoredRedisCluster cluster = service.getCluster(redisClusterId);
        return Response.ok(cluster.toWire()).header("etag", cluster.getEtag()).build();
    }

    @GET
    @Path("/redisClusters")
    public Response listRedisClusters(@QueryParam("compartmentId") String compartmentId,
                                      @QueryParam("lifecycleState") String lifecycleState,
                                      @QueryParam("displayName") String displayName,
                                      @QueryParam("id") String id,
                                      @QueryParam("limit") Integer limit,
                                      @QueryParam("page") String page,
                                      @QueryParam("sortOrder") String sortOrder,
                                      @QueryParam("sortBy") String sortBy) {
        compartments.requireInQuery(compartmentId);
        return RedisRequests.collection(service.listClusters(compartmentId, lifecycleState, displayName, id,
                sortBy, sortOrder).stream().map(StoredRedisCluster::toSummaryWire).toList(), limit, page);
    }

    @PUT
    @Path("/redisClusters/{redisClusterId}")
    public Response updateRedisCluster(@PathParam("redisClusterId") String redisClusterId,
                                       @HeaderParam("if-match") String ifMatch,
                                       Map<String, Object> body) {
        return accepted(service.updateCluster(redisClusterId, body(body), ifMatch));
    }

    @DELETE
    @Path("/redisClusters/{redisClusterId}")
    public Response deleteRedisCluster(@PathParam("redisClusterId") String redisClusterId,
                                       @HeaderParam("if-match") String ifMatch) {
        return accepted(service.deleteCluster(redisClusterId, ifMatch));
    }

    @POST
    @Path("/redisClusters/{redisClusterId}/actions/changeCompartment")
    public Response changeRedisClusterCompartment(@PathParam("redisClusterId") String redisClusterId,
                                                  @HeaderParam("if-match") String ifMatch,
                                                  Map<String, Object> body) {
        String compartmentId = RedisRequests.requireString(body(body), "compartmentId");
        try (CompartmentValidator.Use ignored = compartments.useInBody(compartmentId)) {
            return accepted(service.changeCompartment(redisClusterId, compartmentId, ifMatch));
        }
    }

    @GET
    @Path("/redisClusters/{redisClusterId}/nodes")
    public Response listRedisClusterNodes(@PathParam("redisClusterId") String redisClusterId,
                                          @QueryParam("displayName") String displayName,
                                          @QueryParam("limit") Integer limit,
                                          @QueryParam("page") String page,
                                          @QueryParam("sortOrder") String sortOrder,
                                          @QueryParam("sortBy") String sortBy) {
        return RedisRequests.collection(service.listNodes(redisClusterId, displayName, sortBy, sortOrder),
                limit, page);
    }

    // ── Work requests ──────────────────────────────────────────────────────────

    @GET
    @Path("/workRequests/{workRequestId}")
    public Response getWorkRequest(@PathParam("workRequestId") String workRequestId) {
        return Response.ok(workRequestWire(workRequests.get(RedisService.WR_SERVICE, workRequestId))).build();
    }

    /**
     * CancelWorkRequest. floci-oci finishes or abandons its operations itself and cannot cancel
     * one from outside, so a known work request answers {@code 409 Conflict}, which a retry
     * cannot clear.
     */
    @DELETE
    @Path("/workRequests/{workRequestId}")
    public Response cancelWorkRequest(@PathParam("workRequestId") String workRequestId) {
        StoredWorkRequest workRequest = workRequests.get(RedisService.WR_SERVICE, workRequestId);
        throw OciException.conflict("Work request " + workRequestId + " is "
                + workRequest.getStatus() + " and cannot be canceled");
    }

    @GET
    @Path("/workRequests")
    public Response listWorkRequests(@QueryParam("compartmentId") String compartmentId,
                                     @QueryParam("workRequestId") String workRequestId,
                                     @QueryParam("status") String status,
                                     @QueryParam("resourceId") String resourceId,
                                     @QueryParam("limit") Integer limit,
                                     @QueryParam("page") String page,
                                     @QueryParam("sortOrder") String sortOrder,
                                     @QueryParam("sortBy") String sortBy) {
        compartments.requireInQuery(compartmentId);
        RedisRequests.requireEnum(status, WORK_REQUEST_STATUSES, "status");
        RedisRequests.requireEnum(sortOrder, RedisService.SORT_ORDERS, "sortOrder");
        RedisRequests.requireEnum(sortBy, Set.of("timeAccepted"), "sortBy");
        Comparator<StoredWorkRequest> order = Comparator.comparing(
                (StoredWorkRequest wr) -> Instant.parse(wr.getTimeAccepted()))
                .thenComparing(StoredWorkRequest::getId);
        if (!"ASC".equals(sortOrder)) {
            order = order.reversed();
        }
        return RedisRequests.collection(workRequests.list(RedisService.WR_SERVICE, compartmentId).stream()
                .filter(wr -> workRequestId == null || workRequestId.equals(wr.getId()))
                .filter(wr -> status == null || status.equals(wr.getStatus()))
                .filter(wr -> resourceId == null || wr.getResources().stream()
                        .anyMatch(resource -> resourceId.equals(resource.getIdentifier())))
                .sorted(order)
                .map(RedisClusterController::workRequestWire)
                .toList(), limit, page);
    }

    @GET
    @Path("/workRequests/{workRequestId}/errors")
    public Response listWorkRequestErrors(@PathParam("workRequestId") String workRequestId,
                                          @QueryParam("limit") Integer limit,
                                          @QueryParam("page") String page,
                                          @QueryParam("sortOrder") String sortOrder,
                                          @QueryParam("sortBy") String sortBy) {
        RedisRequests.requireEnum(sortOrder, RedisService.SORT_ORDERS, "sortOrder");
        RedisRequests.requireEnum(sortBy, Set.of("timeAccepted"), "sortBy");
        StoredWorkRequest workRequest = workRequests.get(RedisService.WR_SERVICE, workRequestId);
        List<Map<String, Object>> errors = workRequest.getErrors().stream().map(error -> {
            Map<String, Object> wire = new LinkedHashMap<>();
            wire.put("code", error.getCode());
            wire.put("message", error.getMessage());
            wire.put("timestamp", workRequest.getTimeFinished());
            return wire;
        }).toList();
        return RedisRequests.collection(errors, limit, page);
    }

    @GET
    @Path("/workRequests/{workRequestId}/logs")
    public Response listWorkRequestLogs(@PathParam("workRequestId") String workRequestId,
                                        @QueryParam("limit") Integer limit,
                                        @QueryParam("page") String page,
                                        @QueryParam("sortOrder") String sortOrder,
                                        @QueryParam("sortBy") String sortBy) {
        RedisRequests.requireEnum(sortOrder, RedisService.SORT_ORDERS, "sortOrder");
        RedisRequests.requireEnum(sortBy, Set.of("timeAccepted"), "sortBy");
        workRequests.get(RedisService.WR_SERVICE, workRequestId);
        return RedisRequests.collection(List.of(), limit, page);
    }

    // ── Helpers ────────────────────────────────────────────────────────────────

    /** The OCI Cache WorkRequest has no errors field: they are served by the errors operation. */
    private static Map<String, Object> workRequestWire(StoredWorkRequest workRequest) {
        Map<String, Object> wire = workRequest.toWire();
        wire.remove("errors");
        return wire;
    }

    private static Map<String, Object> body(Map<String, Object> body) {
        return body != null ? body : Map.of();
    }

    private static Response accepted(String workRequestId) {
        return Response.accepted().header(WORK_REQUEST_ID, workRequestId).build();
    }
}
