package io.floci.oci.services.nosql.driver;

import io.floci.oci.core.common.RequestContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.HEAD;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

/**
 * The Oracle NoSQL driver endpoint, {@code POST /V2/nosql/data} (nosql-java-sdk
 * {@code HttpConstants.NOSQL_DATA_PATH}). Every operation is a POST of a binary body; the
 * response echoes {@code x-nosql-request-id}, without which the driver discards it
 * ({@code httpclient/ResponseHandler.receive}). Protocol errors are HTTP 200 with an NSON error
 * body. A request without {@code x-nosql-compartment-id} (an unsigned, cloudsim-style client, or
 * a signed one using its tenancy) works in the tenancy's root compartment.
 */
@Path(DriverProtocol.DATA_PATH)
@ApplicationScoped
public class NosqlDriverController {

    private final NosqlDriverHandler handler;
    private final RequestContext requestContext;

    @Inject
    public NosqlDriverController(NosqlDriverHandler handler, RequestContext requestContext) {
        this.handler = handler;
        this.requestContext = requestContext;
    }

    @POST
    @Consumes(MediaType.WILDCARD)
    public Response data(@HeaderParam(DriverProtocol.HEADER_REQUEST_ID) String requestId,
                         @HeaderParam(DriverProtocol.HEADER_COMPARTMENT) String compartmentId,
                         byte[] body) {
        String compartment = compartmentId == null || compartmentId.isBlank()
                ? requestContext.getTenancyId() : compartmentId.trim();
        byte[] response = handler.handle(body == null ? new byte[0] : body, compartment);
        return Response.ok(response, DriverProtocol.OCTET_STREAM)
                .header(DriverProtocol.HEADER_REQUEST_ID, requestId)
                .build();
    }

    /** The driver sends an empty HEAD to read the server's feature headers ({@code Client.executeEmptyRequest}). */
    @HEAD
    public Response head(@HeaderParam(DriverProtocol.HEADER_REQUEST_ID) String requestId) {
        return Response.ok().header(DriverProtocol.HEADER_REQUEST_ID, requestId).build();
    }
}
