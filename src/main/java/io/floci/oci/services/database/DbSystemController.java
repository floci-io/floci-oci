package io.floci.oci.services.database;

import io.floci.oci.core.common.MediaTypes;
import io.floci.oci.core.common.OciException;
import io.floci.oci.services.database.model.StoredDbSystem;
import io.floci.oci.services.database.model.StoredDbSystemPart;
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
 * Base Database DB systems, their DB homes, databases and nodes, and the shapes and versions they can have
 * (oci-go-sdk/database DatabaseClient), under the {@code /20160918} root the Database service shares with Identity
 * and Networking. Lists are bare JSON arrays; work requests are polled on the core work-request client.
 */
@Path(AutonomousDatabaseService.API_PREFIX)
@ApplicationScoped
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class DbSystemController {

    private final DbSystemService service;
    private final CompartmentValidator compartments;

    @Inject
    public DbSystemController(DbSystemService service, CompartmentValidator compartments) {
        this.service = service;
        this.compartments = compartments;
    }

    // ── DB systems ─────────────────────────────────────────────────────────────

    @POST
    @Path("/dbSystems")
    public Response launchDbSystem(@HeaderParam("opc-dry-run") String dryRun, Map<String, Object> body) {
        refuseDryRun(dryRun);
        Map<String, Object> details = body(body);
        String compartmentId = DbSystemRequests.text(details, "compartmentId");
        if (compartmentId == null || DbSystemRequests.text(details, "availabilityDomain") == null) {
            throw DbSystemRequests.cannotParse();
        }
        try (CompartmentValidator.Use ignored = compartments.useInBody(compartmentId)) {
            return system(service.launch(details));
        }
    }

    @GET
    @Path("/dbSystems/{dbSystemId}")
    public Response getDbSystem(@PathParam("dbSystemId") String dbSystemId) {
        StoredDbSystem system = service.get(dbSystemId);
        return ok(system.toWire(), system.getEtag(), null);
    }

    @GET
    @Path("/dbSystems")
    public Response listDbSystems(@QueryParam("compartmentId") String compartmentId,
                                  @QueryParam("limit") Integer limit,
                                  @QueryParam("page") String page,
                                  @QueryParam("sortBy") String sortBy,
                                  @QueryParam("sortOrder") String sortOrder,
                                  @QueryParam("lifecycleState") String lifecycleState,
                                  @QueryParam("availabilityDomain") String availabilityDomain,
                                  @QueryParam("displayName") String displayName) {
        requireCompartment(compartmentId);
        return DatabaseRequests.list(service.list(compartmentId, availabilityDomain,
                new DbSystemService.ListFilter(lifecycleState, displayName, sortBy, sortOrder)), limit, page);
    }

    @PUT
    @Path("/dbSystems/{dbSystemId}")
    public Response updateDbSystem(@PathParam("dbSystemId") String dbSystemId,
                                   @HeaderParam("if-match") String ifMatch,
                                   @HeaderParam("opc-dry-run") String dryRun, Map<String, Object> body) {
        refuseDryRun(dryRun);
        return system(service.update(dbSystemId, body(body), ifMatch));
    }

    @DELETE
    @Path("/dbSystems/{dbSystemId}")
    public Response terminateDbSystem(@PathParam("dbSystemId") String dbSystemId,
                                      @HeaderParam("if-match") String ifMatch) {
        return Response.noContent().header("opc-work-request-id", service.terminate(dbSystemId, ifMatch)).build();
    }

    @POST
    @Path("/dbSystems/{dbSystemId}/actions/changeCompartment")
    public Response changeDbSystemCompartment(@PathParam("dbSystemId") String dbSystemId,
                                              @HeaderParam("if-match") String ifMatch, Map<String, Object> body) {
        String compartmentId = DbSystemRequests.text(body(body), "compartmentId");
        if (compartmentId == null) {
            throw OciException.invalidParameter("compartmentId is not available");
        }
        compartments.requireInQuery(compartmentId);
        try (CompartmentValidator.Use ignored = compartments.useInBody(compartmentId)) {
            DbSystemService.Result result = service.changeCompartment(dbSystemId, compartmentId, ifMatch);
            return Response.ok().header("etag", result.system().getEtag())
                    .header("opc-work-request-id", result.workRequestId()).build();
        }
    }

    // ── DB homes, databases and nodes ──────────────────────────────────────────

    @GET
    @Path("/dbHomes/{dbHomeId}")
    public Response getDbHome(@PathParam("dbHomeId") String dbHomeId) {
        StoredDbSystem system = service.byDbHome(dbHomeId);
        return ok(system.dbHomeWire(), system.getDbHome().getEtag(), null);
    }

    @GET
    @Path("/dbHomes")
    public Response listDbHomes(@QueryParam("compartmentId") String compartmentId,
                                @QueryParam("dbSystemId") String dbSystemId,
                                @QueryParam("vmClusterId") String vmClusterId,
                                @QueryParam("limit") Integer limit,
                                @QueryParam("page") String page,
                                @QueryParam("sortBy") String sortBy,
                                @QueryParam("sortOrder") String sortOrder,
                                @QueryParam("lifecycleState") String lifecycleState,
                                @QueryParam("dbVersion") String dbVersion,
                                @QueryParam("displayName") String displayName) {
        requireCompartment(compartmentId);
        return DatabaseRequests.list(vmClusterId != null ? List.of() : service.listDbHomes(compartmentId, dbSystemId,
                dbVersion, new DbSystemService.ListFilter(lifecycleState, displayName, sortBy, sortOrder)),
                limit, page);
    }

    @GET
    @Path("/databases/{databaseId}")
    public Response getDatabase(@PathParam("databaseId") String databaseId) {
        StoredDbSystem system = service.byDatabase(databaseId);
        return ok(system.databaseWire(), system.getDatabase().getEtag(), null);
    }

    @GET
    @Path("/databases")
    public Response listDatabases(@QueryParam("compartmentId") String compartmentId,
                                  @QueryParam("dbHomeId") String dbHomeId,
                                  @QueryParam("systemId") String systemId,
                                  @QueryParam("limit") Integer limit,
                                  @QueryParam("page") String page,
                                  @QueryParam("sortBy") String sortBy,
                                  @QueryParam("sortOrder") String sortOrder,
                                  @QueryParam("lifecycleState") String lifecycleState,
                                  @QueryParam("dbName") String dbName) {
        requireCompartment(compartmentId);
        requireOneOf("dbHomeId,systemId", dbHomeId, systemId);
        return DatabaseRequests.list(service.listDatabases(compartmentId, dbHomeId, systemId,
                new DbSystemService.ListFilter(lifecycleState, dbName, sortBy, sortOrder)), limit, page);
    }

    @PUT
    @Path("/databases/{databaseId}")
    public Response updateDatabase(@PathParam("databaseId") String databaseId,
                                   @HeaderParam("if-match") String ifMatch, Map<String, Object> body) {
        DbSystemService.Result result = service.updateDatabase(databaseId, body(body), ifMatch);
        return ok(result.system().databaseWire(), result.system().getDatabase().getEtag(), result.workRequestId());
    }

    @GET
    @Path("/dbNodes/{dbNodeId}")
    public Response getDbNode(@PathParam("dbNodeId") String dbNodeId) {
        return node(service.byNode(dbNodeId), dbNodeId, null);
    }

    @GET
    @Path("/dbNodes")
    public Response listDbNodes(@QueryParam("compartmentId") String compartmentId,
                                @QueryParam("dbSystemId") String dbSystemId,
                                @QueryParam("vmClusterId") String vmClusterId,
                                @QueryParam("limit") Integer limit,
                                @QueryParam("page") String page,
                                @QueryParam("sortBy") String sortBy,
                                @QueryParam("sortOrder") String sortOrder,
                                @QueryParam("lifecycleState") String lifecycleState) {
        requireCompartment(compartmentId);
        requireOneOf("dbSystemId,vmClusterId", dbSystemId, vmClusterId);
        return DatabaseRequests.list(vmClusterId != null ? List.of() : service.listNodes(compartmentId, dbSystemId,
                new DbSystemService.ListFilter(lifecycleState, null, sortBy, sortOrder)), limit, page);
    }

    // The action is a query parameter and the body is empty, so clients may send no content type.
    @POST
    @Path("/dbNodes/{dbNodeId}")
    @Consumes(MediaType.WILDCARD)
    public Response dbNodeAction(@PathParam("dbNodeId") String dbNodeId, @QueryParam("action") String action,
                                 @HeaderParam("if-match") String ifMatch) {
        DbSystemService.Result result = service.nodeAction(dbNodeId, action, ifMatch);
        return node(result.system(), dbNodeId, result.workRequestId());
    }

    // ── Shapes and versions ────────────────────────────────────────────────────

    @GET
    @Path("/dbSystemShapes")
    public Response listDbSystemShapes(@QueryParam("compartmentId") String compartmentId,
                                       @QueryParam("limit") Integer limit,
                                       @QueryParam("page") String page) {
        requireCompartment(compartmentId);
        return DatabaseRequests.list(List.of(DbSystemCatalog.shapeWire()), limit, page);
    }

    @GET
    @Path("/dbVersions")
    public Response listDbVersions(@QueryParam("compartmentId") String compartmentId,
                                   @QueryParam("dbSystemShape") String dbSystemShape,
                                   @QueryParam("dbSystemId") String dbSystemId,
                                   @QueryParam("storageManagement") String storageManagement,
                                   @QueryParam("limit") Integer limit,
                                   @QueryParam("page") String page) {
        requireCompartment(compartmentId);
        if (dbSystemId != null) {
            service.get(dbSystemId);
        }
        return DatabaseRequests.list(DbSystemCatalog.versionWires(dbSystemShape != null || dbSystemId != null,
                storageManagement), limit, page);
    }

    // ── Helpers ────────────────────────────────────────────────────────────────

    /** What OCI answers to a dry run that passes its checks is not recorded, so none is pretended. */
    private static void refuseDryRun(String dryRun) {
        if ("true".equalsIgnoreCase(dryRun)) {
            throw OciException.notImplemented("floci-oci does not do dry runs (opc-dry-run) of DB systems");
        }
    }

    private void requireCompartment(String compartmentId) {
        if (compartmentId == null || compartmentId.isBlank()) {
            throw OciException.invalidParameter("compartmentId is not available");
        }
        compartments.requireInQuery(compartmentId);
    }

    private static void requireOneOf(String names, String first, String second) {
        if (first == null && second == null) {
            throw OciException.missingParameter("This request is missing a required value for at least one of the"
                    + " following arguments: " + names);
        }
    }

    private static Response system(DbSystemService.Result result) {
        return ok(result.system().toWire(), result.system().getEtag(), result.workRequestId());
    }

    private static Response node(StoredDbSystem system, String dbNodeId, String workRequestId) {
        StoredDbSystemPart node = DbSystemService.node(system, dbNodeId);
        return ok(node.toWire(system.getId()), node.getEtag(), workRequestId);
    }

    private static Response ok(Map<String, Object> wire, String etag, String workRequestId) {
        Response.ResponseBuilder builder = Response.ok(wire).header("etag", etag);
        if (workRequestId != null) {
            builder.header("opc-work-request-id", workRequestId);
        }
        return builder.build();
    }

    private static Map<String, Object> body(Map<String, Object> body) {
        return body != null ? body : Map.of();
    }
}
