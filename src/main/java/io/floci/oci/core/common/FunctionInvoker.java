package io.floci.oci.core.common;

import java.util.List;
import java.util.Map;

/**
 * Invokes an OCI function with an HTTP request context, the way a service that fronts a function
 * (API Gateway) calls it, so that service does not depend on the Functions service. The request
 * and the function's answer travel in Fn Project's HTTP trigger encoding:
 * {@code Fn-Http-Method}, {@code Fn-Http-Request-Url} and {@code Fn-Http-H-*} on the way in,
 * {@code Fn-Http-Status} and {@code Fn-Http-H-*} on the way back
 * (local/oracle/fn/api/server/runner_httptrigger.go).
 */
public interface FunctionInvoker {

    /**
     * The function's HTTP answer, already decoded: its status, the headers it set and its body.
     *
     * @param headers header names as the function wrote them, each with its values
     */
    record HttpResult(int status, Map<String, List<String>> headers, byte[] body) {
    }

    /**
     * Invokes {@code functionId} in the caller's tenancy and region.
     *
     * @param method     the method of the request the function answers
     * @param requestUrl the URL the client called
     * @param headers    the client's request headers, hop-by-hop headers already removed
     * @param body       the request body, empty when there is none
     * @throws OciException when the function does not exist or its invocation fails
     */
    HttpResult invokeHttp(String functionId, String method, String requestUrl, Map<String, List<String>> headers,
                          byte[] body);
}
