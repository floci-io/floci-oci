package io.floci.oci.services.compute;

import io.floci.oci.core.common.MediaTypes;
import io.floci.oci.core.common.OciContext;
import io.floci.oci.core.common.OciPage;
import io.floci.oci.services.compute.model.StoredVolumeBackupPolicyAssignment;
import io.floci.oci.services.identity.CompartmentValidator;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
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
 * The volume backup policies of Block Storage, {@code /20160918/volumeBackupPolicies} and
 * {@code /20160918/volumeBackupPolicyAssignments} (oci-go-sdk/core core_blockstorage_client.go).
 * The answers follow a recording of real OCI.
 */
@Path("/20160918")
@ApplicationScoped
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class VolumeBackupPolicyController {

    private final VolumeBackupPolicyService service;
    private final CompartmentValidator compartments;
    private final OciContext ociContext;

    @Inject
    public VolumeBackupPolicyController(VolumeBackupPolicyService service, CompartmentValidator compartments,
                                        OciContext ociContext) {
        this.service = service;
        this.compartments = compartments;
        this.ociContext = ociContext;
    }

    @GET
    @Path("/volumeBackupPolicies")
    public Response listPolicies(@QueryParam("compartmentId") String compartmentId,
                                 @QueryParam("limit") Integer limit,
                                 @QueryParam("page") String page) {
        compartments.requireInQuery(compartmentId);
        return paged(service.listPolicies(compartmentId).stream()
                .map(policy -> policy.toWire(ociContext.realm())).toList(), limit, page);
    }

    @GET
    @Path("/volumeBackupPolicies/{policyId}")
    public Response getPolicy(@PathParam("policyId") String id) {
        VolumeBackupPolicyCatalog.Policy policy = service.getPolicy(id);
        return Response.ok(policy.toWire(ociContext.realm())).header("etag", policy.displayName()).build();
    }

    @POST
    @Path("/volumeBackupPolicyAssignments")
    public Response assign(Map<String, Object> body) {
        StoredVolumeBackupPolicyAssignment assignment = service.assign(body);
        return Response.ok(assignmentWire(assignment)).header("etag", assignment.etag()).build();
    }

    @GET
    @Path("/volumeBackupPolicyAssignments/{policyAssignmentId}")
    public Response getAssignment(@PathParam("policyAssignmentId") String id) {
        StoredVolumeBackupPolicyAssignment assignment = service.getAssignment(id);
        return Response.ok(assignmentWire(assignment)).header("etag", assignment.etag()).build();
    }

    /** GetVolumeBackupPolicyAssetAssignment. The Terraform provider reads it after every volume read. */
    @GET
    @Path("/volumeBackupPolicyAssignments")
    public Response getAssetAssignment(@QueryParam("assetId") String assetId,
                                       @QueryParam("limit") Integer limit,
                                       @QueryParam("page") String page) {
        return paged(service.assignmentOf(assetId).stream()
                .map(VolumeBackupPolicyController::assignmentWire).toList(), limit, page);
    }

    /** DeleteVolumeBackupPolicyAssignment: OCI deletes it even when {@code if-match} names another etag. */
    @DELETE
    @Path("/volumeBackupPolicyAssignments/{policyAssignmentId}")
    public Response deleteAssignment(@PathParam("policyAssignmentId") String id) {
        service.deleteAssignment(id);
        return Response.noContent().build();
    }

    private static Map<String, Object> assignmentWire(StoredVolumeBackupPolicyAssignment assignment) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("id", assignment.id());
        json.put("assetId", assignment.assetId());
        json.put("policyId", assignment.policyId());
        if (assignment.xrcKmsKeyId() != null) {
            json.put("xrcKmsKeyId", assignment.xrcKmsKeyId());
        }
        json.put("timeCreated", assignment.timeCreated());
        return json;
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
