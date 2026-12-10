package io.floci.oci.core.common;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class S3ErrorResponseTest {

    @Test
    void extraElementsComeAfterTheMessageInOrderAndEscaped() {
        Map<String, String> extra = new LinkedHashMap<>();
        extra.put("HeadersNotSigned", "x-amz-a, x-amz-b");
        extra.put("Detail", "a<b");

        assertEquals("<?xml version=\"1.0\" encoding=\"UTF-8\"?><Error><Code>AccessDenied</Code>"
                        + "<Message>m</Message><HeadersNotSigned>x-amz-a, x-amz-b</HeadersNotSigned>"
                        + "<Detail>a&lt;b</Detail><Resource>/b/k</Resource><RequestId>id</RequestId></Error>",
                S3ErrorResponse.xml("AccessDenied", "m", extra, "/b/k", "id"));
    }

    @Test
    void withoutExtrasTheShapeIsUnchanged() {
        assertEquals("<?xml version=\"1.0\" encoding=\"UTF-8\"?><Error><Code>NoSuchKey</Code>"
                        + "<Message>m</Message><RequestId>id</RequestId></Error>",
                S3ErrorResponse.xml("NoSuchKey", "m", Map.of(), null, "id"));
    }
}
