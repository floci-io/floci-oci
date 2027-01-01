package io.floci.oci.services.compute;

import io.floci.oci.core.common.MediaTypes;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.common.OciPage;
import io.floci.oci.services.compute.model.StoredVolumeBackup;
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

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The backups of Block Storage, {@code /20160918/volumeBackups} (oci-go-sdk/core core_blockstorage_client.go). */
@Path("/20160918/volumeBackups")
@ApplicationScoped
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class VolumeBackupController {

    private static final long BYTES_PER_MB = 1024L * 1024L;

    private final VolumeBackupService service;
    private final CompartmentValidator compartments;

    @Inject
    public VolumeBackupController(VolumeBackupService service, CompartmentValidator compartments) {
        this.service = service;
        this.compartments = compartments;
    }

    /** CreateVolumeBackup: no work request comes with it, so clients poll the backup. */
    @POST
    public Response create(Map<String, Object> body) {
        return answer(service.create(body));
    }

    @GET
    @Path("/{volumeBackupId}")
    public Response get(@PathParam("volumeBackupId") String id) {
        return answer(service.get(id));
    }

    @GET
    public Response list(@QueryParam("compartmentId") String compartmentId,
                         @QueryParam("volumeId") String volumeId,
                         @QueryParam("displayName") String displayName,
                         @QueryParam("sourceVolumeBackupId") String sourceVolumeBackupId,
                         @QueryParam("lifecycleState") String lifecycleState,
                         @QueryParam("sortBy") String sortBy,
                         @QueryParam("sortOrder") String sortOrder,
                         @QueryParam("limit") Integer limit,
                         @QueryParam("page") String page) {
        if (compartmentId == null || compartmentId.isBlank()) {
            throw OciException.missingParameter("Missing required parameter: compartmentId");
        }
        compartments.requireInQuery(compartmentId);
        OciPage.Page<Map<String, Object>> result = OciPage.paginate(service.list(compartmentId, volumeId, displayName,
                sourceVolumeBackupId, lifecycleState, sortBy, sortOrder).stream()
                .map(VolumeBackupController::wire).toList(), limit, page);
        Response.ResponseBuilder builder = Response.ok(result.items());
        if (result.hasNextPage()) {
            builder.header(OciPage.OPC_NEXT_PAGE, result.nextPage());
        }
        return builder.build();
    }

    @PUT
    @Path("/{volumeBackupId}")
    public Response update(@PathParam("volumeBackupId") String id, @HeaderParam("if-match") String ifMatch,
                           Map<String, Object> body) {
        return answer(service.update(id, body, ifMatch));
    }

    @DELETE
    @Path("/{volumeBackupId}")
    public Response delete(@PathParam("volumeBackupId") String id, @HeaderParam("if-match") String ifMatch) {
        service.delete(id, ifMatch);
        return Response.noContent().build();
    }

    /** ChangeVolumeBackupCompartment: an {@code etag} and no body; it takes no {@code if-match}. */
    @POST
    @Path("/{volumeBackupId}/actions/changeCompartment")
    public Response changeCompartment(@PathParam("volumeBackupId") String id, Map<String, Object> body) {
        String compartmentId = ComputeRequests.string(body, "compartmentId");
        try (CompartmentValidator.Use ignored = compartments.useInBody(compartmentId)) {
            return Response.noContent().header("etag", service.changeCompartment(id, compartmentId).etag()).build();
        }
    }

    @POST
    @Path("/{volumeBackupId}/actions/copy")
    public Response copy(@PathParam("volumeBackupId") String id) {
        throw OciException.notImplemented("Copying a volume backup to another region is not emulated by floci-oci");
    }

    private static Response answer(StoredVolumeBackup backup) {
        return Response.ok(wire(backup)).header("etag", backup.etag()).build();
    }

    /** VolumeBackup (volume_backup.go). */
    static Map<String, Object> wire(StoredVolumeBackup backup) {
        long usedMbs = roundedUp(backup.usedBytes(), BYTES_PER_MB);
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("id", backup.id());
        json.put("compartmentId", backup.compartmentId());
        json.put("displayName", backup.displayName());
        json.put("volumeId", backup.volumeId());
        json.put("type", backup.type());
        json.put("sourceType", "MANUAL");
        json.put("lifecycleState", backup.lifecycleState());
        json.put("sizeInGBs", backup.sizeInGBs());
        json.put("sizeInMBs", backup.sizeInGBs() * 1024);
        json.put("uniqueSizeInGBs", roundedUp(usedMbs, 1024));
        json.put("uniqueSizeInMbs", usedMbs);
        if (backup.kmsKeyId() != null) {
            json.put("kmsKeyId", backup.kmsKeyId());
        }
        json.put("timeCreated", backup.timeCreated());
        json.put("timeRequestReceived", backup.timeCreated());
        json.put("freeformTags", backup.freeformTags());
        json.put("definedTags", backup.definedTags());
        json.put("systemTags", Map.of());
        return json;
    }

    private static long roundedUp(long amount, long unit) {
        return Math.ceilDiv(amount, unit);
    }
}
