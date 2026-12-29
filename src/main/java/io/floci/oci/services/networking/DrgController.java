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
import java.util.Objects;

/**
 * DRG attachments and a DRG's redundancy status. The DRG itself has the CRUD shape every
 * {@link NetworkingController} collection shares.
 */
@Path("/20160918")
@ApplicationScoped
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class DrgController {

    private final NetworkingService service;
    private final CompartmentValidator compartments;

    @Inject
    public DrgController(NetworkingService service, CompartmentValidator compartments) {
        this.service = service;
        this.compartments = compartments;
    }

    /** OCI's answer for a DRG with no IPSec tunnel or virtual circuit, attached to a VCN or not (observed). */
    @GET
    @Path("/drgs/{drgId}/redundancyStatus")
    public Response redundancyStatus(@PathParam("drgId") String drgId) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("id", service.get(NetworkKind.DRG, drgId).getId());
        json.put("status", "NOT_AVAILABLE");
        return Response.ok(json).build();
    }

    @POST
    @Path("/drgAttachments")
    public Response create(Map<String, Object> body) {
        return attachment(service.createDrgAttachment(body));
    }

    @GET
    @Path("/drgAttachments/{id}")
    public Response get(@PathParam("id") String id) {
        return attachment(service.get(NetworkKind.DRG_ATTACHMENT, id));
    }

    @PUT
    @Path("/drgAttachments/{id}")
    public Response update(@PathParam("id") String id, @HeaderParam("if-match") String ifMatch,
                           Map<String, Object> body) {
        return attachment(service.updateDrgAttachment(id, body, ifMatch));
    }

    @DELETE
    @Path("/drgAttachments/{id}")
    public Response delete(@PathParam("id") String id, @HeaderParam("if-match") String ifMatch) {
        service.deleteDrgAttachment(id, ifMatch);
        return Response.noContent().build();
    }

    /**
     * ListDrgAttachments (list_drg_attachments_request_response.go): VCN attachments unless another type is asked.
     * An unknown type or DRG lists nothing (observed).
     */
    @GET
    @Path("/drgAttachments")
    public Response list(@QueryParam("compartmentId") String compartmentId,
                         @QueryParam("vcnId") String vcnId,
                         @QueryParam("networkId") String networkId,
                         @QueryParam("drgId") String drgId,
                         @QueryParam("drgRouteTableId") String drgRouteTableId,
                         @QueryParam("drgNatPolicyId") String drgNatPolicyId,
                         @QueryParam("attachmentType") String attachmentType,
                         @QueryParam("displayName") String displayName,
                         @QueryParam("lifecycleState") String lifecycleState,
                         @QueryParam("sortBy") String sortBy,
                         @QueryParam("sortOrder") String sortOrder,
                         @QueryParam("limit") Integer limit,
                         @QueryParam("page") String page) {
        if (compartmentId == null) {
            throw OciException.invalidParameter("query param compartmentId must not be null");
        }
        compartments.requireInQuery(compartmentId);
        boolean vcnAttachments = attachmentType == null || "VCN".equals(attachmentType) || "ALL".equals(attachmentType);
        List<Map<String, Object>> items = service.list(NetworkKind.DRG_ATTACHMENT, compartmentId, vcnId, displayName,
                        lifecycleState, sortBy, sortOrder).stream()
                .filter(r -> vcnAttachments && drgNatPolicyId == null)
                .filter(r -> networkId == null || networkId.equals(r.getVcnId()))
                .filter(r -> drgId == null || drgId.equals(r.getAttributes().get("drgId")))
                .filter(r -> drgRouteTableId == null
                        || Objects.equals(drgRouteTableId, r.getAttributes().get("drgRouteTableId")))
                .map(DrgController::toWire)
                .toList();
        OciPage.Page<Map<String, Object>> result = OciPage.paginate(items, limit, page);
        Response.ResponseBuilder builder = Response.ok(result.items());
        if (result.hasNextPage()) {
            builder.header(OciPage.OPC_NEXT_PAGE, result.nextPage());
        }
        return builder.build();
    }

    private static Response attachment(StoredNetworkResource r) {
        return Response.ok(toWire(r)).header("etag", r.getEtag()).build();
    }

    /**
     * DrgAttachment (drg_attachment.go), with the deprecated top-level {@code vcnId} and {@code routeTableId}.
     * OCI sends the members that are not set as null (observed).
     */
    static Map<String, Object> toWire(StoredNetworkResource r) {
        Map<String, Object> a = r.getAttributes();
        Map<String, Object> network = new LinkedHashMap<>();
        network.put("type", "VCN");
        network.put("id", r.getVcnId());
        network.put("routeTableId", a.get("routeTableId"));
        network.put("vcnRouteType", a.get("vcnRouteType"));
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("id", r.getId());
        json.put("compartmentId", r.getCompartmentId());
        json.put("displayName", r.getDisplayName());
        json.put("drgId", a.get("drgId"));
        json.put("drgRouteTableId", a.get("drgRouteTableId"));
        json.put("vcnId", r.getVcnId());
        json.put("routeTableId", a.get("routeTableId"));
        json.put("networkDetails", network);
        json.put("isCrossTenancy", false);
        json.put("doesPreserveOriginalRoutesWithNat", false);
        json.put("drgNatPolicyId", null);
        json.put("exportDrgRouteDistributionId", null);
        json.put("lifecycleState", r.getLifecycleState());
        json.put("timeCreated", r.getTimeCreated());
        json.put("freeformTags", r.getFreeformTags());
        json.put("definedTags", r.getDefinedTags());
        return json;
    }
}
