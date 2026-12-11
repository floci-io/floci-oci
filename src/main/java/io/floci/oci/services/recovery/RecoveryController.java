package io.floci.oci.services.recovery;

import io.floci.oci.core.common.MediaTypes;
import io.floci.oci.core.common.Timestamps;
import io.floci.oci.core.workrequest.StoredWorkRequest;
import io.floci.oci.core.workrequest.WorkRequestService;
import io.floci.oci.services.identity.CompartmentValidator;
import io.floci.oci.services.recovery.model.StoredRecoveryServiceSubnet;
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
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Database Autonomous Recovery Service, API version {@code 20210216}. Create returns 201 with the
 * RecoveryServiceSubnet body, {@code etag}, {@code location} and {@code opc-work-request-id}; update,
 * delete and change compartment return 202 with no body, only {@code opc-work-request-id}. Lists are wrapped in {@code {"items": [...]}} and paged with
 * {@code opc-next-page}.
 */
@Path("/20210216")
@ApplicationScoped
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class RecoveryController {

    private static final String WORK_REQUEST_ID = "opc-work-request-id";
    private static final Set<String> WORK_REQUEST_STATUSES = Set.of("ACCEPTED", "WAITING", "IN_PROGRESS",
            "FAILED", "SUCCEEDED", "CANCELING", "CANCELED");

    private final RecoveryService service;
    private final WorkRequestService workRequests;
    private final CompartmentValidator compartments;

    @Inject
    public RecoveryController(RecoveryService service, WorkRequestService workRequests,
                              CompartmentValidator compartments) {
        this.service = service;
        this.workRequests = workRequests;
        this.compartments = compartments;
    }

    // ── Recovery Service subnets ───────────────────────────────────────────────

    @POST
    @Path("/recoveryServiceSubnets")
    public Response createRecoveryServiceSubnet(Map<String, Object> body, @Context UriInfo uriInfo) {
        Map<String, Object> details = RecoveryRequests.body(body);
        String compartmentId = RecoveryRequests.string(details, "compartmentId");
        try (CompartmentValidator.Use ignored = compartments.useInBody(compartmentId)) {
            RecoveryService.Created created = service.createRecoveryServiceSubnet(details);
            // OCI answers 201 with an absolute Location that has no API version prefix.
            return Response.status(Response.Status.CREATED).entity(created.subnet().toWire())
                    .header("etag", created.subnet().getEtag())
                    .header(WORK_REQUEST_ID, created.workRequestId())
                    .header("location", uriInfo.getBaseUriBuilder().path("recoveryServiceSubnets")
                            .path(created.subnet().getId()).build().toString())
                    .build();
        }
    }

    @GET
    @Path("/recoveryServiceSubnets/{recoveryServiceSubnetId}")
    public Response getRecoveryServiceSubnet(@PathParam("recoveryServiceSubnetId") String recoveryServiceSubnetId) {
        StoredRecoveryServiceSubnet subnet = service.getRecoveryServiceSubnet(recoveryServiceSubnetId);
        return Response.ok(subnet.toWire()).header("etag", subnet.getEtag()).build();
    }

    @GET
    @Path("/recoveryServiceSubnets")
    public Response listRecoveryServiceSubnets(@QueryParam("compartmentId") String compartmentId,
                                               @QueryParam("lifecycleState") String lifecycleState,
                                               @QueryParam("displayName") String displayName,
                                               @QueryParam("id") String id,
                                               @QueryParam("vcnId") String vcnId,
                                               @QueryParam("limit") Integer limit,
                                               @QueryParam("page") String page,
                                               @QueryParam("sortOrder") String sortOrder,
                                               @QueryParam("sortBy") String sortBy) {
        compartments.requireInQuery(compartmentId);
        return RecoveryRequests.collection(service.listRecoveryServiceSubnets(compartmentId, lifecycleState,
                        displayName, id, vcnId, sortBy, sortOrder)
                .stream().map(StoredRecoveryServiceSubnet::toWire).toList(), limit, page);
    }

    @PUT
    @Path("/recoveryServiceSubnets/{recoveryServiceSubnetId}")
    public Response updateRecoveryServiceSubnet(@PathParam("recoveryServiceSubnetId") String recoveryServiceSubnetId,
                                                @HeaderParam("if-match") String ifMatch,
                                                Map<String, Object> body) {
        return accepted(service.updateRecoveryServiceSubnet(recoveryServiceSubnetId, RecoveryRequests.body(body),
                ifMatch));
    }

    @DELETE
    @Path("/recoveryServiceSubnets/{recoveryServiceSubnetId}")
    public Response deleteRecoveryServiceSubnet(@PathParam("recoveryServiceSubnetId") String recoveryServiceSubnetId,
                                                @HeaderParam("if-match") String ifMatch) {
        return accepted(service.deleteRecoveryServiceSubnet(recoveryServiceSubnetId, ifMatch));
    }

    @POST
    @Path("/recoveryServiceSubnets/{recoveryServiceSubnetId}/actions/changeCompartment")
    public Response changeRecoveryServiceSubnetCompartment(
            @PathParam("recoveryServiceSubnetId") String recoveryServiceSubnetId,
            @HeaderParam("if-match") String ifMatch,
            Map<String, Object> body) {
        String compartmentId = RecoveryRequests.requireString(RecoveryRequests.body(body), "compartmentId");
        try (CompartmentValidator.Use ignored = compartments.useInBody(compartmentId)) {
            return accepted(service.changeCompartment(recoveryServiceSubnetId, compartmentId, ifMatch));
        }
    }

    // ── Work requests ──────────────────────────────────────────────────────────

    @GET
    @Path("/workRequests/{workRequestId}")
    public Response getWorkRequest(@PathParam("workRequestId") String workRequestId) {
        return Response.ok(workRequestWire(workRequests.get(RecoveryService.WR_SERVICE, workRequestId))).build();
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
        RecoveryRequests.requireEnum(status, WORK_REQUEST_STATUSES, "status");
        RecoveryRequests.requireEnum(sortOrder, RecoveryRequests.SORT_ORDERS, "sortOrder");
        RecoveryRequests.requireEnum(sortBy, Set.of("timeAccepted"), "sortBy");
        Comparator<StoredWorkRequest> order = Timestamps.byTime(StoredWorkRequest::getTimeAccepted)
                .thenComparing(StoredWorkRequest::getId);
        if (!"ASC".equals(sortOrder)) {
            order = order.reversed();
        }
        return RecoveryRequests.collection(workRequests.list(RecoveryService.WR_SERVICE, compartmentId).stream()
                .filter(wr -> workRequestId == null || workRequestId.equals(wr.getId()))
                .filter(wr -> status == null || status.equals(wr.getStatus()))
                .filter(wr -> resourceId == null || wr.getResources().stream()
                        .anyMatch(resource -> resourceId.equals(resource.getIdentifier())))
                .sorted(order)
                .map(RecoveryController::workRequestWire)
                .toList(), limit, page);
    }

    @GET
    @Path("/workRequests/{workRequestId}/errors")
    public Response listWorkRequestErrors(@PathParam("workRequestId") String workRequestId,
                                          @QueryParam("limit") Integer limit,
                                          @QueryParam("page") String page,
                                          @QueryParam("sortBy") String sortBy,
                                          @QueryParam("sortOrder") String sortOrder) {
        RecoveryRequests.requireEnum(sortBy, Set.of("timeCreated"), "sortBy");
        RecoveryRequests.requireEnum(sortOrder, RecoveryRequests.SORT_ORDERS, "sortOrder");
        StoredWorkRequest workRequest = workRequests.get(RecoveryService.WR_SERVICE, workRequestId);
        List<Map<String, Object>> errors = workRequest.getErrors().stream().map(error -> {
            Map<String, Object> wire = new LinkedHashMap<>();
            wire.put("code", error.getCode());
            wire.put("message", error.getMessage());
            wire.put("timestamp", workRequest.getTimeFinished());
            return wire;
        }).toList();
        return RecoveryRequests.collection(errors, limit, page);
    }

    @GET
    @Path("/workRequests/{workRequestId}/logs")
    public Response listWorkRequestLogs(@PathParam("workRequestId") String workRequestId,
                                        @QueryParam("limit") Integer limit,
                                        @QueryParam("page") String page,
                                        @QueryParam("sortBy") String sortBy,
                                        @QueryParam("sortOrder") String sortOrder) {
        RecoveryRequests.requireEnum(sortBy, Set.of("timeCreated"), "sortBy");
        RecoveryRequests.requireEnum(sortOrder, RecoveryRequests.SORT_ORDERS, "sortOrder");
        workRequests.get(RecoveryService.WR_SERVICE, workRequestId);
        return RecoveryRequests.collection(List.of(), limit, page);
    }

    // ── Helpers ────────────────────────────────────────────────────────────────

    /** The Recovery WorkRequest has no errors field: they are served by the errors operation. */
    private static Map<String, Object> workRequestWire(StoredWorkRequest workRequest) {
        Map<String, Object> wire = workRequest.toWire();
        wire.remove("errors");
        return wire;
    }

    private static Response accepted(String workRequestId) {
        return Response.accepted().header(WORK_REQUEST_ID, workRequestId).build();
    }
}
