package io.floci.oci.services.connectorhub;

import io.floci.oci.core.common.MediaTypes;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.common.Timestamps;
import io.floci.oci.core.workrequest.StoredWorkRequest;
import io.floci.oci.core.workrequest.WorkRequestService;
import io.floci.oci.services.connectorhub.model.StoredServiceConnector;
import io.floci.oci.services.identity.CompartmentValidator;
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

import java.util.List;
import java.util.Map;

/**
 * Connector Hub, API version {@code 20200909} (oci-go-sdk sch/). Every change answers {@code 202} with no body and an
 * {@code opc-work-request-id}, from which clients learn the new connector's OCID. Lists are wrapped in
 * {@code {"items": [...]}} and paged with {@code opc-next-page}.
 */
@Path("/20200909")
@ApplicationScoped
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class ConnectorHubController {

    private final ConnectorHubService service;
    private final WorkRequestService workRequests;
    private final CompartmentValidator compartments;

    @Inject
    public ConnectorHubController(ConnectorHubService service, WorkRequestService workRequests,
                                  CompartmentValidator compartments) {
        this.service = service;
        this.workRequests = workRequests;
        this.compartments = compartments;
    }

    // ── Connectors ─────────────────────────────────────────────────────────────

    @POST
    @Path("/serviceConnectors")
    public Response createServiceConnector(Map<String, Object> body) {
        Map<String, Object> details = ConnectorHubRequests.body(body);
        String compartmentId = ConnectorHubRequests.requireString(details, "compartmentId", "compartmentId");
        try (CompartmentValidator.Use ignored = compartments.useInBody(compartmentId)) {
            return accepted(service.create(details));
        }
    }

    @GET
    @Path("/serviceConnectors/{serviceConnectorId}")
    public Response getServiceConnector(@PathParam("serviceConnectorId") String serviceConnectorId) {
        StoredServiceConnector connector = service.get(serviceConnectorId);
        return Response.ok(connector.toWire()).header("etag", connector.getEtag()).build();
    }

    @GET
    @Path("/serviceConnectors")
    public Response listServiceConnectors(@QueryParam("compartmentId") String compartmentId,
                                          @QueryParam("lifecycleState") String lifecycleState,
                                          @QueryParam("displayName") String displayName,
                                          @QueryParam("limit") Integer limit,
                                          @QueryParam("page") String page,
                                          @QueryParam("sortOrder") String sortOrder,
                                          @QueryParam("sortBy") String sortBy) {
        requireCompartment(compartmentId);
        return ConnectorHubRequests.collection(service.list(compartmentId, lifecycleState, displayName, sortBy,
                sortOrder).stream().map(StoredServiceConnector::toSummaryWire).toList(), limit, page);
    }

    @PUT
    @Path("/serviceConnectors/{serviceConnectorId}")
    public Response updateServiceConnector(@PathParam("serviceConnectorId") String serviceConnectorId,
                                           @HeaderParam("if-match") String ifMatch, Map<String, Object> body) {
        return accepted(service.update(serviceConnectorId, ConnectorHubRequests.body(body), ifMatch));
    }

    @DELETE
    @Path("/serviceConnectors/{serviceConnectorId}")
    public Response deleteServiceConnector(@PathParam("serviceConnectorId") String serviceConnectorId,
                                           @HeaderParam("if-match") String ifMatch) {
        return accepted(service.delete(serviceConnectorId, ifMatch));
    }

    @POST
    @Path("/serviceConnectors/{serviceConnectorId}/actions/activate")
    public Response activateServiceConnector(@PathParam("serviceConnectorId") String serviceConnectorId,
                                             @HeaderParam("if-match") String ifMatch) {
        return accepted(service.activate(serviceConnectorId, ifMatch));
    }

    @POST
    @Path("/serviceConnectors/{serviceConnectorId}/actions/deactivate")
    public Response deactivateServiceConnector(@PathParam("serviceConnectorId") String serviceConnectorId,
                                               @HeaderParam("if-match") String ifMatch) {
        return accepted(service.deactivate(serviceConnectorId, ifMatch));
    }

    @POST
    @Path("/serviceConnectors/{serviceConnectorId}/actions/changeCompartment")
    public Response changeServiceConnectorCompartment(@PathParam("serviceConnectorId") String serviceConnectorId,
                                                      @HeaderParam("if-match") String ifMatch,
                                                      Map<String, Object> body) {
        String compartmentId = ConnectorHubRequests.requireString(ConnectorHubRequests.body(body), "compartmentId",
                "compartmentId");
        try (CompartmentValidator.Use ignored = compartments.useInBody(compartmentId)) {
            return accepted(service.changeCompartment(serviceConnectorId, compartmentId, ifMatch));
        }
    }

    // ── Work requests ──────────────────────────────────────────────────────────

    @GET
    @Path("/workRequests/{workRequestId}")
    public Response getWorkRequest(@PathParam("workRequestId") String workRequestId) {
        return Response.ok(workRequests.get(ConnectorHubService.WR_SERVICE, workRequestId).toWire()).build();
    }

    @GET
    @Path("/workRequests")
    public Response listWorkRequests(@QueryParam("compartmentId") String compartmentId,
                                     @QueryParam("limit") Integer limit, @QueryParam("page") String page) {
        requireCompartment(compartmentId);
        return ConnectorHubRequests.collection(workRequests.list(ConnectorHubService.WR_SERVICE, compartmentId)
                .stream().sorted(Timestamps.byTime(StoredWorkRequest::getTimeAccepted).reversed())
                .map(StoredWorkRequest::toWire).toList(), limit, page);
    }

    /** Always empty: a change that floci-oci refuses is refused at once, so no work request fails. */
    @GET
    @Path("/workRequests/{workRequestId}/errors")
    public Response listWorkRequestErrors(@PathParam("workRequestId") String workRequestId,
                                          @QueryParam("limit") Integer limit, @QueryParam("page") String page) {
        workRequests.get(ConnectorHubService.WR_SERVICE, workRequestId);
        return ConnectorHubRequests.collection(List.of(), limit, page);
    }

    @GET
    @Path("/workRequests/{workRequestId}/logs")
    public Response listWorkRequestLogs(@PathParam("workRequestId") String workRequestId,
                                        @QueryParam("limit") Integer limit, @QueryParam("page") String page) {
        workRequests.get(ConnectorHubService.WR_SERVICE, workRequestId);
        return ConnectorHubRequests.collection(List.of(), limit, page);
    }

    private void requireCompartment(String compartmentId) {
        if (compartmentId == null) {
            throw OciException.missingParameter("Missing required parameter: compartmentId");
        }
        compartments.requireInQuery(compartmentId);
    }

    private static Response accepted(String workRequestId) {
        return Response.accepted().header("opc-work-request-id", workRequestId).build();
    }
}
