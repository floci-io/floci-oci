package io.floci.oci.core.common;

import io.floci.core.storage.StorageException;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.Provider;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Map;

/**
 * Renders a failed storage read or write as OCI's catalogued {@code 500 InternalServerError}. The cause and the
 * store's file path go to the log only, never to the client. {@code OpcRequestIdFilter} stamps the
 * {@code opc-request-id} header, as on every other response. On the OCIR registry protocol ({@code /v2/…}) the
 * answer is the registry's own {@code errors} envelope with the distribution {@code UNKNOWN} code, since a Docker
 * client reads no other shape.
 */
@Provider
public class StorageExceptionMapper implements ExceptionMapper<StorageException> {

    private static final Logger LOG = Logger.getLogger(StorageExceptionMapper.class);
    static final String CLIENT_MESSAGE = "Internal server error.";

    @Context
    UriInfo uriInfo;

    @Override
    public Response toResponse(StorageException exception) {
        String path = uriInfo == null ? "" : uriInfo.getPath();
        LOG.errorv(exception, "Storage operation failed on {0}", path);
        return render(path);
    }

    static Response render(String path) {
        String relative = path.startsWith("/") ? path.substring(1) : path;
        if (relative.equals("v2") || relative.startsWith("v2/")) {
            return Response.status(500)
                    .type(MediaType.APPLICATION_JSON)
                    .entity(Map.of("errors", List.of(Map.of("code", "UNKNOWN", "message", CLIENT_MESSAGE))))
                    .build();
        }
        OciException error = OciException.internalServerError(CLIENT_MESSAGE);
        return Response.status(error.getHttpStatus())
                .type(MediaType.APPLICATION_JSON)
                .entity(new OciErrorResponse(error.getCode(), error.getMessage()))
                .build();
    }
}
