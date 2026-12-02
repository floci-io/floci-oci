package io.floci.oci.services.oke;

import io.floci.oci.core.common.MediaTypes;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.util.Map;

/**
 * The token webhook at the path clusters created by floci-oci 0.8 and earlier have in their sidecar's
 * webhook kubeconfig, which users cannot change. It answers exactly like {@link OkeTokenWebhookController}
 * until an emulator major release, without the deprecation warning the other {@code /_floci-oci} paths log,
 * since k3s calls it on every request.
 *
 * <p>A separate resource with a literal path, because a regex prefix shared with the control plane's
 * {@code {prefix:(_floci-oci|_floci)}} resource never reaches the webhook's sub-path.
 */
@Path("/_floci-oci/oke/token-webhook/{tenancyId}/{clusterId}")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
public class LegacyOkeTokenWebhookController {

    private final OkeTokenWebhookController webhook;

    @Inject
    public LegacyOkeTokenWebhookController(OkeTokenWebhookController webhook) {
        this.webhook = webhook;
    }

    @POST
    public Response review(@PathParam("tenancyId") String tenancyId,
                           @PathParam("clusterId") String clusterId,
                           Map<String, Object> tokenReview) {
        return webhook.review(tenancyId, clusterId, tokenReview);
    }
}
