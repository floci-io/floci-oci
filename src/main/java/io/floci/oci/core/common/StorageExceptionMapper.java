package io.floci.oci.core.common;

import io.floci.core.storage.StorageException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.Provider;
import org.jboss.logging.Logger;

/**
 * Renders a failed storage read or write as OCI's catalogued {@code 500 InternalServerError}. The cause and the
 * store's file path go to the log only, never to the client. {@code OpcRequestIdFilter} stamps the
 * {@code opc-request-id} header, as on every other response.
 */
@Provider
public class StorageExceptionMapper implements ExceptionMapper<StorageException> {

    private static final Logger LOG = Logger.getLogger(StorageExceptionMapper.class);
    static final String CLIENT_MESSAGE = "Internal server error.";

    @Override
    public Response toResponse(StorageException exception) {
        LOG.errorv(exception, "Storage operation failed");
        OciException error = OciException.internalServerError(CLIENT_MESSAGE);
        return Response.status(error.getHttpStatus())
                .type(MediaType.APPLICATION_JSON)
                .entity(new OciErrorResponse(error.getCode(), error.getMessage()))
                .build();
    }
}
