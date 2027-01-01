package io.floci.oci.services.loadbalancer;

import io.floci.oci.core.common.MediaTypes;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.common.OciPage;
import io.floci.oci.services.identity.CompartmentValidator;
import io.floci.oci.services.loadbalancer.model.StoredBackend;
import io.floci.oci.services.loadbalancer.model.StoredBackendSet;
import io.floci.oci.services.loadbalancer.model.StoredCertificate;
import io.floci.oci.services.loadbalancer.model.StoredLoadBalancer;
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
 * Load Balancer, API version {@code 20170115} (oci-go-sdk/loadbalancer LoadBalancerClient). Every
 * mutation, Create included, returns no body, only {@code opc-work-request-id}; every list is a
 * bare JSON array. There is no GetListener: listeners are read from {@code LoadBalancer.listeners}.
 */
@Path(LoadBalancerService.API_PREFIX)
@ApplicationScoped
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class LoadBalancerController {

    private static final String WORK_REQUEST_ID = "opc-work-request-id";
    private static final String NOT_EMULATED = "hostnames|sslCipherSuites";

    private final LoadBalancerService service;
    private final CompartmentValidator compartments;

    @Inject
    public LoadBalancerController(LoadBalancerService service, CompartmentValidator compartments) {
        this.service = service;
        this.compartments = compartments;
    }

    // ── Load balancers ─────────────────────────────────────────────────────────

    @POST
    @Path("/loadBalancers")
    public Response createLoadBalancer(Map<String, Object> body) {
        Map<String, Object> details = body(body);
        try (CompartmentValidator.Use ignored = compartments.useInBody(LoadBalancerService.string(details,
                "compartmentId"))) {
            return accepted(service.createLoadBalancer(details));
        }
    }

    @GET
    @Path("/loadBalancers")
    public Response listLoadBalancers(@QueryParam("compartmentId") String compartmentId,
                                      @QueryParam("displayName") String displayName,
                                      @QueryParam("lifecycleState") String lifecycleState,
                                      @QueryParam("sortBy") String sortBy,
                                      @QueryParam("sortOrder") String sortOrder,
                                      @QueryParam("detail") String detail,
                                      @QueryParam("limit") Integer limit,
                                      @QueryParam("page") String page) {
        requireCompartment(compartmentId);
        return list(service.listLoadBalancers(compartmentId, displayName, lifecycleState, sortBy, sortOrder)
                .stream().map(StoredLoadBalancer::toWire).toList(), limit, page);
    }

    @GET
    @Path("/loadBalancers/{loadBalancerId}")
    public Response getLoadBalancer(@PathParam("loadBalancerId") String loadBalancerId) {
        return versioned(service.withEtag(loadBalancerId, () -> service.getLoadBalancer(loadBalancerId).toWire()));
    }

    @PUT
    @Path("/loadBalancers/{loadBalancerId}")
    public Response updateLoadBalancer(@PathParam("loadBalancerId") String loadBalancerId,
                                       @HeaderParam("if-match") String ifMatch, Map<String, Object> body) {
        return accepted(service.updateLoadBalancer(loadBalancerId, body(body), ifMatch));
    }

    @DELETE
    @Path("/loadBalancers/{loadBalancerId}")
    public Response deleteLoadBalancer(@PathParam("loadBalancerId") String loadBalancerId,
                                       @HeaderParam("if-match") String ifMatch) {
        return accepted(service.deleteLoadBalancer(loadBalancerId, ifMatch));
    }

    @POST
    @Path("/loadBalancers/{loadBalancerId}/changeCompartment")
    public Response changeCompartment(@PathParam("loadBalancerId") String loadBalancerId,
                                      @HeaderParam("if-match") String ifMatch, Map<String, Object> body) {
        Map<String, Object> details = body(body);
        try (CompartmentValidator.Use ignored = compartments.useInBody(LoadBalancerService.requireString(details,
                "compartmentId"))) {
            return accepted(service.changeCompartment(loadBalancerId, details, ifMatch));
        }
    }

    @PUT
    @Path("/loadBalancers/{loadBalancerId}/updateShape")
    public Response updateShape(@PathParam("loadBalancerId") String loadBalancerId,
                                @HeaderParam("if-match") String ifMatch, Map<String, Object> body) {
        return accepted(service.updateShape(loadBalancerId, body(body), ifMatch));
    }

    @PUT
    @Path("/loadBalancers/{loadBalancerId}/networkSecurityGroups")
    public Response updateNetworkSecurityGroups(@PathParam("loadBalancerId") String loadBalancerId,
                                                @HeaderParam("if-match") String ifMatch, Map<String, Object> body) {
        return accepted(service.updateNetworkSecurityGroups(loadBalancerId, body(body), ifMatch));
    }

    // ── Backend sets and health checkers ───────────────────────────────────────

    @GET
    @Path("/loadBalancers/{loadBalancerId}/backendSets")
    public Response listBackendSets(@PathParam("loadBalancerId") String loadBalancerId) {
        return versioned(service.withEtag(loadBalancerId, () -> service.listBackendSets(loadBalancerId).stream()
                .map(StoredBackendSet::toWire).toList()));
    }

    @POST
    @Path("/loadBalancers/{loadBalancerId}/backendSets")
    public Response createBackendSet(@PathParam("loadBalancerId") String loadBalancerId,
                                     @HeaderParam("if-match") String ifMatch, Map<String, Object> body) {
        return accepted(service.createBackendSet(loadBalancerId, body(body), ifMatch));
    }

    @GET
    @Path("/loadBalancers/{loadBalancerId}/backendSets/{backendSetName}")
    public Response getBackendSet(@PathParam("loadBalancerId") String loadBalancerId,
                                  @PathParam("backendSetName") String backendSetName) {
        return versioned(service.withEtag(loadBalancerId,
                () -> service.getBackendSet(loadBalancerId, backendSetName).toWire()));
    }

    @PUT
    @Path("/loadBalancers/{loadBalancerId}/backendSets/{backendSetName}")
    public Response updateBackendSet(@PathParam("loadBalancerId") String loadBalancerId,
                                     @PathParam("backendSetName") String backendSetName,
                                     @HeaderParam("if-match") String ifMatch, Map<String, Object> body) {
        return accepted(service.updateBackendSet(loadBalancerId, backendSetName, body(body), ifMatch));
    }

    @DELETE
    @Path("/loadBalancers/{loadBalancerId}/backendSets/{backendSetName}")
    public Response deleteBackendSet(@PathParam("loadBalancerId") String loadBalancerId,
                                     @PathParam("backendSetName") String backendSetName,
                                     @HeaderParam("if-match") String ifMatch) {
        return accepted(service.deleteBackendSet(loadBalancerId, backendSetName, ifMatch));
    }

    @GET
    @Path("/loadBalancers/{loadBalancerId}/backendSets/{backendSetName}/healthChecker")
    public Response getHealthChecker(@PathParam("loadBalancerId") String loadBalancerId,
                                     @PathParam("backendSetName") String backendSetName) {
        return versioned(service.withEtag(loadBalancerId,
                () -> service.getHealthChecker(loadBalancerId, backendSetName)));
    }

    @PUT
    @Path("/loadBalancers/{loadBalancerId}/backendSets/{backendSetName}/healthChecker")
    public Response updateHealthChecker(@PathParam("loadBalancerId") String loadBalancerId,
                                        @PathParam("backendSetName") String backendSetName,
                                        @HeaderParam("if-match") String ifMatch, Map<String, Object> body) {
        return accepted(service.updateHealthChecker(loadBalancerId, backendSetName, body(body), ifMatch));
    }

    // ── Backends ───────────────────────────────────────────────────────────────

    @GET
    @Path("/loadBalancers/{loadBalancerId}/backendSets/{backendSetName}/backends")
    public Response listBackends(@PathParam("loadBalancerId") String loadBalancerId,
                                 @PathParam("backendSetName") String backendSetName) {
        return versioned(service.withEtag(loadBalancerId, () -> service.listBackends(loadBalancerId, backendSetName)
                .stream().map(StoredBackend::toWire).toList()));
    }

    @POST
    @Path("/loadBalancers/{loadBalancerId}/backendSets/{backendSetName}/backends")
    public Response createBackend(@PathParam("loadBalancerId") String loadBalancerId,
                                  @PathParam("backendSetName") String backendSetName,
                                  @HeaderParam("if-match") String ifMatch, Map<String, Object> body) {
        return accepted(service.createBackend(loadBalancerId, backendSetName, body(body), ifMatch));
    }

    @GET
    @Path("/loadBalancers/{loadBalancerId}/backendSets/{backendSetName}/backends/{backendName}")
    public Response getBackend(@PathParam("loadBalancerId") String loadBalancerId,
                               @PathParam("backendSetName") String backendSetName,
                               @PathParam("backendName") String backendName) {
        return versioned(service.withEtag(loadBalancerId,
                () -> service.getBackend(loadBalancerId, backendSetName, backendName).toWire()));
    }

    @PUT
    @Path("/loadBalancers/{loadBalancerId}/backendSets/{backendSetName}/backends/{backendName}")
    public Response updateBackend(@PathParam("loadBalancerId") String loadBalancerId,
                                  @PathParam("backendSetName") String backendSetName,
                                  @PathParam("backendName") String backendName,
                                  @HeaderParam("if-match") String ifMatch, Map<String, Object> body) {
        return accepted(service.updateBackend(loadBalancerId, backendSetName, backendName, body(body), ifMatch));
    }

    @DELETE
    @Path("/loadBalancers/{loadBalancerId}/backendSets/{backendSetName}/backends/{backendName}")
    public Response deleteBackend(@PathParam("loadBalancerId") String loadBalancerId,
                                  @PathParam("backendSetName") String backendSetName,
                                  @PathParam("backendName") String backendName,
                                  @HeaderParam("if-match") String ifMatch) {
        return accepted(service.deleteBackend(loadBalancerId, backendSetName, backendName, ifMatch));
    }

    // ── Listeners ──────────────────────────────────────────────────────────────

    @POST
    @Path("/loadBalancers/{loadBalancerId}/listeners")
    public Response createListener(@PathParam("loadBalancerId") String loadBalancerId,
                                   @HeaderParam("if-match") String ifMatch, Map<String, Object> body) {
        return accepted(service.createListener(loadBalancerId, body(body), ifMatch));
    }

    @PUT
    @Path("/loadBalancers/{loadBalancerId}/listeners/{listenerName}")
    public Response updateListener(@PathParam("loadBalancerId") String loadBalancerId,
                                   @PathParam("listenerName") String listenerName,
                                   @HeaderParam("if-match") String ifMatch, Map<String, Object> body) {
        return accepted(service.updateListener(loadBalancerId, listenerName, body(body), ifMatch));
    }

    @DELETE
    @Path("/loadBalancers/{loadBalancerId}/listeners/{listenerName}")
    public Response deleteListener(@PathParam("loadBalancerId") String loadBalancerId,
                                   @PathParam("listenerName") String listenerName,
                                   @HeaderParam("if-match") String ifMatch) {
        return accepted(service.deleteListener(loadBalancerId, listenerName, ifMatch));
    }

    @GET
    @Path("/loadBalancers/{loadBalancerId}/listeners/{listenerName}/rules")
    public Response listListenerRules(@PathParam("loadBalancerId") String loadBalancerId,
                                      @PathParam("listenerName") String listenerName) {
        return Response.ok(service.listListenerRules(loadBalancerId, listenerName)).build();
    }

    @GET
    @Path("/loadBalancers/{loadBalancerId}/certificates")
    public Response listCertificates(@PathParam("loadBalancerId") String loadBalancerId) {
        return versioned(service.withEtag(loadBalancerId, () -> service.listCertificates(loadBalancerId).stream()
                .map(StoredCertificate::toWire).toList()));
    }

    @POST
    @Path("/loadBalancers/{loadBalancerId}/certificates")
    public Response createCertificate(@PathParam("loadBalancerId") String loadBalancerId,
                                      @HeaderParam("if-match") String ifMatch, Map<String, Object> body) {
        return accepted(service.createCertificate(loadBalancerId, body(body), ifMatch));
    }

    @DELETE
    @Path("/loadBalancers/{loadBalancerId}/certificates/{certificateName}")
    public Response deleteCertificate(@PathParam("loadBalancerId") String loadBalancerId,
                                      @PathParam("certificateName") String certificateName,
                                      @HeaderParam("if-match") String ifMatch) {
        return accepted(service.deleteCertificate(loadBalancerId, certificateName, ifMatch));
    }

    // ── Rule sets ──────────────────────────────────────────────────────────────

    @GET
    @Path("/loadBalancers/{loadBalancerId}/ruleSets")
    public Response listRuleSets(@PathParam("loadBalancerId") String loadBalancerId) {
        return versioned(service.withEtag(loadBalancerId, () -> service.listRuleSets(loadBalancerId)));
    }

    @POST
    @Path("/loadBalancers/{loadBalancerId}/ruleSets")
    public Response createRuleSet(@PathParam("loadBalancerId") String loadBalancerId,
                                  @HeaderParam("if-match") String ifMatch, Map<String, Object> body) {
        return accepted(service.createRuleSet(loadBalancerId, body(body), ifMatch));
    }

    @GET
    @Path("/loadBalancers/{loadBalancerId}/ruleSets/{ruleSetName}")
    public Response getRuleSet(@PathParam("loadBalancerId") String loadBalancerId,
                               @PathParam("ruleSetName") String ruleSetName) {
        return versioned(service.withEtag(loadBalancerId, () -> service.getRuleSet(loadBalancerId, ruleSetName)));
    }

    @PUT
    @Path("/loadBalancers/{loadBalancerId}/ruleSets/{ruleSetName}")
    public Response updateRuleSet(@PathParam("loadBalancerId") String loadBalancerId,
                                  @PathParam("ruleSetName") String ruleSetName,
                                  @HeaderParam("if-match") String ifMatch, Map<String, Object> body) {
        return accepted(service.updateRuleSet(loadBalancerId, ruleSetName, body(body), ifMatch));
    }

    @DELETE
    @Path("/loadBalancers/{loadBalancerId}/ruleSets/{ruleSetName}")
    public Response deleteRuleSet(@PathParam("loadBalancerId") String loadBalancerId,
                                  @PathParam("ruleSetName") String ruleSetName,
                                  @HeaderParam("if-match") String ifMatch) {
        return accepted(service.deleteRuleSet(loadBalancerId, ruleSetName, ifMatch));
    }

    @GET
    @Path("/loadBalancers/{loadBalancerId}/routingPolicies")
    public Response listRoutingPolicies(@PathParam("loadBalancerId") String loadBalancerId,
                                        @QueryParam("limit") Integer limit, @QueryParam("page") String page) {
        return versionedList(service.withEtag(loadBalancerId, () -> service.listRoutingPolicies(loadBalancerId)),
                limit, page);
    }

    @POST
    @Path("/loadBalancers/{loadBalancerId}/routingPolicies")
    public Response createRoutingPolicy(@PathParam("loadBalancerId") String loadBalancerId,
                                        @HeaderParam("if-match") String ifMatch, Map<String, Object> body) {
        return accepted(service.createRoutingPolicy(loadBalancerId, body(body), ifMatch));
    }

    @GET
    @Path("/loadBalancers/{loadBalancerId}/routingPolicies/{routingPolicyName}")
    public Response getRoutingPolicy(@PathParam("loadBalancerId") String loadBalancerId,
                                     @PathParam("routingPolicyName") String routingPolicyName) {
        return versioned(service.withEtag(loadBalancerId,
                () -> service.getRoutingPolicy(loadBalancerId, routingPolicyName)));
    }

    @PUT
    @Path("/loadBalancers/{loadBalancerId}/routingPolicies/{routingPolicyName}")
    public Response updateRoutingPolicy(@PathParam("loadBalancerId") String loadBalancerId,
                                        @PathParam("routingPolicyName") String routingPolicyName,
                                        @HeaderParam("if-match") String ifMatch, Map<String, Object> body) {
        return accepted(service.updateRoutingPolicy(loadBalancerId, routingPolicyName, body(body), ifMatch));
    }

    @DELETE
    @Path("/loadBalancers/{loadBalancerId}/routingPolicies/{routingPolicyName}")
    public Response deleteRoutingPolicy(@PathParam("loadBalancerId") String loadBalancerId,
                                        @PathParam("routingPolicyName") String routingPolicyName,
                                        @HeaderParam("if-match") String ifMatch) {
        return accepted(service.deleteRoutingPolicy(loadBalancerId, routingPolicyName, ifMatch));
    }

    @GET
    @Path("/loadBalancers/{loadBalancerId}/pathRouteSets")
    public Response listPathRouteSets(@PathParam("loadBalancerId") String loadBalancerId) {
        return versioned(service.withEtag(loadBalancerId, () -> service.listPathRouteSets(loadBalancerId)));
    }

    @POST
    @Path("/loadBalancers/{loadBalancerId}/pathRouteSets")
    public Response createPathRouteSet(@PathParam("loadBalancerId") String loadBalancerId,
                                       @HeaderParam("if-match") String ifMatch, Map<String, Object> body) {
        return accepted(service.createPathRouteSet(loadBalancerId, body(body), ifMatch));
    }

    @GET
    @Path("/loadBalancers/{loadBalancerId}/pathRouteSets/{pathRouteSetName}")
    public Response getPathRouteSet(@PathParam("loadBalancerId") String loadBalancerId,
                                    @PathParam("pathRouteSetName") String pathRouteSetName) {
        return versioned(service.withEtag(loadBalancerId,
                () -> service.getPathRouteSet(loadBalancerId, pathRouteSetName)));
    }

    @PUT
    @Path("/loadBalancers/{loadBalancerId}/pathRouteSets/{pathRouteSetName}")
    public Response updatePathRouteSet(@PathParam("loadBalancerId") String loadBalancerId,
                                       @PathParam("pathRouteSetName") String pathRouteSetName,
                                       @HeaderParam("if-match") String ifMatch, Map<String, Object> body) {
        return accepted(service.updatePathRouteSet(loadBalancerId, pathRouteSetName, body(body), ifMatch));
    }

    @DELETE
    @Path("/loadBalancers/{loadBalancerId}/pathRouteSets/{pathRouteSetName}")
    public Response deletePathRouteSet(@PathParam("loadBalancerId") String loadBalancerId,
                                       @PathParam("pathRouteSetName") String pathRouteSetName,
                                       @HeaderParam("if-match") String ifMatch) {
        return accepted(service.deletePathRouteSet(loadBalancerId, pathRouteSetName, ifMatch));
    }

    // ── Health ─────────────────────────────────────────────────────────────────

    @GET
    @Path("/loadBalancers/{loadBalancerId}/health")
    public Response getLoadBalancerHealth(@PathParam("loadBalancerId") String loadBalancerId) {
        return Response.ok(service.loadBalancerHealth(loadBalancerId)).build();
    }

    @GET
    @Path("/loadBalancers/{loadBalancerId}/backendSets/{backendSetName}/health")
    public Response getBackendSetHealth(@PathParam("loadBalancerId") String loadBalancerId,
                                        @PathParam("backendSetName") String backendSetName) {
        return Response.ok(service.backendSetHealth(loadBalancerId, backendSetName)).build();
    }

    @GET
    @Path("/loadBalancers/{loadBalancerId}/backendSets/{backendSetName}/backends/{backendName}/health")
    public Response getBackendHealth(@PathParam("loadBalancerId") String loadBalancerId,
                                     @PathParam("backendSetName") String backendSetName,
                                     @PathParam("backendName") String backendName) {
        return Response.ok(service.backendHealth(loadBalancerId, backendSetName, backendName)).build();
    }

    @GET
    @Path("/loadBalancerHealths")
    public Response listLoadBalancerHealths(@QueryParam("compartmentId") String compartmentId,
                                            @QueryParam("limit") Integer limit,
                                            @QueryParam("page") String page) {
        requireCompartment(compartmentId);
        return list(service.listLoadBalancerHealths(compartmentId), limit, page);
    }

    // ── Catalogs ───────────────────────────────────────────────────────────────

    @GET
    @Path("/loadBalancerShapes")
    public Response listShapes(@QueryParam("compartmentId") String compartmentId,
                               @QueryParam("limit") Integer limit, @QueryParam("page") String page) {
        requireCompartment(compartmentId);
        return list(names(LoadBalancerCatalog.SHAPES), limit, page);
    }

    @GET
    @Path("/loadBalancerPolicies")
    public Response listPolicies(@QueryParam("compartmentId") String compartmentId,
                                 @QueryParam("limit") Integer limit, @QueryParam("page") String page) {
        requireCompartment(compartmentId);
        return list(names(LoadBalancerCatalog.POLICIES), limit, page);
    }

    @GET
    @Path("/loadBalancerProtocols")
    public Response listProtocols(@QueryParam("compartmentId") String compartmentId,
                                  @QueryParam("limit") Integer limit, @QueryParam("page") String page) {
        requireCompartment(compartmentId);
        return list(names(LoadBalancerCatalog.PROTOCOLS), limit, page);
    }

    // ── Work requests ──────────────────────────────────────────────────────────

    @GET
    @Path("/loadBalancerWorkRequests/{workRequestId}")
    public Response getWorkRequest(@PathParam("workRequestId") String workRequestId) {
        return Response.ok(service.getWorkRequest(workRequestId)).build();
    }

    @GET
    @Path("/loadBalancers/{loadBalancerId}/workRequests")
    public Response listWorkRequests(@PathParam("loadBalancerId") String loadBalancerId,
                                     @QueryParam("limit") Integer limit, @QueryParam("page") String page) {
        return list(service.listWorkRequests(loadBalancerId), limit, page);
    }

    // ── Not emulated ───────────────────────────────────────────────────────────

    @GET
    @Path("/loadBalancers/{loadBalancerId}/{kind: " + NOT_EMULATED + "}{rest: (/.*)?}")
    public Response getNotEmulated(@PathParam("loadBalancerId") String loadBalancerId,
                                   @PathParam("kind") String kind) {
        throw notEmulated(loadBalancerId, kind);
    }

    @POST
    @Path("/loadBalancers/{loadBalancerId}/{kind: " + NOT_EMULATED + "}{rest: (/.*)?}")
    @Consumes(MediaType.WILDCARD)
    public Response postNotEmulated(@PathParam("loadBalancerId") String loadBalancerId,
                                    @PathParam("kind") String kind) {
        throw notEmulated(loadBalancerId, kind);
    }

    @PUT
    @Path("/loadBalancers/{loadBalancerId}/{kind: " + NOT_EMULATED + "}{rest: (/.*)?}")
    @Consumes(MediaType.WILDCARD)
    public Response putNotEmulated(@PathParam("loadBalancerId") String loadBalancerId,
                                   @PathParam("kind") String kind) {
        throw notEmulated(loadBalancerId, kind);
    }

    @DELETE
    @Path("/loadBalancers/{loadBalancerId}/{kind: " + NOT_EMULATED + "}{rest: (/.*)?}")
    public Response deleteNotEmulated(@PathParam("loadBalancerId") String loadBalancerId,
                                      @PathParam("kind") String kind) {
        throw notEmulated(loadBalancerId, kind);
    }

    /** An unknown load balancer is still a 404; a known one answers 501 for what floci-oci does not emulate. */
    private OciException notEmulated(String loadBalancerId, String kind) {
        service.requireLoadBalancer(loadBalancerId);
        return OciException.notImplemented("Load balancer " + kind + " are not emulated by floci-oci");
    }

    private static Response versioned(LoadBalancerService.Versioned<?> read) {
        return Response.ok(read.body()).header("etag", read.etag()).build();
    }

    private static Response versionedList(LoadBalancerService.Versioned<List<Map<String, Object>>> read,
                                          Integer limit, String page) {
        OciPage.Page<Map<String, Object>> result = OciPage.paginate(read.body(), limit, page);
        Response.ResponseBuilder builder = Response.ok(result.items()).header("etag", read.etag());
        if (result.hasNextPage()) {
            builder.header(OciPage.OPC_NEXT_PAGE, result.nextPage());
        }
        return builder.build();
    }

    private void requireCompartment(String compartmentId) {
        if (compartmentId == null || compartmentId.isBlank()) {
            throw OciException.missingParameter("Missing required parameter: compartmentId");
        }
        compartments.requireInQuery(compartmentId);
    }

    private static List<Map<String, Object>> names(List<String> names) {
        return names.stream().map(name -> Map.<String, Object>of("name", name)).toList();
    }

    private static Map<String, Object> body(Map<String, Object> body) {
        return body != null ? body : Map.of();
    }

    /** Mutations answer 204 with the work request to poll and no body (inferred status). */
    private static Response accepted(String workRequestId) {
        return Response.noContent().header(WORK_REQUEST_ID, workRequestId).build();
    }

    private static Response list(List<Map<String, Object>> items, Integer limit, String page) {
        OciPage.Page<Map<String, Object>> result = OciPage.paginate(items, limit, page);
        Response.ResponseBuilder builder = Response.ok(result.items());
        if (result.hasNextPage()) {
            builder.header(OciPage.OPC_NEXT_PAGE, result.nextPage());
        }
        return builder.build();
    }
}
