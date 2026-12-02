package io.floci.oci.services.apigateway;

import io.floci.oci.core.common.MediaTypes;
import io.floci.oci.core.common.OciException;
import io.floci.oci.services.apigateway.model.StoredDeployment;
import io.floci.oci.services.apigateway.model.StoredGateway;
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

import java.util.Map;

/**
 * Gateways and deployments of API Gateway, API version {@code 20190501} (oci-go-sdk/apigateway
 * GatewayClient and DeploymentClient). Create answers with the resource, its {@code etag} and
 * {@code opc-work-request-id}; Update, Delete and ChangeCompartment answer 202 with only the
 * work request; AddLock and RemoveLock answer with the resource and its {@code etag}. Lists are
 * {@code {"items": [...]}} collections paged with {@code opc-next-page}.
 */
@Path(ApiGatewayService.API_PREFIX)
@ApplicationScoped
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class ApiGatewayController {

    private final ApiGatewayService service;
    private final CompartmentValidator compartments;

    @Inject
    public ApiGatewayController(ApiGatewayService service, CompartmentValidator compartments) {
        this.service = service;
        this.compartments = compartments;
    }

    // ── Gateways ───────────────────────────────────────────────────────────────

    @POST
    @Path("/gateways")
    public Response createGateway(Map<String, Object> body) {
        Map<String, Object> details = ApiGatewayRequests.body(body);
        String compartmentId = ApiGatewayRequests.requireString(details, "compartmentId");
        try (CompartmentValidator.Use ignored = compartments.useInBody(compartmentId)) {
            ApiGatewayService.Result<StoredGateway> created = service.createGateway(details);
            return Response.ok(ApiGatewayWire.gateway(created.resource(), false))
                    .header("etag", created.resource().getEtag())
                    .header(ApiGatewayRequests.WORK_REQUEST_ID, created.workRequestId())
                    .build();
        }
    }

    @GET
    @Path("/gateways/{gatewayId}")
    public Response getGateway(@PathParam("gatewayId") String gatewayId) {
        return gatewayResponse(service.getGateway(gatewayId));
    }

    @GET
    @Path("/gateways")
    public Response listGateways(@QueryParam("compartmentId") String compartmentId,
                                 @QueryParam("certificateId") String certificateId,
                                 @QueryParam("displayName") String displayName,
                                 @QueryParam("lifecycleState") String lifecycleState,
                                 @QueryParam("limit") Integer limit,
                                 @QueryParam("page") String page,
                                 @QueryParam("sortOrder") String sortOrder,
                                 @QueryParam("sortBy") String sortBy) {
        ApiGatewayService.ListFilter filter = filter(compartmentId, displayName, lifecycleState, certificateId,
                null, sortBy, sortOrder);
        return ApiGatewayRequests.collection(service.listGateways(compartmentId, filter).stream()
                .map(gateway -> ApiGatewayWire.gateway(gateway, true)).toList(), limit, page);
    }

    @PUT
    @Path("/gateways/{gatewayId}")
    public Response updateGateway(@PathParam("gatewayId") String gatewayId,
                                  @HeaderParam("if-match") String ifMatch,
                                  @QueryParam("isLockOverride") Boolean isLockOverride,
                                  Map<String, Object> body) {
        return accepted(service.updateGateway(gatewayId, ApiGatewayRequests.body(body), ifMatch, isLockOverride));
    }

    @DELETE
    @Path("/gateways/{gatewayId}")
    public Response deleteGateway(@PathParam("gatewayId") String gatewayId,
                                  @HeaderParam("if-match") String ifMatch,
                                  @QueryParam("isLockOverride") Boolean isLockOverride) {
        return accepted(service.deleteGateway(gatewayId, ifMatch, isLockOverride));
    }

    @POST
    @Path("/gateways/{gatewayId}/actions/changeCompartment")
    public Response changeGatewayCompartment(@PathParam("gatewayId") String gatewayId,
                                             @HeaderParam("if-match") String ifMatch,
                                             @QueryParam("isLockOverride") Boolean isLockOverride,
                                             Map<String, Object> body) {
        String compartmentId = ApiGatewayRequests.requireString(ApiGatewayRequests.body(body), "compartmentId");
        try (CompartmentValidator.Use ignored = compartments.useInBody(compartmentId)) {
            return accepted(service.changeGatewayCompartment(gatewayId, compartmentId, ifMatch, isLockOverride));
        }
    }

    @POST
    @Path("/gateways/{gatewayId}/actions/addLock")
    public Response addGatewayLock(@PathParam("gatewayId") String gatewayId,
                                   @HeaderParam("if-match") String ifMatch,
                                   Map<String, Object> body) {
        return gatewayResponse(service.addGatewayLock(gatewayId, ApiGatewayRequests.body(body), ifMatch));
    }

    @POST
    @Path("/gateways/{gatewayId}/actions/removeLock")
    public Response removeGatewayLock(@PathParam("gatewayId") String gatewayId,
                                      @HeaderParam("if-match") String ifMatch,
                                      Map<String, Object> body) {
        return gatewayResponse(service.removeGatewayLock(gatewayId, ApiGatewayRequests.body(body), ifMatch));
    }

    // ── Deployments ────────────────────────────────────────────────────────────

    @POST
    @Path("/deployments")
    public Response createDeployment(Map<String, Object> body) {
        Map<String, Object> details = ApiGatewayRequests.body(body);
        String compartmentId = ApiGatewayRequests.requireString(details, "compartmentId");
        try (CompartmentValidator.Use ignored = compartments.useInBody(compartmentId)) {
            ApiGatewayService.Result<StoredDeployment> created = service.createDeployment(details);
            return Response.ok(ApiGatewayWire.deployment(created.resource(), false))
                    .header("etag", created.resource().getEtag())
                    .header(ApiGatewayRequests.WORK_REQUEST_ID, created.workRequestId())
                    .build();
        }
    }

    @GET
    @Path("/deployments/{deploymentId}")
    public Response getDeployment(@PathParam("deploymentId") String deploymentId) {
        return deploymentResponse(service.getDeployment(deploymentId));
    }

    @GET
    @Path("/deployments")
    public Response listDeployments(@QueryParam("compartmentId") String compartmentId,
                                    @QueryParam("gatewayId") String gatewayId,
                                    @QueryParam("displayName") String displayName,
                                    @QueryParam("lifecycleState") String lifecycleState,
                                    @QueryParam("limit") Integer limit,
                                    @QueryParam("page") String page,
                                    @QueryParam("sortOrder") String sortOrder,
                                    @QueryParam("sortBy") String sortBy) {
        ApiGatewayService.ListFilter filter = filter(compartmentId, displayName, lifecycleState, null, gatewayId,
                sortBy, sortOrder);
        return ApiGatewayRequests.collection(service.listDeployments(compartmentId, filter).stream()
                .map(deployment -> ApiGatewayWire.deployment(deployment, true)).toList(), limit, page);
    }

    @PUT
    @Path("/deployments/{deploymentId}")
    public Response updateDeployment(@PathParam("deploymentId") String deploymentId,
                                     @HeaderParam("if-match") String ifMatch,
                                     @QueryParam("isLockOverride") Boolean isLockOverride,
                                     Map<String, Object> body) {
        return accepted(service.updateDeployment(deploymentId, ApiGatewayRequests.body(body), ifMatch,
                isLockOverride));
    }

    @DELETE
    @Path("/deployments/{deploymentId}")
    public Response deleteDeployment(@PathParam("deploymentId") String deploymentId,
                                     @HeaderParam("if-match") String ifMatch,
                                     @QueryParam("isLockOverride") Boolean isLockOverride) {
        return accepted(service.deleteDeployment(deploymentId, ifMatch, isLockOverride));
    }

    @POST
    @Path("/deployments/{deploymentId}/actions/changeCompartment")
    public Response changeDeploymentCompartment(@PathParam("deploymentId") String deploymentId,
                                                @HeaderParam("if-match") String ifMatch,
                                                @QueryParam("isLockOverride") Boolean isLockOverride,
                                                Map<String, Object> body) {
        String compartmentId = ApiGatewayRequests.requireString(ApiGatewayRequests.body(body), "compartmentId");
        try (CompartmentValidator.Use ignored = compartments.useInBody(compartmentId)) {
            return accepted(service.changeDeploymentCompartment(deploymentId, compartmentId, ifMatch,
                    isLockOverride));
        }
    }

    @POST
    @Path("/deployments/{deploymentId}/actions/addLock")
    public Response addDeploymentLock(@PathParam("deploymentId") String deploymentId,
                                      @HeaderParam("if-match") String ifMatch,
                                      Map<String, Object> body) {
        return deploymentResponse(service.addDeploymentLock(deploymentId, ApiGatewayRequests.body(body), ifMatch));
    }

    @POST
    @Path("/deployments/{deploymentId}/actions/removeLock")
    public Response removeDeploymentLock(@PathParam("deploymentId") String deploymentId,
                                         @HeaderParam("if-match") String ifMatch,
                                         Map<String, Object> body) {
        return deploymentResponse(service.removeDeploymentLock(deploymentId, ApiGatewayRequests.body(body),
                ifMatch));
    }

    private ApiGatewayService.ListFilter filter(String compartmentId, String displayName, String lifecycleState,
                                                String certificateId, String gatewayId, String sortBy,
                                                String sortOrder) {
        if (compartmentId == null || compartmentId.isBlank()) {
            throw OciException.missingParameter("Missing required parameter: compartmentId");
        }
        compartments.requireInQuery(compartmentId);
        ApiGatewayRequests.requireEnum(lifecycleState, ApiGatewayService.LIFECYCLE_STATES, "lifecycleState");
        ApiGatewayRequests.requireEnum(sortBy, ApiGatewayRequests.SORT_FIELDS, "sortBy");
        ApiGatewayRequests.requireEnum(sortOrder, ApiGatewayRequests.SORT_ORDERS, "sortOrder");
        return new ApiGatewayService.ListFilter(displayName, lifecycleState, certificateId, gatewayId, sortBy,
                sortOrder);
    }

    private static Response gatewayResponse(StoredGateway gateway) {
        return Response.ok(ApiGatewayWire.gateway(gateway, false)).header("etag", gateway.getEtag()).build();
    }

    private static Response deploymentResponse(StoredDeployment deployment) {
        return Response.ok(ApiGatewayWire.deployment(deployment, false)).header("etag", deployment.getEtag()).build();
    }

    private static Response accepted(String workRequestId) {
        return Response.accepted().header(ApiGatewayRequests.WORK_REQUEST_ID, workRequestId).build();
    }
}
