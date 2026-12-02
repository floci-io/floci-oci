package io.floci.oci.lifecycle;

import io.floci.oci.core.common.MediaTypes;
import io.floci.oci.core.common.ServiceRegistry;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Response;

@Path("/health")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
public class HealthController {

    private final ServiceRegistry serviceRegistry;
    private final String version;

    @Inject
    public HealthController(ServiceRegistry serviceRegistry) {
        this.serviceRegistry = serviceRegistry;
        this.version = resolveVersion();
    }

    @GET
    public Response health() {
        return Response.ok(EmulatorInfoController.healthBody(serviceRegistry.getServices(), version)).build();
    }

    static String resolveVersion() {
        String env = System.getenv("FLOCI_OCI_VERSION");
        if (env != null && !env.isBlank()) {
            return env;
        }
        return "dev";
    }
}
