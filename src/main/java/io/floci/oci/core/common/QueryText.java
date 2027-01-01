package io.floci.oci.core.common;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;

/** The names and values of a URL's query string. */
public final class QueryText {

    private QueryText() {
    }

    /** {@code text} with its percent escapes and {@code +} decoded, or as it is when an escape is malformed. */
    public static String decode(String text) {
        try {
            return URLDecoder.decode(text, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return text;
        }
    }
}
