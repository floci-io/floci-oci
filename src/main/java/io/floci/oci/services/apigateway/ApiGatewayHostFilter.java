package io.floci.oci.services.apigateway;

import io.floci.oci.core.auth.SignatureAuthFilter;
import jakarta.annotation.Priority;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.PreMatching;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.ext.Provider;

import java.net.URI;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Routes requests addressed to a gateway's hostname, {@code <label>.apigateway.<region>.<domain>},
 * to {@link ApiGatewayDataPlaneResource}: the path is rewritten onto the internal
 * {@code /_apigw/<label>} root, so a deployment route such as {@code /v2/...} never reaches a native
 * route (OCIR's {@code /v2}). Every other request is left as it came. Runs before
 * {@code SignatureAuthFilter}, which exempts the internal root: the data plane is called by API
 * clients that do not sign OCI requests, and the region still comes from the unchanged Host.
 */
@Provider
@PreMatching
@Priority(Priorities.AUTHENTICATION - 10)
public class ApiGatewayHostFilter implements ContainerRequestFilter {

    static final String ROOT = "/" + SignatureAuthFilter.API_GATEWAY_ROOT;

    private static final Pattern GATEWAY_HOST = Pattern.compile(
            "^([a-z2-7]{" + ApiGatewayService.LABEL_LENGTH + "})\\.apigateway\\.[a-z0-9-]+\\.");

    @Override
    public void filter(ContainerRequestContext ctx) {
        Optional<String> label = labelOf(ctx.getHeaderString(HttpHeaders.HOST));
        if (label.isEmpty()) {
            return;
        }
        URI request = ctx.getUriInfo().getRequestUri();
        String rawPath = request.getRawPath() == null || request.getRawPath().isEmpty() ? "/" : request.getRawPath();
        String rewritten = ROOT + label.get() + rawPath
                + (request.getRawQuery() == null ? "" : "?" + request.getRawQuery());
        ctx.setRequestUri(ctx.getUriInfo().getBaseUri(), ctx.getUriInfo().getBaseUri().resolve(rewritten.substring(1)));
    }

    static Optional<String> labelOf(String host) {
        if (host == null) {
            return Optional.empty();
        }
        Matcher m = GATEWAY_HOST.matcher(host.toLowerCase(Locale.ROOT));
        return m.find() ? Optional.of(m.group(1)) : Optional.empty();
    }
}
