package io.floci.oci.services.objectstorage;

import io.floci.oci.core.common.OciException;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

/**
 * The query parameters of GetObject that replace a header of that one response (oci-go-sdk
 * objectstorage/get_object_request_response.go, {@code HttpResponseContentDisposition} and its siblings). A
 * parameter that is absent or empty leaves the header as it is.
 */
public class ResponseHeaderOverrides {

    @QueryParam("httpResponseContentDisposition")
    String contentDisposition;

    @QueryParam("httpResponseCacheControl")
    String cacheControl;

    @QueryParam("httpResponseContentType")
    String contentType;

    @QueryParam("httpResponseContentLanguage")
    String contentLanguage;

    @QueryParam("httpResponseContentEncoding")
    String contentEncoding;

    @QueryParam("httpResponseExpires")
    String expires;

    Response applyTo(Response response) {
        Response.ResponseBuilder builder = Response.fromResponse(response);
        replace(builder, "content-disposition", "httpResponseContentDisposition", contentDisposition);
        replace(builder, "cache-control", "httpResponseCacheControl", cacheControl);
        replace(builder, "content-language", "httpResponseContentLanguage", contentLanguage);
        replace(builder, "content-encoding", "httpResponseContentEncoding", contentEncoding);
        replace(builder, "expires", "httpResponseExpires", expires);
        if (isSet(contentType)) {
            builder.type(mediaType(contentType));
        }
        return builder.build();
    }

    private static void replace(Response.ResponseBuilder builder, String header, String parameter, String value) {
        if (isSet(value)) {
            checkHeaderValue(parameter, value);
            builder.header(header, null).header(header, value);
        }
    }

    /** Vert.x refuses a control character only while it writes the response, and the client then gets no answer. */
    private static void checkHeaderValue(String parameter, String value) {
        if (value.chars().anyMatch(c -> c < ' ' && c != '\t' || c == 0x7f)) {
            throw OciException.invalidParameter("Invalid " + parameter + ": not a valid header value");
        }
    }

    private static MediaType mediaType(String value) {
        checkHeaderValue("httpResponseContentType", value);
        try {
            return MediaType.valueOf(value);
        } catch (IllegalArgumentException e) {
            throw OciException.invalidParameter("Invalid httpResponseContentType: not a media type");
        }
    }

    private static boolean isSet(String value) {
        return value != null && !value.isEmpty();
    }
}
