package io.floci.oci.core.workrequest;

import io.floci.oci.core.common.MediaTypes;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.common.OciPage;
import io.floci.oci.core.common.ServiceRegistry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Response;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * GetWorkRequest, ListWorkRequestErrors and ListWorkRequestLogs on
 * {@code /20160918/workRequests/{id}[/errors|/logs]}, the paths both Identity's work requests
 * and the core work-request client (oci-go-sdk/workrequests, used for VCN and subnet compartment
 * moves, and every Autonomous Database operation) poll. It belongs to no single service, so no service descriptor registers it and the
 * enabled check runs here against the service that created the work request: disabling one of
 * them never stops the other's work requests from being polled.
 */
@Path("/20160918")
@ApplicationScoped
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
public class IaasWorkRequestController {

    private static final Set<String> SERVICES = Set.of("identity", "networking", "database", "compute");
    private static final Set<String> SORT_ORDERS = Set.of("ASC", "DESC");

    private final WorkRequestService workRequests;
    private final ServiceRegistry serviceRegistry;

    @Inject
    public IaasWorkRequestController(WorkRequestService workRequests, ServiceRegistry serviceRegistry) {
        this.workRequests = workRequests;
        this.serviceRegistry = serviceRegistry;
    }

    @GET
    @Path("/workRequests/{workRequestId}")
    public Response getWorkRequest(@PathParam("workRequestId") String workRequestId) {
        return Response.ok(served(workRequestId).toWire()).build();
    }

    /** ListWorkRequestErrors: a bare array of {@code WorkRequestError}, paginated. */
    @GET
    @Path("/workRequests/{workRequestId}/errors")
    public Response listWorkRequestErrors(@PathParam("workRequestId") String workRequestId,
                                          @QueryParam("limit") Integer limit,
                                          @QueryParam("page") String page,
                                          @QueryParam("sortOrder") String sortOrder) {
        StoredWorkRequest wr = served(workRequestId);
        boolean descending = descending(sortOrder);
        String timestamp = wr.getTimeFinished() != null ? wr.getTimeFinished()
                : wr.getTimeStarted() != null ? wr.getTimeStarted() : wr.getTimeAccepted();
        List<Map<String, Object>> errors = new ArrayList<>();
        for (StoredWorkRequest.ErrorEntry error : wr.getErrors()) {
            Map<String, Object> wire = new LinkedHashMap<>();
            wire.put("code", error.getCode());
            wire.put("message", error.getMessage());
            wire.put("timestamp", timestamp);
            errors.add(wire);
        }
        if (descending) {
            Collections.reverse(errors);
        }
        return page(errors, limit, page);
    }

    /** ListWorkRequestLogs: a bare array of {@code WorkRequestLogEntry}; floci-oci keeps none. */
    @GET
    @Path("/workRequests/{workRequestId}/logs")
    public Response listWorkRequestLogs(@PathParam("workRequestId") String workRequestId,
                                        @QueryParam("limit") Integer limit,
                                        @QueryParam("page") String page,
                                        @QueryParam("sortOrder") String sortOrder) {
        served(workRequestId);
        descending(sortOrder);
        return page(List.of(), limit, page);
    }

    /** The work request, when it belongs to a service served here and that service is enabled. */
    private StoredWorkRequest served(String workRequestId) {
        StoredWorkRequest wr = workRequests.get(workRequestId);
        if (!SERVICES.contains(wr.getService())) {
            throw OciException.notAuthorizedOrNotFound(
                    "Work request not found or not authorized: " + workRequestId);
        }
        if (!serviceRegistry.isServiceEnabled(wr.getService())) {
            throw OciException.serviceUnavailable("Service " + wr.getService() + " is not enabled.");
        }
        return wr;
    }

    private static boolean descending(String sortOrder) {
        if (sortOrder != null && !SORT_ORDERS.contains(sortOrder)) {
            throw OciException.invalidParameter("Invalid sortOrder: " + sortOrder);
        }
        return "DESC".equals(sortOrder);
    }

    private static Response page(List<Map<String, Object>> items, Integer limit, String page) {
        OciPage.Page<Map<String, Object>> result = OciPage.paginate(items, limit, page);
        Response.ResponseBuilder builder = Response.ok(result.items());
        if (result.hasNextPage()) {
            builder.header(OciPage.OPC_NEXT_PAGE, result.nextPage());
        }
        return builder.build();
    }
}
