package io.floci.oci.services.mysql;

import io.floci.oci.core.common.MediaTypes;
import io.floci.oci.core.common.OciException;
import io.floci.oci.services.identity.CompartmentValidator;
import io.floci.oci.services.mysql.model.StoredMysqlBackup;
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
 * MySQL HeatWave backups, API version {@code 20190415} (oci-go-sdk/mysql DbBackupsClient). Create, get and
 * update return the Backup body; delete and changeCompartment only {@code opc-work-request-id}.
 */
@Path(MysqlService.API_PREFIX + "/backups")
@ApplicationScoped
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class MysqlBackupsController {

    private static final String WORK_REQUEST_ID = "opc-work-request-id";

    private final MysqlBackupsService backups;
    private final MysqlService dbSystems;
    private final CompartmentValidator compartments;

    @Inject
    public MysqlBackupsController(MysqlBackupsService backups, MysqlService dbSystems,
                                  CompartmentValidator compartments) {
        this.backups = backups;
        this.dbSystems = dbSystems;
        this.compartments = compartments;
    }

    @POST
    public Response createBackup(Map<String, Object> body) {
        MysqlBackupsService.Created created = dbSystems.createBackup(body != null ? body : Map.of());
        return Response.ok(created.backup().toWire())
                .header("etag", created.backup().getEtag())
                .header(WORK_REQUEST_ID, created.workRequestId())
                .build();
    }

    @GET
    @Path("/{backupId}")
    public Response getBackup(@PathParam("backupId") String backupId) {
        return withEtag(backups.getBackup(backupId));
    }

    @GET
    public Response listBackups(@QueryParam("compartmentId") String compartmentId,
                                @QueryParam("backupId") String backupId,
                                @QueryParam("lifecycleState") String lifecycleState,
                                @QueryParam("dbSystemId") String dbSystemId,
                                @QueryParam("displayName") String displayName,
                                @QueryParam("softDelete") String softDelete,
                                @QueryParam("backupPreparationStatus") String backupPreparationStatus,
                                @QueryParam("validationStatus") String validationStatus,
                                @QueryParam("creationType") String creationType,
                                @QueryParam("sortBy") String sortBy,
                                @QueryParam("sortOrder") String sortOrder,
                                @QueryParam("limit") Integer limit,
                                @QueryParam("page") String page) {
        if (compartmentId == null || compartmentId.isBlank()) {
            throw OciException.missingParameter("Missing required parameter: compartmentId");
        }
        compartments.requireInQuery(compartmentId);
        MysqlBackupsService.Filter filter = new MysqlBackupsService.Filter(backupId, lifecycleState, dbSystemId,
                displayName, softDelete, backupPreparationStatus, validationStatus, creationType);
        return MysqlRequests.list(backups.listBackups(compartmentId, filter, sortBy, sortOrder).stream()
                .map(StoredMysqlBackup::toSummaryWire).toList(), limit, page);
    }

    @PUT
    @Path("/{backupId}")
    public Response updateBackup(@PathParam("backupId") String backupId,
                                 @HeaderParam("if-match") String ifMatch,
                                 Map<String, Object> body) {
        return withEtag(backups.updateBackup(backupId, body != null ? body : Map.of(), ifMatch));
    }

    @DELETE
    @Path("/{backupId}")
    public Response deleteBackup(@PathParam("backupId") String backupId,
                                 @HeaderParam("if-match") String ifMatch) {
        return accepted(dbSystems.deleteBackup(backupId, ifMatch));
    }

    @POST
    @Path("/{backupId}/actions/changeCompartment")
    public Response changeBackupCompartment(@PathParam("backupId") String backupId,
                                            @HeaderParam("if-match") String ifMatch,
                                            Map<String, Object> body) {
        String compartmentId = MysqlRequests.requireString(body != null ? body : Map.of(), "compartmentId");
        try (CompartmentValidator.Use ignored = compartments.useInBody(compartmentId)) {
            return accepted(backups.changeCompartment(backupId, compartmentId, ifMatch));
        }
    }

    private static Response withEtag(StoredMysqlBackup backup) {
        return Response.ok(backup.toWire()).header("etag", backup.getEtag()).build();
    }

    private static Response accepted(String workRequestId) {
        return Response.accepted().header(WORK_REQUEST_ID, workRequestId).build();
    }
}
