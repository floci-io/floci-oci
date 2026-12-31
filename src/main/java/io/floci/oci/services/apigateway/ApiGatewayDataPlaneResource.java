package io.floci.oci.services.apigateway;

import io.floci.oci.core.common.FunctionInvoker;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.common.RequestContext;
import io.floci.oci.core.common.Wildcards;
import io.floci.oci.services.apigateway.model.StoredDeployment;
import io.floci.oci.services.apigateway.model.StoredGateway;
import io.vertx.core.http.HttpServerRequest;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HEAD;
import jakarta.ws.rs.OPTIONS;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.jboss.logging.Logger;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * API Gateway's data plane: requests to a gateway's hostname, rewritten by
 * {@link ApiGatewayHostFilter} onto {@code /_apigw/<label>}. The request goes to the gateway's
 * deployment with the longest matching {@code pathPrefix}, then to the most specific route of its
 * specification (see {@link DeploymentSpec}), and on to the route's backend:
 * <ul>
 *   <li>STOCK_RESPONSE_BACKEND answers with its status, headers and body;</li>
 *   <li>HTTP_BACKEND forwards to its URL, with its context variables substituted (see
 *       {@link ContextTables}) and the request's query string passed on
 *       (inferred);</li>
 *   <li>ORACLE_FUNCTIONS_BACKEND invokes the function through {@link FunctionInvoker}.</li>
 * </ul>
 * CORS policies are enforced, the route's in place of the deployment's, and so are the deployment's rate limit (see
 * {@link ApiGatewayRateLimiter}), authentication and route authorization (see {@link ApiGatewayAuthenticator}), whose
 * {@code request.auth} table the backend's context variables see, and then the route's validations and
 * transformations, in Oracle's order (see {@link RoutePolicies}). DYNAMIC_ROUTING and OAUTH2
 * backends answer 501. The gateway's own errors are {@code {"code": <status>, "message": ...}}
 * (inferred).
 */
@Path(ApiGatewayHostFilter.ROOT + "{label}")
@ApplicationScoped
public class ApiGatewayDataPlaneResource {

    private static final Logger LOG = Logger.getLogger(ApiGatewayDataPlaneResource.class);

    private static final String ORIGIN = "Origin";
    private static final List<String> BACKEND_CORS_HEADERS = List.of("Access-Control-Allow-Origin",
            "Access-Control-Allow-Credentials", "Access-Control-Expose-Headers", "Access-Control-Allow-Methods",
            "Access-Control-Allow-Headers", "Access-Control-Max-Age");

    private final ApiGatewayService service;
    private final ApiGatewayHttpBackend httpBackend;
    private final Instance<FunctionInvoker> functions;
    private final RequestContext requestContext;
    private final ApiGatewayAuthenticator authenticator;
    private final ApiGatewayRateLimiter rateLimiter;

    @Context
    HttpServerRequest http;

    @Inject
    public ApiGatewayDataPlaneResource(ApiGatewayService service, ApiGatewayHttpBackend httpBackend,
                                       Instance<FunctionInvoker> functions, RequestContext requestContext,
                                       ApiGatewayAuthenticator authenticator, ApiGatewayRateLimiter rateLimiter) {
        this.service = service;
        this.httpBackend = httpBackend;
        this.functions = functions;
        this.requestContext = requestContext;
        this.authenticator = authenticator;
        this.rateLimiter = rateLimiter;
    }

    @GET
    @Path("{path: .*}")
    public Response get(@PathParam("label") String label, @Context UriInfo uri, @Context HttpHeaders headers) {
        return handle(label, "GET", uri, headers, new byte[0]);
    }

    @HEAD
    @Path("{path: .*}")
    public Response head(@PathParam("label") String label, @Context UriInfo uri, @Context HttpHeaders headers) {
        return handle(label, "HEAD", uri, headers, new byte[0]);
    }

    @OPTIONS
    @Path("{path: .*}")
    public Response options(@PathParam("label") String label, @Context UriInfo uri, @Context HttpHeaders headers) {
        return handle(label, "OPTIONS", uri, headers, new byte[0]);
    }

    @DELETE
    @Path("{path: .*}")
    @Consumes(MediaType.WILDCARD)
    public Response delete(@PathParam("label") String label, @Context UriInfo uri, @Context HttpHeaders headers,
                           byte[] body) {
        return handle(label, "DELETE", uri, headers, body);
    }

    @POST
    @Path("{path: .*}")
    @Consumes(MediaType.WILDCARD)
    public Response post(@PathParam("label") String label, @Context UriInfo uri, @Context HttpHeaders headers,
                         byte[] body) {
        return handle(label, "POST", uri, headers, body);
    }

    @PUT
    @Path("{path: .*}")
    @Consumes(MediaType.WILDCARD)
    public Response put(@PathParam("label") String label, @Context UriInfo uri, @Context HttpHeaders headers,
                        byte[] body) {
        return handle(label, "PUT", uri, headers, body);
    }

    @PATCH
    @Path("{path: .*}")
    @Consumes(MediaType.WILDCARD)
    public Response patch(@PathParam("label") String label, @Context UriInfo uri, @Context HttpHeaders headers,
                          byte[] body) {
        return handle(label, "PATCH", uri, headers, body);
    }

    private Response handle(String label, String method, UriInfo uri, HttpHeaders headers, byte[] requestBody) {
        byte[] body = requestBody != null ? requestBody : new byte[0];
        Optional<StoredGateway> found = service.gatewayByLabel(label);
        if (found.isEmpty()) {
            return error(404, "Not Found");
        }
        StoredGateway gateway = found.get();
        // An API client does not sign its requests: they run as the gateway's owner, in its region.
        requestContext.setTenancyId(gateway.getTenancyId());
        requestContext.setRegion(gateway.getRegion());

        String rawPath = uri.getRequestUri().getRawPath().substring((ApiGatewayHostFilter.ROOT + label).length());
        String path = rawPath.isEmpty() ? "/" : rawPath;
        Optional<StoredDeployment> deployment = service.activeDeployments(gateway).stream()
                .filter(candidate -> underPrefix(path, candidate.getPathPrefix()))
                .max(Comparator.comparingInt(candidate -> candidate.getPathPrefix().length()));
        if (deployment.isEmpty()) {
            return error(404, "Not Found");
        }
        String routePath = path.substring(trimmed(deployment.get().getPathPrefix()).length());
        DeploymentSpec spec = DeploymentSpec.stored(deployment.get().getSpecification());
        String origin = headers.getHeaderString(ORIGIN);

        String requestedMethod = headers.getHeaderString("Access-Control-Request-Method");
        if ("OPTIONS".equals(method) && origin != null && requestedMethod != null) {
            Optional<DeploymentSpec.Match> target = spec.match(routePath,
                    requestedMethod.trim().toUpperCase(Locale.ROOT));
            Map<String, Object> cors = spec.corsFor(target.map(DeploymentSpec.Match::route).orElse(null));
            if (cors != null) {
                return preflight(cors, origin, headers);
            }
        }
        Optional<DeploymentSpec.Match> match = spec.match(routePath, method);
        if (match.isEmpty()) {
            return spec.matchPath(routePath).isPresent() ? error(405, "Method Not Allowed") : error(404, "Not Found");
        }
        ContextTables tables = new ContextTables(match.get().pathParams(), uri.getRequestUri().getRawQuery(), headers,
                headers.getHeaderString(HttpHeaders.HOST), body, Map.of());
        String deploymentId = deployment.get().getId();
        Response.ResponseBuilder response = rateLimiter.refuse(deploymentId, spec.rateLimit(), http)
                .orElseGet(() -> answer(deploymentId, spec, match.get().route(), method, uri, tables));
        Map<String, Object> cors = spec.corsFor(match.get().route());
        if (cors != null) {
            // The gateway's policy decides CORS: the backend's own headers would bypass or contradict it.
            for (String name : BACKEND_CORS_HEADERS) {
                response.header(name, null);
            }
        }
        if (cors != null && origin != null && allowsOrigin(cors, origin)) {
            response.header("Access-Control-Allow-Origin", allowOrigin(cors, origin));
            String exposed = joined(cors.get("exposedHeaders"));
            if (!exposed.isEmpty()) {
                response.header("Access-Control-Expose-Headers", exposed);
            }
            if (Boolean.TRUE.equals(cors.get("isAllowCredentialsEnabled"))) {
                response.header("Access-Control-Allow-Credentials", "true");
            }
            response.header("Vary", ORIGIN);
        }
        return response.build();
    }

    /** What the backend answers to an authorized and valid request, else the refusal. */
    private Response.ResponseBuilder answer(String deploymentId, DeploymentSpec spec, DeploymentSpec.Route route,
                                            String method, UriInfo uri, ContextTables tables) {
        ApiGatewayAuthenticator.Decision decision = authenticator.decide(deploymentId, spec, route, tables,
                requestUrl(uri, tables, tables.rawQuery()));
        if (!decision.allowed()) {
            return decision.denial();
        }
        ContextTables authorized = decision.principal() == null ? tables
                : tables.withAuth(decision.principal().auth());
        RoutePolicies policies = route.policies();
        return policies.validation().refuse(tables.headers(), tables.queryParameters().keySet(), tables.body())
                .orElseGet(() -> policies.responseHeaders()
                        .apply(dispatch(route, method, uri, authorized), authorized));
    }

    private Response.ResponseBuilder dispatch(DeploymentSpec.Route route, String method, UriInfo uri,
                                              ContextTables tables) {
        Map<String, Object> backend = route.backend();
        String query = tables.transformedQuery(route.policies().queryParameters());
        Map<String, List<String>> headers = route.policies().requestHeaders().apply(
                ApiGatewayHttpBackend.endToEnd(tables.headers().getRequestHeaders()), tables::substitute);
        return switch (route.backendType()) {
            case DeploymentSpec.STOCK_RESPONSE_BACKEND -> stockResponse(backend);
            case DeploymentSpec.HTTP_BACKEND -> httpBackend(backend, tables, method, query, headers);
            case DeploymentSpec.ORACLE_FUNCTIONS_BACKEND ->
                    function(backend, method, requestUrl(uri, tables, query), headers, tables.body());
            default -> errorBuilder(501, "floci-oci does not route " + route.backendType() + " backends");
        };
    }

    private static Response.ResponseBuilder stockResponse(Map<String, Object> backend) {
        Response.ResponseBuilder response = Response.status((Integer) backend.get("status"));
        if (backend.get("headers") instanceof List<?> stockHeaders) {
            for (Object item : stockHeaders) {
                if (item instanceof Map<?, ?> header && header.get("name") instanceof String name) {
                    response.header(name, header.get("value"));
                }
            }
        }
        if (backend.get("body") instanceof String text) {
            response.entity(text.getBytes(StandardCharsets.UTF_8));
        }
        return response;
    }

    private Response.ResponseBuilder httpBackend(Map<String, Object> backend, ContextTables tables,
                                                 String method, String query, Map<String, List<String>> headers) {
        String url = tables.substitute((String) backend.get("url"));
        if (query != null && !query.isEmpty()) {
            url = url + (url.contains("?") ? "&" : "?") + query;
        }
        ApiGatewayHttpBackend.Outcome outcome = httpBackend.invoke(url, method, headers, tables.body(), backend);
        if (outcome.headers().isEmpty() && outcome.body().length == 0 && outcome.status() >= 502) {
            return errorBuilder(outcome.status(), outcome.status() == 504 ? "Gateway Timeout" : "Bad Gateway");
        }
        return relay(outcome.status(), outcome.headers(), outcome.body());
    }

    private Response.ResponseBuilder function(Map<String, Object> backend, String method, String requestUrl,
                                              Map<String, List<String>> headers, byte[] body) {
        String functionId = (String) backend.get("functionId");
        if (!functions.isResolvable()) {
            LOG.warnv("API Gateway cannot invoke function {0}: the Functions service is disabled", functionId);
            return errorBuilder(502, "Bad Gateway");
        }
        try {
            FunctionInvoker.HttpResult result = functions.get().invokeHttp(functionId, method, requestUrl,
                    headers, body);
            return relay(result.status(), result.headers(), result.body());
        } catch (OciException e) {
            LOG.warnv("API Gateway could not invoke function {0}: {1}", functionId, e.getMessage());
            return errorBuilder(502, "Bad Gateway");
        }
    }

    private static Response.ResponseBuilder relay(int status, Map<String, List<String>> headers, byte[] body) {
        Response.ResponseBuilder response = Response.status(status);
        ApiGatewayHttpBackend.endToEnd(headers)
                .forEach((name, values) -> values.forEach(value -> response.header(name, value)));
        if (body.length > 0) {
            response.entity(body);
        }
        return response;
    }

    /** The URL the client called, with {@code query}: its scheme, its Host and the path before the rewrite. */
    private static String requestUrl(UriInfo uri, ContextTables tables, String query) {
        URI request = uri.getRequestUri();
        String label = uri.getPathParameters().getFirst("label");
        String path = request.getRawPath().substring((ApiGatewayHostFilter.ROOT + label).length());
        return request.getScheme() + "://" + tables.host()
                + (path.isEmpty() ? "/" : path) + (query == null || query.isEmpty() ? "" : "?" + query);
    }

    private static Response preflight(Map<String, Object> cors, String origin, HttpHeaders headers) {
        Response.ResponseBuilder response = Response.noContent();
        if (!allowsOrigin(cors, origin)) {
            return response.build();
        }
        response.header("Access-Control-Allow-Origin", allowOrigin(cors, origin));
        String methods = joined(cors.get("allowedMethods"));
        response.header("Access-Control-Allow-Methods", methods.equals("*") || methods.isEmpty()
                ? headers.getHeaderString("Access-Control-Request-Method") : methods);
        String allowedHeaders = joined(cors.get("allowedHeaders"));
        String requested = headers.getHeaderString("Access-Control-Request-Headers");
        if (allowedHeaders.equals("*") && requested != null) {
            response.header("Access-Control-Allow-Headers", requested);
        } else if (!allowedHeaders.isEmpty() && !allowedHeaders.equals("*")) {
            response.header("Access-Control-Allow-Headers", allowedHeaders);
        }
        if (cors.get("maxAgeInSeconds") instanceof Number maxAge) {
            response.header("Access-Control-Max-Age", maxAge.intValue());
        }
        if (Boolean.TRUE.equals(cors.get("isAllowCredentialsEnabled"))) {
            response.header("Access-Control-Allow-Credentials", "true");
        }
        response.header("Vary", ORIGIN);
        return response.build();
    }

    /** An entry of {@code allowedOrigins} is an exact origin, {@code *}, or a pattern with {@code *} (inferred). */
    private static boolean allowsOrigin(Map<String, Object> cors, String origin) {
        if (!(cors.get("allowedOrigins") instanceof List<?> allowed)) {
            return false;
        }
        return allowed.stream().anyMatch(entry -> entry instanceof String pattern
                && (pattern.equalsIgnoreCase(origin) || Wildcards.matches(origin.toLowerCase(Locale.ROOT),
                pattern.toLowerCase(Locale.ROOT))));
    }

    /** {@code *} only when every origin is allowed and credentials are not, else the caller's origin. */
    private static String allowOrigin(Map<String, Object> cors, String origin) {
        boolean anyOrigin = cors.get("allowedOrigins") instanceof List<?> allowed && allowed.contains("*");
        return anyOrigin && !Boolean.TRUE.equals(cors.get("isAllowCredentialsEnabled")) ? "*" : origin;
    }

    private static String joined(Object values) {
        if (!(values instanceof List<?> list)) {
            return "";
        }
        return String.join(", ", list.stream().map(String::valueOf).toList());
    }

    private static boolean underPrefix(String path, String pathPrefix) {
        String prefix = trimmed(pathPrefix);
        return prefix.isEmpty() || path.equals(prefix) || path.startsWith(prefix + "/");
    }

    /** The prefix without a trailing slash, so {@code /} and {@code /v1/} match like {@code ""} and {@code /v1}. */
    private static String trimmed(String pathPrefix) {
        return pathPrefix.endsWith("/") ? pathPrefix.substring(0, pathPrefix.length() - 1) : pathPrefix;
    }

    private static Response error(int status, String message) {
        return errorBuilder(status, message).build();
    }

    static Response.ResponseBuilder errorBuilder(int status, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", status);
        body.put("message", message);
        return Response.status(status).type(MediaType.APPLICATION_JSON).entity(body);
    }
}
