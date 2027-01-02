package io.floci.oci.services.database;

import io.floci.oci.core.common.MediaTypes;
import io.floci.oci.core.common.OciException;
import io.floci.oci.services.identity.CompartmentValidator;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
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

/** The Data Guard associations of a Base Database database (oci-go-sdk/database DatabaseClient). */
@Path(AutonomousDatabaseService.API_PREFIX + "/databases/{databaseId}/dataGuardAssociations")
@ApplicationScoped
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class DataGuardController {

    private final DataGuardService service;
    private final DbSystemService systems;
    private final CompartmentValidator compartments;

    @Inject
    public DataGuardController(DataGuardService service, DbSystemService systems, CompartmentValidator compartments) {
        this.service = service;
        this.systems = systems;
        this.compartments = compartments;
    }

    /** The standby's DB system goes to the compartment of the primary. */
    @POST
    public Response createDataGuardAssociation(@PathParam("databaseId") String databaseId, Map<String, Object> body) {
        String compartmentId = systems.byDatabase(databaseId).getCompartmentId();
        try (CompartmentValidator.Use ignored = compartments.useInBody(compartmentId)) {
            return ok(service.create(databaseId, body(body)));
        }
    }

    @GET
    public Response listDataGuardAssociations(@PathParam("databaseId") String databaseId,
                                              @QueryParam("limit") Integer limit, @QueryParam("page") String page) {
        return DatabaseRequests.list(service.list(databaseId), limit, page);
    }

    @GET
    @Path("/{associationId}")
    public Response getDataGuardAssociation(@PathParam("databaseId") String databaseId,
                                            @PathParam("associationId") String associationId) {
        return ok(service.get(databaseId, associationId));
    }

    @PUT
    @Path("/{associationId}")
    public Response updateDataGuardAssociation(@PathParam("databaseId") String databaseId,
                                               @PathParam("associationId") String associationId,
                                               @HeaderParam("if-match") String ifMatch, Map<String, Object> body) {
        return ok(service.update(databaseId, associationId, body(body), ifMatch));
    }

    @POST
    @Path("/{associationId}/actions/switchover")
    public Response switchoverDataGuardAssociation(@PathParam("databaseId") String databaseId,
                                                   @PathParam("associationId") String associationId,
                                                   @HeaderParam("if-match") String ifMatch,
                                                   Map<String, Object> body) {
        return ok(service.switchover(databaseId, associationId, body(body), ifMatch));
    }

    @POST
    @Path("/{associationId}/actions/failover")
    public Response failoverDataGuardAssociation(@PathParam("databaseId") String databaseId,
                                                 @PathParam("associationId") String associationId,
                                                 @HeaderParam("if-match") String ifMatch, Map<String, Object> body) {
        return ok(service.failover(databaseId, associationId, body(body), ifMatch));
    }

    @POST
    @Path("/{associationId}/actions/reinstate")
    public Response reinstateDataGuardAssociation(@PathParam("databaseId") String databaseId,
                                                  @PathParam("associationId") String associationId,
                                                  @HeaderParam("if-match") String ifMatch, Map<String, Object> body) {
        return ok(service.reinstate(databaseId, associationId, body(body), ifMatch));
    }

    // The request has no body, so clients may send no content type.
    @POST
    @Path("/{associationId}/actions/migrate")
    @Consumes(MediaType.WILDCARD)
    public Response migrateDataGuardAssociation(@PathParam("databaseId") String databaseId,
                                                @PathParam("associationId") String associationId) {
        service.get(databaseId, associationId);
        throw OciException.notImplemented("floci-oci does not emulate Data Guard groups");
    }

    private static Response ok(DataGuardService.Result result) {
        Response.ResponseBuilder builder = Response.ok(result.wire()).header("etag", result.etag());
        if (result.workRequestId() != null) {
            builder.header("opc-work-request-id", result.workRequestId());
        }
        return builder.build();
    }

    private static Map<String, Object> body(Map<String, Object> body) {
        return body != null ? body : Map.of();
    }
}
