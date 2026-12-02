package io.floci.oci.services.apigateway;

import io.floci.oci.core.common.MediaTypes;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.workrequest.StoredWorkRequest;
import io.floci.oci.core.workrequest.WorkRequestService;
import io.floci.oci.services.identity.CompartmentValidator;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Response;

import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * API Gateway work requests, API version {@code 20190501} (oci-go-sdk/apigateway
 * WorkRequestsClient). Every API Gateway write finishes before it returns, so each work request is
 * SUCCEEDED, with no errors or logs, and cannot be canceled. ListWorkRequests returns
 * WorkRequestSummary items, which carry the OCID as {@code workRequestId} and no resources.
 */
@Path(ApiGatewayService.API_PREFIX + "/workRequests")
@ApplicationScoped
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
public class ApiGatewayWorkRequestController {

    private final WorkRequestService workRequests;
    private final CompartmentValidator compartments;

    @Inject
    public ApiGatewayWorkRequestController(WorkRequestService workRequests, CompartmentValidator compartments) {
        this.workRequests = workRequests;
        this.compartments = compartments;
    }

    @GET
    public Response listWorkRequests(@QueryParam("compartmentId") String compartmentId,
                                     @QueryParam("resourceId") String resourceId,
                                     @QueryParam("page") String page,
                                     @QueryParam("limit") Integer limit,
                                     @QueryParam("sortOrder") String sortOrder,
                                     @QueryParam("sortBy") String sortBy) {
        if (compartmentId == null || compartmentId.isBlank()) {
            throw OciException.missingParameter("Missing required parameter: compartmentId");
        }
        compartments.requireInQuery(compartmentId);
        ApiGatewayRequests.requireEnum(sortBy, ApiGatewayRequests.SORT_FIELDS, "sortBy");
        ApiGatewayRequests.requireEnum(sortOrder, ApiGatewayRequests.SORT_ORDERS, "sortOrder");
        // A work request has no display name, so both sort fields order by time accepted.
        Comparator<StoredWorkRequest> order = Comparator.comparing(StoredWorkRequest::getTimeAccepted)
                .thenComparing(StoredWorkRequest::getId);
        List<Map<String, Object>> items = workRequests.list(ApiGatewayService.SERVICE, compartmentId).stream()
                .filter(wr -> resourceId == null || wr.getResources().stream()
                        .anyMatch(resource -> resourceId.equals(resource.getIdentifier())))
                .sorted("ASC".equals(sortOrder) ? order : order.reversed())
                .map(ApiGatewayWire::workRequestSummary)
                .toList();
        return ApiGatewayRequests.collection(items, limit, page);
    }

    @GET
    @Path("/{workRequestId}")
    public Response getWorkRequest(@PathParam("workRequestId") String workRequestId) {
        return Response.ok(workRequests.get(ApiGatewayService.SERVICE, workRequestId).toWire()).build();
    }

    @GET
    @Path("/{workRequestId}/errors")
    public Response listWorkRequestErrors(@PathParam("workRequestId") String workRequestId,
                                          @QueryParam("limit") Integer limit,
                                          @QueryParam("page") String page) {
        workRequests.get(ApiGatewayService.SERVICE, workRequestId);
        return ApiGatewayRequests.collection(List.of(), limit, page);
    }

    @GET
    @Path("/{workRequestId}/logs")
    public Response listWorkRequestLogs(@PathParam("workRequestId") String workRequestId,
                                        @QueryParam("limit") Integer limit,
                                        @QueryParam("page") String page) {
        workRequests.get(ApiGatewayService.SERVICE, workRequestId);
        return ApiGatewayRequests.collection(List.of(), limit, page);
    }

    /** Every API Gateway work request has already finished, so there is nothing to cancel. */
    @DELETE
    @Path("/{workRequestId}")
    public Response cancelWorkRequest(@PathParam("workRequestId") String workRequestId) {
        StoredWorkRequest workRequest = workRequests.get(ApiGatewayService.SERVICE, workRequestId);
        throw OciException.conflict("Work request " + workRequestId + " is " + workRequest.getStatus()
                + " and cannot be canceled");
    }
}
