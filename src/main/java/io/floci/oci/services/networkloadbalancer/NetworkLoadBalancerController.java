package io.floci.oci.services.networkloadbalancer;

import io.floci.oci.core.common.MediaTypes;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.common.OciPage;
import io.floci.oci.core.workrequest.StoredWorkRequest;
import io.floci.oci.services.identity.CompartmentValidator;
import io.floci.oci.services.networkloadbalancer.model.StoredNetworkLoadBalancer;
import io.floci.oci.services.networkloadbalancer.model.StoredNlbBackend;
import io.floci.oci.services.networkloadbalancer.model.StoredNlbBackendSet;
import io.floci.oci.services.networkloadbalancer.model.StoredNlbListener;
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

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Network Load Balancer, API version {@code 20200501} (oci-go-sdk/networkloadbalancer
 * NetworkLoadBalancerClient). A create of a network load balancer answers with it; every other mutation answers
 * with no body, only {@code opc-work-request-id}. Every list is {@code {"items": [...]}}.
 */
@Path(NetworkLoadBalancerService.API_PREFIX)
@ApplicationScoped
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class NetworkLoadBalancerController {

    private static final String WORK_REQUEST_ID = "opc-work-request-id";
    private static final String NLB = "/networkLoadBalancers/{id}";
    private static final String BACKEND_SETS = NLB + "/backendSets";
    private static final String BACKEND_SET = BACKEND_SETS + "/{backendSetName}";
    private static final String BACKENDS = BACKEND_SET + "/backends";
    private static final String BACKEND = BACKENDS + "/{backendName}";
    private static final String LISTENERS = NLB + "/listeners";
    private static final String LISTENER = LISTENERS + "/{listenerName}";

    private final NetworkLoadBalancerService service;
    private final CompartmentValidator compartments;

    @Inject
    public NetworkLoadBalancerController(NetworkLoadBalancerService service, CompartmentValidator compartments) {
        this.service = service;
        this.compartments = compartments;
    }

    @POST
    @Path("/networkLoadBalancers")
    public Response create(Map<String, Object> body) {
        Map<String, Object> details = body(body);
        try (CompartmentValidator.Use ignored = compartments.useInBody(
                NetworkLoadBalancerRequests.string(details, "compartmentId"))) {
            NetworkLoadBalancerService.Changed created = service.create(details);
            return Response.status(Response.Status.CREATED)
                    .entity(created.networkLoadBalancer().toWire())
                    .header("etag", created.networkLoadBalancer().getEtag())
                    .header(WORK_REQUEST_ID, created.workRequestId())
                    .build();
        }
    }

    @GET
    @Path("/networkLoadBalancers")
    public Response list(@QueryParam("compartmentId") String compartmentId,
                         @QueryParam("lifecycleState") String lifecycleState,
                         @QueryParam("displayName") String displayName, @QueryParam("limit") Integer limit,
                         @QueryParam("page") String page, @QueryParam("sortOrder") String sortOrder,
                         @QueryParam("sortBy") String sortBy) {
        requireCompartment(compartmentId);
        requireSort(sortBy, sortOrder);
        return items(service.list(compartmentId, lifecycleState, displayName, sortBy, sortOrder).stream()
                .map(StoredNetworkLoadBalancer::toWire).toList(), limit, page);
    }

    @GET
    @Path(NLB)
    public Response get(@PathParam("id") String id) {
        StoredNetworkLoadBalancer nlb = service.get(id);
        return versioned(nlb.toWire(), nlb);
    }

    @PUT
    @Path(NLB)
    public Response update(@PathParam("id") String id, @HeaderParam("if-match") String ifMatch,
                           Map<String, Object> body) {
        return accepted(service.update(id, body(body), ifMatch));
    }

    @DELETE
    @Path(NLB)
    public Response delete(@PathParam("id") String id, @HeaderParam("if-match") String ifMatch) {
        return accepted(service.delete(id, ifMatch));
    }

    @POST
    @Path(NLB + "/actions/changeCompartment")
    public Response changeCompartment(@PathParam("id") String id, @HeaderParam("if-match") String ifMatch,
                                      Map<String, Object> body) {
        String compartmentId = NetworkLoadBalancerRequests.requireString(body(body), "compartmentId");
        try (CompartmentValidator.Use ignored = compartments.useInBody(compartmentId)) {
            return accepted(service.changeCompartment(id, compartmentId, ifMatch));
        }
    }

    @PUT
    @Path(NLB + "/networkSecurityGroups")
    public Response updateNetworkSecurityGroups(@PathParam("id") String id, @HeaderParam("if-match") String ifMatch,
                                                Map<String, Object> body) {
        return accepted(service.updateNetworkSecurityGroups(id, body(body), ifMatch));
    }

    @POST
    @Path(BACKEND_SETS)
    public Response createBackendSet(@PathParam("id") String id, @HeaderParam("if-match") String ifMatch,
                                     Map<String, Object> body) {
        return accepted(service.createBackendSet(id, body(body), ifMatch));
    }

    @GET
    @Path(BACKEND_SETS)
    public Response listBackendSets(@PathParam("id") String id, @QueryParam("limit") Integer limit,
                                    @QueryParam("page") String page, @QueryParam("sortOrder") String sortOrder,
                                    @QueryParam("sortBy") String sortBy) {
        return items(sorted(service.active(id).getBackendSets(), StoredNlbBackendSet::toWire, sortBy, sortOrder),
                limit, page);
    }

    @GET
    @Path(BACKEND_SET)
    public Response getBackendSet(@PathParam("id") String id, @PathParam("backendSetName") String backendSetName) {
        StoredNetworkLoadBalancer nlb = service.active(id);
        return versioned(NetworkLoadBalancerService.backendSet(nlb, backendSetName).toWire(), nlb);
    }

    @PUT
    @Path(BACKEND_SET)
    public Response updateBackendSet(@PathParam("id") String id, @PathParam("backendSetName") String backendSetName,
                                     @HeaderParam("if-match") String ifMatch, Map<String, Object> body) {
        return accepted(service.updateBackendSet(id, backendSetName, body(body), ifMatch));
    }

    @DELETE
    @Path(BACKEND_SET)
    public Response deleteBackendSet(@PathParam("id") String id, @PathParam("backendSetName") String backendSetName,
                                     @HeaderParam("if-match") String ifMatch) {
        return accepted(service.deleteBackendSet(id, backendSetName, ifMatch));
    }

    @GET
    @Path(BACKEND_SET + "/healthChecker")
    public Response getHealthChecker(@PathParam("id") String id, @PathParam("backendSetName") String backendSetName) {
        StoredNetworkLoadBalancer nlb = service.active(id);
        return versioned(NetworkLoadBalancerService.backendSet(nlb, backendSetName).healthChecker().toWire(), nlb);
    }

    @PUT
    @Path(BACKEND_SET + "/healthChecker")
    public Response updateHealthChecker(@PathParam("id") String id, @PathParam("backendSetName") String backendSetName,
                                        @HeaderParam("if-match") String ifMatch, Map<String, Object> body) {
        return accepted(service.updateHealthChecker(id, backendSetName, body(body), ifMatch));
    }

    @POST
    @Path(BACKENDS)
    public Response createBackend(@PathParam("id") String id, @PathParam("backendSetName") String backendSetName,
                                  @HeaderParam("if-match") String ifMatch, Map<String, Object> body) {
        return accepted(service.createBackend(id, backendSetName, body(body), ifMatch));
    }

    @GET
    @Path(BACKENDS)
    public Response listBackends(@PathParam("id") String id, @PathParam("backendSetName") String backendSetName,
                                 @QueryParam("limit") Integer limit, @QueryParam("page") String page,
                                 @QueryParam("sortOrder") String sortOrder, @QueryParam("sortBy") String sortBy) {
        return items(sorted(service.backendSet(id, backendSetName).backends(), StoredNlbBackend::toWire, sortBy,
                sortOrder), limit, page);
    }

    @GET
    @Path(BACKEND)
    public Response getBackend(@PathParam("id") String id, @PathParam("backendSetName") String backendSetName,
                               @PathParam("backendName") String backendName) {
        StoredNetworkLoadBalancer nlb = service.active(id);
        return versioned(NetworkLoadBalancerService.backend(
                NetworkLoadBalancerService.backendSet(nlb, backendSetName), backendName).toWire(), nlb);
    }

    @PUT
    @Path(BACKEND)
    public Response updateBackend(@PathParam("id") String id, @PathParam("backendSetName") String backendSetName,
                                  @PathParam("backendName") String backendName,
                                  @HeaderParam("if-match") String ifMatch, Map<String, Object> body) {
        return accepted(service.updateBackend(id, backendSetName, backendName, body(body), ifMatch));
    }

    @DELETE
    @Path(BACKEND)
    public Response deleteBackend(@PathParam("id") String id, @PathParam("backendSetName") String backendSetName,
                                  @PathParam("backendName") String backendName,
                                  @HeaderParam("if-match") String ifMatch) {
        return accepted(service.deleteBackend(id, backendSetName, backendName, ifMatch));
    }

    @POST
    @Path(LISTENERS)
    public Response createListener(@PathParam("id") String id, @HeaderParam("if-match") String ifMatch,
                                   Map<String, Object> body) {
        return acceptedWithEtag(service.createListener(id, body(body), ifMatch));
    }

    @GET
    @Path(LISTENERS)
    public Response listListeners(@PathParam("id") String id, @QueryParam("limit") Integer limit,
                                  @QueryParam("page") String page, @QueryParam("sortOrder") String sortOrder,
                                  @QueryParam("sortBy") String sortBy) {
        return items(sorted(service.active(id).getListeners(), StoredNlbListener::toWire, sortBy, sortOrder), limit,
                page);
    }

    @GET
    @Path(LISTENER)
    public Response getListener(@PathParam("id") String id, @PathParam("listenerName") String listenerName) {
        StoredNetworkLoadBalancer nlb = service.active(id);
        return versioned(NetworkLoadBalancerService.listener(nlb, listenerName).toWire(), nlb);
    }

    @PUT
    @Path(LISTENER)
    public Response updateListener(@PathParam("id") String id, @PathParam("listenerName") String listenerName,
                                   @HeaderParam("if-match") String ifMatch, Map<String, Object> body) {
        return accepted(service.updateListener(id, listenerName, body(body), ifMatch));
    }

    @DELETE
    @Path(LISTENER)
    public Response deleteListener(@PathParam("id") String id, @PathParam("listenerName") String listenerName,
                                   @HeaderParam("if-match") String ifMatch) {
        return acceptedWithEtag(service.deleteListener(id, listenerName, ifMatch));
    }

    @GET
    @Path("/networkLoadBalancers/health")
    public Response listHealths(@QueryParam("compartmentId") String compartmentId,
                                @QueryParam("limit") Integer limit, @QueryParam("page") String page,
                                @QueryParam("sortOrder") String sortOrder, @QueryParam("sortBy") String sortBy) {
        requireCompartment(compartmentId);
        requireSort(sortBy, sortOrder);
        return items(service.healths(compartmentId, sortBy, sortOrder), limit, page);
    }

    @GET
    @Path(NLB + "/health")
    public Response getHealth(@PathParam("id") String id) {
        return Response.ok(service.health(id)).build();
    }

    @GET
    @Path(BACKEND_SET + "/health")
    public Response getBackendSetHealth(@PathParam("id") String id,
                                        @PathParam("backendSetName") String backendSetName) {
        return versioned(service.backendSetHealth(id, backendSetName), service.active(id));
    }

    @GET
    @Path(BACKEND + "/health")
    public Response getBackendHealth(@PathParam("id") String id, @PathParam("backendSetName") String backendSetName,
                                     @PathParam("backendName") String backendName) {
        return Response.ok(service.backendHealth(id, backendSetName, backendName)).build();
    }

    @GET
    @Path(BACKEND + "/operationalStatus")
    public Response getBackendOperationalStatus(@PathParam("id") String id,
                                                @PathParam("backendSetName") String backendSetName,
                                                @PathParam("backendName") String backendName) {
        return Response.ok(service.operationalStatus(id, backendSetName, backendName)).build();
    }

    @GET
    @Path("/networkLoadBalancersPolicies")
    public Response listPolicies(@QueryParam("limit") Integer limit, @QueryParam("page") String page) {
        return items(NetworkLoadBalancerRequests.POLICIES, limit, page);
    }

    @GET
    @Path("/networkLoadBalancersProtocols")
    public Response listProtocols(@QueryParam("limit") Integer limit, @QueryParam("page") String page) {
        return items(NetworkLoadBalancerRequests.LISTENER_PROTOCOLS, limit, page);
    }

    @GET
    @Path("/workRequests")
    public Response listWorkRequests(@QueryParam("compartmentId") String compartmentId,
                                     @QueryParam("limit") Integer limit, @QueryParam("page") String page) {
        requireCompartment(compartmentId);
        return items(service.listWorkRequests(compartmentId).stream().map(StoredWorkRequest::toWire).toList(), limit,
                page);
    }

    @GET
    @Path("/workRequests/{workRequestId}")
    public Response getWorkRequest(@PathParam("workRequestId") String workRequestId) {
        return Response.ok(service.workRequest(workRequestId).toWire()).build();
    }

    /** No Network Load Balancer work request fails: what cannot be done is refused with the request. */
    @GET
    @Path("/workRequests/{workRequestId}/errors")
    public Response listWorkRequestErrors(@PathParam("workRequestId") String workRequestId) {
        service.workRequest(workRequestId);
        return items(List.of(), null, null);
    }

    @GET
    @Path("/workRequests/{workRequestId}/logs")
    public Response listWorkRequestLogs(@PathParam("workRequestId") String workRequestId) {
        service.workRequest(workRequestId);
        return items(List.of(), null, null);
    }

    private void requireCompartment(String compartmentId) {
        if (compartmentId == null || compartmentId.isBlank()) {
            throw OciException.missingParameter("Missing required parameter: compartmentId");
        }
        compartments.requireInQuery(compartmentId);
    }

    private static void requireSort(String sortBy, String sortOrder) {
        NetworkLoadBalancerRequests.requireChoice(sortBy, List.of("timeCreated", "displayName"), "sortBy");
        NetworkLoadBalancerRequests.requireChoice(sortOrder, List.of("ASC", "DESC"), "sortOrder");
    }

    /** Parts of a network load balancer have no creation time of their own: they are kept in that order. */
    private static <T> List<Map<String, Object>> sorted(Map<String, T> parts, Function<T, Map<String, Object>> wire,
                                                        String sortBy, String sortOrder) {
        requireSort(sortBy, sortOrder);
        List<Map<String, Object>> items = new ArrayList<>(parts.values().stream().map(wire).toList());
        if ("displayName".equals(sortBy)) {
            items.sort(Comparator.comparing(item -> item.get("name").toString()));
        }
        return "DESC".equals(sortOrder) ? items.reversed() : items;
    }

    private static Map<String, Object> body(Map<String, Object> body) {
        return body != null ? body : Map.of();
    }

    private static Response versioned(Map<String, Object> body, StoredNetworkLoadBalancer nlb) {
        return Response.ok(body).header("etag", nlb.getEtag()).build();
    }

    private static Response accepted(String workRequestId) {
        return Response.accepted().header(WORK_REQUEST_ID, workRequestId).build();
    }

    /** Of the mutations without a body only these two name an {@code etag} in the SDKs. */
    private static Response acceptedWithEtag(NetworkLoadBalancerService.Changed changed) {
        return Response.accepted()
                .header(WORK_REQUEST_ID, changed.workRequestId())
                .header("etag", changed.networkLoadBalancer().getEtag())
                .build();
    }

    private static Response items(List<?> items, Integer limit, String page) {
        OciPage.Page<?> result = OciPage.paginate(items, limit, page);
        Response.ResponseBuilder builder = Response.ok(Map.of("items", result.items()));
        if (result.hasNextPage()) {
            builder.header(OciPage.OPC_NEXT_PAGE, result.nextPage());
        }
        return builder.build();
    }
}
