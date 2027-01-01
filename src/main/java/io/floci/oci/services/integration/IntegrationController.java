package io.floci.oci.services.integration;

import io.floci.oci.core.common.MediaTypes;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.common.OciPage;
import io.floci.oci.core.common.Timestamps;
import io.floci.oci.core.workrequest.StoredWorkRequest;
import io.floci.oci.core.workrequest.WorkRequestService;
import io.floci.oci.services.identity.CompartmentValidator;
import io.floci.oci.services.integration.model.StoredIntegrationInstance;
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

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Oracle Integration, API version {@code 20190131}. Every change is answered with 202, no body and an
 * {@code opc-work-request-id}, creates included: clients find the new instance in the work request. Lists are bare
 * JSON arrays paged with {@code opc-next-page}.
 */
@Path("/20190131")
@ApplicationScoped
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class IntegrationController {

    private static final String NOT_EMULATED = "addLogAnalyticsLogGroup|removeLogAnalyticsLogGroup"
            + "|addOracleManagedCustomEndpoint|removeOracleManagedCustomEndpoint"
            + "|changePrivateEndpointOutboundConnection|convertInstance"
            + "|enableProcessAutomation|disableProcessAutomation|failover";

    private final IntegrationService service;
    private final WorkRequestService workRequests;
    private final CompartmentValidator compartments;

    @Inject
    public IntegrationController(IntegrationService service, WorkRequestService workRequests,
                                 CompartmentValidator compartments) {
        this.service = service;
        this.workRequests = workRequests;
        this.compartments = compartments;
    }

    // ── Integration instances ──────────────────────────────────────────────────

    @POST
    @Path("/integrationInstances")
    public Response createIntegrationInstance(Map<String, Object> body) {
        Map<String, Object> details = IntegrationRequests.body(body);
        try (CompartmentValidator.Use ignored = use(IntegrationRequests.requireCompartmentId(details))) {
            return accepted(service.create(details));
        }
    }

    @GET
    @Path("/integrationInstances/{integrationInstanceId}")
    public Response getIntegrationInstance(@PathParam("integrationInstanceId") String integrationInstanceId) {
        StoredIntegrationInstance instance = service.get(integrationInstanceId);
        return Response.ok(instance.toWire()).header("etag", instance.getEtag()).build();
    }

    @GET
    @Path("/integrationInstances")
    public Response listIntegrationInstances(@QueryParam("compartmentId") String compartmentId,
                                             @QueryParam("displayName") String displayName,
                                             @QueryParam("lifecycleState") String lifecycleState,
                                             @QueryParam("limit") Integer limit,
                                             @QueryParam("page") String page,
                                             @QueryParam("sortOrder") String sortOrder,
                                             @QueryParam("sortBy") String sortBy) {
        requireCompartment(compartmentId);
        if (limit != null && limit < 1) {
            throw IntegrationService.cannotList();
        }
        return page(service.list(compartmentId, displayName, lifecycleState, sortBy, sortOrder).stream()
                .map(StoredIntegrationInstance::toSummary).toList(), limit, page);
    }

    @PUT
    @Path("/integrationInstances/{integrationInstanceId}")
    public Response updateIntegrationInstance(@PathParam("integrationInstanceId") String integrationInstanceId,
                                              @HeaderParam("if-match") String ifMatch, Map<String, Object> body) {
        return accepted(service.update(integrationInstanceId, IntegrationRequests.body(body), ifMatch));
    }

    @DELETE
    @Path("/integrationInstances/{integrationInstanceId}")
    public Response deleteIntegrationInstance(@PathParam("integrationInstanceId") String integrationInstanceId,
                                              @HeaderParam("if-match") String ifMatch) {
        return accepted(service.delete(integrationInstanceId, ifMatch));
    }

    @POST
    @Path("/integrationInstances/{integrationInstanceId}/actions/changeCompartment")
    public Response changeIntegrationInstanceCompartment(
            @PathParam("integrationInstanceId") String integrationInstanceId,
            @HeaderParam("if-match") String ifMatch, Map<String, Object> body) {
        String compartmentId = IntegrationRequests.requireCompartmentId(IntegrationRequests.body(body));
        try (CompartmentValidator.Use ignored = use(compartmentId)) {
            return accepted(service.changeCompartment(integrationInstanceId, compartmentId, ifMatch));
        }
    }

    @POST
    @Path("/integrationInstances/{integrationInstanceId}/actions/changeNetworkEndpoint")
    public Response changeIntegrationInstanceNetworkEndpoint(
            @PathParam("integrationInstanceId") String integrationInstanceId,
            @HeaderParam("if-match") String ifMatch, Map<String, Object> body) {
        return accepted(service.changeNetworkEndpoint(integrationInstanceId, IntegrationRequests.body(body), ifMatch));
    }

    @POST
    @Path("/integrationInstances/{integrationInstanceId}/actions/extendDataRetention")
    public Response extendDataRetention(@PathParam("integrationInstanceId") String integrationInstanceId,
                                        @HeaderParam("if-match") String ifMatch, Map<String, Object> body) {
        return accepted(service.extendDataRetention(integrationInstanceId, IntegrationRequests.body(body), ifMatch));
    }

    @POST
    @Path("/integrationInstances/{integrationInstanceId}/actions/start")
    @Consumes(MediaType.WILDCARD)
    public Response startIntegrationInstance(@PathParam("integrationInstanceId") String integrationInstanceId,
                                             @HeaderParam("if-match") String ifMatch) {
        return accepted(service.start(integrationInstanceId, ifMatch));
    }

    @POST
    @Path("/integrationInstances/{integrationInstanceId}/actions/stop")
    @Consumes(MediaType.WILDCARD)
    public Response stopIntegrationInstance(@PathParam("integrationInstanceId") String integrationInstanceId,
                                            @HeaderParam("if-match") String ifMatch) {
        return accepted(service.stop(integrationInstanceId, ifMatch));
    }

    /** An unknown instance is still a 404; a known one answers 501 for what floci-oci does not emulate. */
    @POST
    @Path("/integrationInstances/{integrationInstanceId}/actions/{action: " + NOT_EMULATED + "}")
    @Consumes(MediaType.WILDCARD)
    public Response notEmulated(@PathParam("integrationInstanceId") String integrationInstanceId,
                                @PathParam("action") String action) {
        service.get(integrationInstanceId);
        throw OciException.notImplemented("The action " + action
                + " of Integration instances is not emulated by floci-oci");
    }

    // ── Work requests ──────────────────────────────────────────────────────────

    @GET
    @Path("/workRequests/{workRequestId}")
    public Response getWorkRequest(@PathParam("workRequestId") String workRequestId) {
        return Response.ok(workRequestWire(workRequest(workRequestId))).build();
    }

    /** Newest first, which is not recorded: the operation takes no sort parameters. */
    @GET
    @Path("/workRequests")
    public Response listWorkRequests(@QueryParam("compartmentId") String compartmentId,
                                     @QueryParam("integrationInstanceId") String integrationInstanceId,
                                     @QueryParam("limit") Integer limit,
                                     @QueryParam("page") String page) {
        requireCompartment(compartmentId);
        Comparator<StoredWorkRequest> oldestFirst = Timestamps.byTime(StoredWorkRequest::getTimeAccepted)
                .thenComparing(StoredWorkRequest::getId);
        return page(workRequests.list(IntegrationService.WR_SERVICE, compartmentId).stream()
                .filter(wr -> integrationInstanceId == null || wr.getResources().stream()
                        .anyMatch(resource -> integrationInstanceId.equals(resource.getIdentifier())))
                .sorted(oldestFirst.reversed())
                .map(IntegrationController::workRequestWire)
                .toList(), limit, page);
    }

    @GET
    @Path("/workRequests/{workRequestId}/errors")
    public Response listWorkRequestErrors(@PathParam("workRequestId") String workRequestId,
                                          @QueryParam("compartmentId") String compartmentId,
                                          @QueryParam("limit") Integer limit,
                                          @QueryParam("page") String page) {
        return nothingOf(workRequestId, compartmentId, limit, page);
    }

    @GET
    @Path("/workRequests/{workRequestId}/logs")
    public Response listWorkRequestLogs(@PathParam("workRequestId") String workRequestId,
                                        @QueryParam("compartmentId") String compartmentId,
                                        @QueryParam("limit") Integer limit,
                                        @QueryParam("page") String page) {
        return nothingOf(workRequestId, compartmentId, limit, page);
    }

    // ── Helpers ────────────────────────────────────────────────────────────────

    /** The errors and logs of a work request: no operation fails later than its answer, and no log is kept. */
    private Response nothingOf(String workRequestId, String compartmentId, Integer limit, String page) {
        requireCompartment(compartmentId);
        workRequest(workRequestId);
        return page(List.of(), limit, page);
    }

    private StoredWorkRequest workRequest(String workRequestId) {
        return workRequests.get(IntegrationService.WR_SERVICE, workRequestId);
    }

    /** The Integration WorkRequest has no errors field: they are served by the errors operation. */
    private static Map<String, Object> workRequestWire(StoredWorkRequest workRequest) {
        Map<String, Object> wire = new LinkedHashMap<>(workRequest.toWire());
        wire.remove("errors");
        return wire;
    }

    /** Keeps the compartment from being deleted. An unknown one is a 404 here, though it is named in the body. */
    private CompartmentValidator.Use use(String compartmentId) {
        compartments.requireInQuery(compartmentId);
        return compartments.useInBody(compartmentId);
    }

    private void requireCompartment(String compartmentId) {
        if (compartmentId == null || compartmentId.isBlank()) {
            throw OciException.missingParameter("compartmentId or integrationInstanceId must be provided");
        }
        compartments.requireInQuery(compartmentId);
    }

    private static Response accepted(String workRequestId) {
        return Response.accepted().header("opc-work-request-id", workRequestId).build();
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
