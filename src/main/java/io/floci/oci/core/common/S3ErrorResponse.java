package io.floci.oci.core.common;

import jakarta.ws.rs.core.Response;

import java.util.Map;
import java.util.UUID;

/**
 * The S3 XML error the Amazon S3 Compatibility API answers with:
 * {@code <Error><Code/><Message/><Resource/><RequestId/></Error>} and an {@code x-amz-request-id}
 * header carrying the same id. Some codes carry extra elements after the message, as S3 does
 * ({@code HeadersNotSigned} on an {@code AccessDenied} for unsigned {@code x-amz-*} headers). Shared by the authentication filter and the S3 resource, so a request
 * refused before it reaches a resource looks exactly like one refused by it.
 */
public final class S3ErrorResponse {

    public static final String CONTENT_TYPE = "application/xml";
    public static final String REQUEST_ID_HEADER = "x-amz-request-id";

    private S3ErrorResponse() {
    }

    public static Response of(int status, String code, String message, String resource) {
        return of(status, code, message, Map.of(), resource);
    }

    /** An error with {@code extra} elements, in their map order, between the message and the resource. */
    public static Response of(int status, String code, String message, Map<String, String> extra,
                              String resource) {
        String requestId = UUID.randomUUID().toString();
        return Response.status(status).type(CONTENT_TYPE)
                .entity(xml(code, message, extra, resource, requestId))
                .header(REQUEST_ID_HEADER, requestId)
                .build();
    }

    static String xml(String code, String message, Map<String, String> extra, String resource, String requestId) {
        StringBuilder out = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?><Error>");
        element(out, "Code", code);
        element(out, "Message", message);
        extra.forEach((name, value) -> element(out, name, value));
        element(out, "Resource", resource);
        element(out, "RequestId", requestId);
        return out.append("</Error>").toString();
    }

    private static void element(StringBuilder out, String name, String value) {
        if (value != null) {
            out.append('<').append(name).append('>').append(escape(value)).append("</").append(name).append('>');
        }
    }

    /** XML text escaping for element content and attribute values. */
    public static String escape(String value) {
        StringBuilder escaped = new StringBuilder(value.length());
        for (char c : value.toCharArray()) {
            switch (c) {
                case '&' -> escaped.append("&amp;");
                case '<' -> escaped.append("&lt;");
                case '>' -> escaped.append("&gt;");
                case '"' -> escaped.append("&quot;");
                case '\'' -> escaped.append("&apos;");
                default -> escaped.append(c);
            }
        }
        return escaped.toString();
    }
}
