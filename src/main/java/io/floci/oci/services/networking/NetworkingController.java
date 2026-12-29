package io.floci.oci.services.networking;

import io.floci.oci.core.common.MediaTypes;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.common.OciPage;
import io.floci.oci.services.identity.CompartmentValidator;
import io.floci.oci.services.networking.model.StoredNetworkResource;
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

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * OCI Core Virtual Network, {@code /20160918/...} beside Identity (the same API version prefix,
 * on the {@code iaas.<region>} host in real OCI). Every resource type shares one CRUD shape, so
 * one set of methods serves all ten collections: create, get and update return the resource with
 * an {@code etag}; delete returns 204; lists are bare JSON arrays with {@code opc-next-page}
 * (oci-go-sdk/core/list_vcns_request_response.go and siblings).
 */
@Path("/20160918")
@ApplicationScoped
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class NetworkingController {

    private final NetworkingService service;
    private final CompartmentValidator compartments;

    @Inject
    public NetworkingController(NetworkingService service, CompartmentValidator compartments) {
        this.service = service;
        this.compartments = compartments;
    }

    @POST
    @Path("/{collection: " + NetworkKind.COLLECTIONS + "}")
    public Response create(@PathParam("collection") String collection, Map<String, Object> body) {
        NetworkKind kind = kind(collection);
        try (CompartmentValidator.Use ignored = compartments.useInBody(NetworkingService.str(body, "compartmentId"))) {
            StoredNetworkResource r = service.create(kind, body);
            Response.ResponseBuilder builder = Response.ok(toWire(r));
            // CreateServiceGateway is the one create whose response carries no etag.
            if (kind != NetworkKind.SERVICE_GATEWAY) {
                builder.header("etag", r.getEtag());
            }
            return builder.build();
        }
    }

    @GET
    @Path("/{collection: " + NetworkKind.COLLECTIONS + "}/{id}")
    public Response get(@PathParam("collection") String collection, @PathParam("id") String id) {
        StoredNetworkResource r = service.get(kind(collection), id);
        return Response.ok(toWire(r)).header("etag", r.getEtag()).build();
    }

    @GET
    @Path("/{collection: " + NetworkKind.COLLECTIONS + "}")
    public Response list(@PathParam("collection") String collection,
                         @QueryParam("compartmentId") String compartmentId,
                         @QueryParam("vcnId") String vcnId,
                         @QueryParam("displayName") String displayName,
                         @QueryParam("lifecycleState") String lifecycleState,
                         @QueryParam("sortBy") String sortBy,
                         @QueryParam("sortOrder") String sortOrder,
                         @QueryParam("limit") Integer limit,
                         @QueryParam("page") String page) {
        NetworkKind kind = kind(collection);
        // ListNetworkSecurityGroups is the one list where compartmentId is optional.
        if (compartmentId == null && !(kind == NetworkKind.NETWORK_SECURITY_GROUP && vcnId != null)) {
            throw NetworkingService.missingCompartment(kind);
        }
        compartments.requireInQuery(compartmentId);
        List<Map<String, Object>> items = service.list(kind, compartmentId, vcnId, displayName,
                lifecycleState, sortBy, sortOrder).stream().map(NetworkingController::toWire).toList();
        return paged(items, limit, page);
    }

    @PUT
    @Path("/{collection: " + NetworkKind.COLLECTIONS + "}/{id}")
    public Response update(@PathParam("collection") String collection, @PathParam("id") String id,
                           @HeaderParam("if-match") String ifMatch, Map<String, Object> body) {
        StoredNetworkResource r = service.update(kind(collection), id, body, ifMatch);
        return Response.ok(toWire(r)).header("etag", r.getEtag()).build();
    }

    @DELETE
    @Path("/{collection: " + NetworkKind.COLLECTIONS + "}/{id}")
    public Response delete(@PathParam("collection") String collection, @PathParam("id") String id,
                           @HeaderParam("if-match") String ifMatch) {
        service.delete(kind(collection), id, ifMatch);
        return Response.noContent().build();
    }

    @POST
    @Path("/{collection: " + NetworkKind.COLLECTIONS + "}/{id}/actions/changeCompartment")
    public Response changeCompartment(@PathParam("collection") String collection, @PathParam("id") String id,
                                      @HeaderParam("if-match") String ifMatch, Map<String, Object> body) {
        String compartmentId = NetworkingService.str(body, "compartmentId");
        try (CompartmentValidator.Use ignored = compartments.useInBody(compartmentId)) {
            NetworkingService.CompartmentMove move = service.changeCompartment(kind(collection), id,
                    compartmentId, ifMatch);
            if (move.workRequestId() != null) {
                return Response.accepted()
                        .header("etag", move.resource().getEtag())
                        .header("opc-work-request-id", move.workRequestId())
                        .build();
            }
            return Response.ok().header("etag", move.resource().getEtag()).build();
        }
    }

    // ── Service gateways and services ──────────────────────────────────────────

    @POST
    @Path("/serviceGateways/{id}/actions/attachService")
    public Response attachService(@PathParam("id") String id, @HeaderParam("if-match") String ifMatch,
                                  Map<String, Object> body) {
        return serviceGatewayAction(id, body, true, ifMatch);
    }

    @POST
    @Path("/serviceGateways/{id}/actions/detachService")
    public Response detachService(@PathParam("id") String id, @HeaderParam("if-match") String ifMatch,
                                  Map<String, Object> body) {
        return serviceGatewayAction(id, body, false, ifMatch);
    }

    private Response serviceGatewayAction(String id, Map<String, Object> body, boolean attach, String ifMatch) {
        String serviceId = NetworkingService.str(body, "serviceId");
        if (serviceId == null) {
            throw OciException.missingParameter("serviceId is required");
        }
        StoredNetworkResource r = service.attachService(id, serviceId, attach, ifMatch);
        return Response.ok(toWire(r)).header("etag", r.getEtag()).build();
    }

    @GET
    @Path("/services")
    public Response listServices(@QueryParam("limit") Integer limit, @QueryParam("page") String page) {
        return paged(service.listServices(), limit, page);
    }

    @GET
    @Path("/services/{serviceId}")
    public Response getService(@PathParam("serviceId") String serviceId) {
        return Response.ok(service.getService(serviceId)).build();
    }

    // ── Network security group rules ───────────────────────────────────────────

    @POST
    @Path("/networkSecurityGroups/{id}/actions/addSecurityRules")
    public Response addSecurityRules(@PathParam("id") String id, Map<String, Object> body) {
        List<?> rules = body != null && body.get("securityRules") instanceof List<?> l ? l : List.of();
        return Response.ok(Map.of("securityRules", service.addSecurityRules(id, rules))).build();
    }

    @POST
    @Path("/networkSecurityGroups/{id}/actions/updateSecurityRules")
    public Response updateSecurityRules(@PathParam("id") String id, Map<String, Object> body) {
        List<?> rules = body != null && body.get("securityRules") instanceof List<?> l ? l : List.of();
        return Response.ok(Map.of("securityRules", service.updateSecurityRules(id, rules))).build();
    }

    @POST
    @Path("/networkSecurityGroups/{id}/actions/removeSecurityRules")
    public Response removeSecurityRules(@PathParam("id") String id, Map<String, Object> body) {
        service.removeSecurityRules(id, NetworkingService.stringList(body == null ? null : body.get("securityRuleIds")));
        return Response.ok().build();
    }

    @GET
    @Path("/networkSecurityGroups/{id}/securityRules")
    public Response listSecurityRules(@PathParam("id") String id,
                                      @QueryParam("direction") String direction,
                                      @QueryParam("limit") Integer limit,
                                      @QueryParam("page") String page) {
        return paged(service.listSecurityRules(id, direction), limit, page);
    }

    /**
     * GetVcnDnsResolverAssociation (oci-go-sdk core/vcn_dns_resolver_association.go): the VCN's
     * dedicated DNS resolver, which the DNS service creates with the VCN.
     */
    @GET
    @Path("/vcns/{vcnId}/dnsResolverAssociation")
    public Response getVcnDnsResolverAssociation(@PathParam("vcnId") String vcnId) {
        StoredNetworkResource vcn = service.get(NetworkKind.VCN, vcnId);
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("vcnId", vcn.getId());
        service.dnsResolverId(vcnId).ifPresent(id -> json.put("dnsResolverId", id));
        json.put("lifecycleState", "AVAILABLE");
        return Response.ok(json).header("etag", vcn.getEtag()).build();
    }

    /**
     * The VNICs in the group (NetworkSecurityGroupVnic: vnicId, the resourceId of the resource
     * each is attached to, and timeAssociated), a bare array.
     */
    @GET
    @Path("/networkSecurityGroups/{id}/vnics")
    public Response listNetworkSecurityGroupVnics(@PathParam("id") String id,
                                                  @QueryParam("limit") Integer limit,
                                                  @QueryParam("page") String page) {
        List<Map<String, Object>> vnics = service.vnicsInNsg(id).stream().map(vnic -> {
            Map<String, Object> json = new LinkedHashMap<>();
            json.put("vnicId", vnic.getId());
            if (vnic.getResourceId() != null) {
                json.put("resourceId", vnic.getResourceId());
            }
            json.put("timeAssociated", vnic.getTimeCreated());
            return json;
        }).toList();
        return paged(vnics, limit, page);
    }

    // ── VNICs (created by the services that attach them) ───────────────────────

    @GET
    @Path("/vnics/{vnicId}")
    public Response getVnic(@PathParam("vnicId") String vnicId) {
        StoredNetworkResource vnic = service.get(NetworkKind.VNIC, vnicId);
        return Response.ok(toWire(vnic)).header("etag", vnic.getEtag()).build();
    }

    @PUT
    @Path("/vnics/{vnicId}")
    public Response updateVnic(@PathParam("vnicId") String vnicId, @HeaderParam("if-match") String ifMatch,
                               Map<String, Object> body) {
        StoredNetworkResource vnic = service.updateVnic(vnicId, body, ifMatch);
        return Response.ok(toWire(vnic)).header("etag", vnic.getEtag()).build();
    }

    // ── Private IPs ────────────────────────────────────────────────────────────

    /** CreatePrivateIp: 200 with the PrivateIp and its {@code etag} (create_private_ip_request_response.go). */
    @POST
    @Path("/privateIps")
    public Response createPrivateIp(Map<String, Object> body) {
        StoredNetworkResource ip = service.createPrivateIp(body);
        return Response.ok(privateIpWire(ip)).header("etag", ip.getEtag()).build();
    }

    @GET
    @Path("/privateIps/{privateIpId}")
    public Response getPrivateIp(@PathParam("privateIpId") String id) {
        StoredNetworkResource ip = service.getPrivateIp(id);
        return Response.ok(privateIpWire(ip)).header("etag", ip.getEtag()).build();
    }

    /** ListPrivateIps: a bare array with {@code opc-next-page} (list_private_ips_request_response.go). */
    @GET
    @Path("/privateIps")
    public Response listPrivateIps(@QueryParam("ipAddress") String ipAddress,
                                   @QueryParam("subnetId") String subnetId,
                                   @QueryParam("vnicId") String vnicId,
                                   @QueryParam("vlanId") String vlanId,
                                   @QueryParam("ipState") String ipState,
                                   @QueryParam("lifetime") String lifetime,
                                   @QueryParam("limit") Integer limit,
                                   @QueryParam("page") String page) {
        return paged(service.listPrivateIps(ipAddress, subnetId, vnicId, vlanId, ipState, lifetime).stream()
                .map(NetworkingController::privateIpWire).toList(), limit, page);
    }

    @PUT
    @Path("/privateIps/{privateIpId}")
    public Response updatePrivateIp(@PathParam("privateIpId") String id, @HeaderParam("if-match") String ifMatch,
                                    Map<String, Object> body) {
        StoredNetworkResource ip = service.updatePrivateIp(id, body, ifMatch);
        return Response.ok(privateIpWire(ip)).header("etag", ip.getEtag()).build();
    }

    /**
     * PrivateIpVnicDetach: 200 with the PrivateIp and its {@code etag}
     * (private_ip_vnic_detach_request_response.go). The request has no body, so any content type is accepted.
     */
    @POST
    @Path("/privateIps/{privateIpId}/actions/detach")
    @Consumes(MediaType.WILDCARD)
    public Response detachPrivateIp(@PathParam("privateIpId") String id, @HeaderParam("if-match") String ifMatch) {
        StoredNetworkResource ip = service.detachPrivateIp(id, ifMatch);
        return Response.ok(privateIpWire(ip)).header("etag", ip.getEtag()).build();
    }

    /** DeletePrivateIp: 204 (the SDKs declare no body; the status code is inferred). */
    @DELETE
    @Path("/privateIps/{privateIpId}")
    public Response deletePrivateIp(@PathParam("privateIpId") String id, @HeaderParam("if-match") String ifMatch) {
        service.deletePrivateIp(id, ifMatch);
        return Response.noContent().build();
    }

    // ── IPv6 ───────────────────────────────────────────────────────────────────

    /**
     * ListIpv6s: no subnet carries an IPv6 prefix in floci-oci ({@code ipv6CidrBlocks} is always
     * empty), so no VNIC has an IPv6 address and the list is an empty bare array. The Terraform
     * provider lists a VNIC's IPv6 addresses on every VNIC attachment read.
     */
    @GET
    @Path("/ipv6")
    public Response listIpv6s(@QueryParam("ipAddress") String ipAddress,
                              @QueryParam("subnetId") String subnetId,
                              @QueryParam("vnicId") String vnicId,
                              @QueryParam("limit") Integer limit,
                              @QueryParam("page") String page) {
        return paged(List.of(), limit, page);
    }

    @GET
    @Path("/ipv6/{ipv6Id}")
    public Response getIpv6(@PathParam("ipv6Id") String id) {
        throw OciException.notAuthorizedOrNotFound("Authorization failed or requested resource not found: ipv6 " + id);
    }

    // ── Wire projection ────────────────────────────────────────────────────────

    /** PrivateIp (private_ip.go). */
    static Map<String, Object> privateIpWire(StoredNetworkResource ip) {
        Map<String, Object> a = ip.getAttributes();
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("id", ip.getId());
        if (a.get("availabilityDomain") != null) {
            json.put("availabilityDomain", a.get("availabilityDomain"));
        }
        json.put("compartmentId", ip.getCompartmentId());
        json.put("displayName", ip.getDisplayName());
        if (a.get("hostnameLabel") != null) {
            json.put("hostnameLabel", a.get("hostnameLabel"));
        }
        json.put("ipAddress", a.get("ipAddress"));
        json.put("isPrimary", a.get("isPrimary"));
        json.put("subnetId", a.get("subnetId"));
        if (a.get("vnicId") != null) {
            json.put("vnicId", a.get("vnicId"));
        }
        json.put("ipState", a.get("ipState"));
        json.put("lifetime", a.get("lifetime"));
        json.put("timeCreated", ip.getTimeCreated());
        json.put("freeformTags", ip.getFreeformTags());
        json.put("definedTags", ip.getDefinedTags());
        return json;
    }

    static Map<String, Object> toWire(StoredNetworkResource r) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("id", r.getId());
        json.put("compartmentId", r.getCompartmentId());
        if (r.getVcnId() != null) {
            json.put("vcnId", r.getVcnId());
        }
        json.put("displayName", r.getDisplayName());
        json.put("lifecycleState", r.getLifecycleState());
        json.put("timeCreated", r.getTimeCreated());
        json.putAll(r.getAttributes());
        json.put("freeformTags", r.getFreeformTags());
        json.put("definedTags", r.getDefinedTags());
        // Terraform marks systemTags computed; omitting it drifts on every plan. A DRG has none (drg.go).
        if (r.getKind() == NetworkKind.DRG) {
            json.remove(NetworkingService.DRG_ROUTE_TABLE_IDS);
        } else {
            json.put("systemTags", Map.of());
        }
        return json;
    }

    private static NetworkKind kind(String collection) {
        return NetworkKind.byCollection(collection)
                .orElseThrow(() -> OciException.notAuthorizedOrNotFound("Unknown collection " + collection));
    }

    private static <T> Response paged(List<T> all, Integer limit, String page) {
        OciPage.Page<T> result = OciPage.paginate(all, limit, page);
        Response.ResponseBuilder builder = Response.ok(result.items());
        if (result.hasNextPage()) {
            builder.header(OciPage.OPC_NEXT_PAGE, result.nextPage());
        }
        return builder.build();
    }
}
