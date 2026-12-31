package io.floci.oci.services.apigateway;

import java.util.Map;

/** The policies of a route the data plane applies around its backend, once the caller is authorized. */
record RoutePolicies(RequestValidation validation, Transformation requestHeaders, Transformation queryParameters,
                     Transformation responseHeaders) {

    static final RoutePolicies NONE = parse(null, null, "");

    /**
     * @param requestPolicies  the route's {@code requestPolicies}, or null
     * @param responsePolicies the route's {@code responsePolicies}, or null
     * @param name             the path of the route in the specification, for the errors
     */
    static RoutePolicies parse(Map<String, Object> requestPolicies, Map<String, Object> responsePolicies, String name) {
        Map<String, Object> request = requestPolicies == null ? Map.of() : requestPolicies;
        Map<String, Object> response = responsePolicies == null ? Map.of() : responsePolicies;
        return new RoutePolicies(
                RequestValidation.parse(request, name + ".requestPolicies"),
                Transformation.requestHeaders(request.get("headerTransformations"),
                        name + ".requestPolicies.headerTransformations"),
                Transformation.queryParameters(request.get("queryParameterTransformations"),
                        name + ".requestPolicies.queryParameterTransformations"),
                Transformation.responseHeaders(response.get("headerTransformations"),
                        name + ".responsePolicies.headerTransformations"));
    }
}
