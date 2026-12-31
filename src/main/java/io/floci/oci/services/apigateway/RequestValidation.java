package io.floci.oci.services.apigateway;

import io.floci.oci.core.common.OciException;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The {@code headerValidations}, {@code queryParameterValidations} and {@code bodyValidation} request policies of a
 * route. An ENFORCING one refuses a request that fails it, a PERMISSIVE one only logs the failure. Oracle documents "a
 * 4xx error code": 400 for something missing and 415 for a body of another content type are inferred.
 *
 * @see <a href="https://docs.oracle.com/en-us/iaas/Content/APIGateway/Tasks/apigatewayaddingrequestvalidation.htm">
 *      Adding Request Validation to API deployments</a>
 */
record RequestValidation(Required headers, Required queryParameters, Body body) {

    static final RequestValidation NONE = new RequestValidation(null, null, null);

    private static final Logger LOG = Logger.getLogger(RequestValidation.class);
    private static final String ENFORCING = "ENFORCING";
    private static final String DISABLED = "DISABLED";
    private static final Pattern MEDIA_TYPE = Pattern.compile("[^\\s/]+/[^\\s/]+");
    private static final Set<String> MODES = Set.of(ENFORCING, "PERMISSIVE", DISABLED);

    /** The names a request must carry. */
    record Required(Set<String> names, String mode) {
    }

    /**
     * @param required   whether the body must be there and of one of {@code mediaTypes}; nothing is checked otherwise
     * @param mediaTypes media type ranges in lower case, such as {@code text/*}
     */
    record Body(boolean required, Set<String> mediaTypes, String mode) {
    }

    private record Failure(int status, String message, String reason) {
    }

    static RequestValidation parse(Map<String, Object> requestPolicies, String name) {
        return new RequestValidation(
                required(requestPolicies.get("headerValidations"), "headers", name + ".headerValidations"),
                required(requestPolicies.get("queryParameterValidations"), "parameters",
                        name + ".queryParameterValidations"),
                body(requestPolicies.get("bodyValidation"), name + ".bodyValidation"));
    }

    private static Required required(Object value, String field, String name) {
        Map<String, Object> policy = ApiGatewayRequests.object(value, name);
        if (policy == null) {
            return null;
        }
        Set<String> names = new LinkedHashSet<>();
        List<?> items = ApiGatewayRequests.list(policy.get(field), name + "." + field);
        if (items != null) {
            for (Object raw : items) {
                String itemName = name + "." + field;
                Map<String, Object> item = ApiGatewayRequests.object(raw == null ? "" : raw, itemName);
                if (!(item.get("name") instanceof String required) || required.isBlank()) {
                    throw OciException.missingParameter("Missing required parameter: " + itemName + ".name");
                }
                if (ApiGatewayRequests.flag(item, "required", itemName)) {
                    names.add(required);
                }
            }
        }
        return new Required(names, mode(policy, name));
    }

    private static Body body(Object value, String name) {
        Map<String, Object> policy = ApiGatewayRequests.object(value, name);
        if (policy == null) {
            return null;
        }
        Map<String, Object> content = ApiGatewayRequests.object(policy.get("content"), name + ".content");
        if (content == null) {
            throw OciException.missingParameter("Missing required parameter: " + name + ".content");
        }
        Set<String> mediaTypes = new LinkedHashSet<>();
        content.forEach((mediaType, raw) -> {
            Map<String, Object> validation = ApiGatewayRequests.object(raw, name + ".content." + mediaType);
            if (validation == null || !"NONE".equals(validation.get("validationType"))) {
                throw OciException.invalidParameter(name + ".content." + mediaType + ".validationType must be NONE");
            }
            mediaTypes.add(mediaType.trim().toLowerCase(Locale.ROOT));
        });
        return new Body(ApiGatewayRequests.flag(policy, "required", name), mediaTypes, mode(policy, name));
    }

    private static String mode(Map<String, Object> policy, String name) {
        String mode = policy.get("validationMode") == null ? ENFORCING : String.valueOf(policy.get("validationMode"));
        ApiGatewayRequests.requireEnum(mode, MODES, name + ".validationMode");
        return mode;
    }

    /** The answer to a request that fails an enforced policy; empty when it may go on. */
    Optional<Response.ResponseBuilder> refuse(HttpHeaders requestHeaders, Set<String> requestParameters, byte[] content) {
        Failure failure = null;
        if (headers != null) {
            failure = decide(headers.mode(), missing("header", headers.names(),
                    requestHeaders.getRequestHeaders().keySet()));
        }
        if (failure == null && queryParameters != null) {
            failure = decide(queryParameters.mode(), missing("query parameter", queryParameters.names(),
                    requestParameters));
        }
        if (failure == null && body != null) {
            failure = decide(body.mode(), unacceptable(requestHeaders.getHeaderString(HttpHeaders.CONTENT_TYPE),
                    content));
        }
        return Optional.ofNullable(failure)
                .map(refused -> ApiGatewayDataPlaneResource.errorBuilder(refused.status(), refused.message()));
    }

    /** {@code failure} when it is enforced, else null. */
    private static Failure decide(String mode, Failure failure) {
        if (failure == null || DISABLED.equals(mode)) {
            return null;
        }
        LOG.infov("API Gateway request validation ({0}): {1}", mode, failure.reason());
        return ENFORCING.equals(mode) ? failure : null;
    }

    /** Oracle matches both header and query parameter names without regard to case here. */
    private static Failure missing(String kind, Set<String> required, Set<String> present) {
        return required.stream()
                .filter(name -> present.stream().noneMatch(name::equalsIgnoreCase))
                .findFirst()
                .map(name -> new Failure(400, "Bad Request", "the request has no " + kind + " " + name))
                .orElse(null);
    }

    private Failure unacceptable(String contentType, byte[] content) {
        if (!body.required()) {
            return null;
        }
        if (content.length == 0) {
            return new Failure(400, "Bad Request", "the request has no body");
        }
        String mediaType = contentType == null ? "" : contentType.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
        boolean accepted = MEDIA_TYPE.matcher(mediaType).matches()
                && (body.mediaTypes().contains(mediaType) || body.mediaTypes().contains("*/*")
                || body.mediaTypes().contains(mediaType.substring(0, mediaType.indexOf('/')) + "/*"));
        return accepted ? null : new Failure(415, "Unsupported Media Type",
                "the content type of the body is " + (mediaType.isEmpty() ? "missing" : mediaType));
    }
}
