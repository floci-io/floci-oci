package io.floci.oci.core.common;

import io.floci.core.storage.StorageException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class StorageExceptionMapperTest {

    @Test
    void aStorageFailureIsTheCatalogued500WithoutTheFilePath() {
        StorageException failure = new StorageException("Failed to persist data to /data/secret/queue.json",
                new IOException("No space left on device"));

        Response response = new StorageExceptionMapper().toResponse(failure);

        assertEquals(500, response.getStatus());
        assertEquals(MediaType.APPLICATION_JSON_TYPE, response.getMediaType());
        OciErrorResponse body = (OciErrorResponse) response.getEntity();
        assertEquals("InternalServerError", body.code());
        assertEquals("Internal server error.", body.message());
        assertFalse(body.message().contains("/data"));
        assertFalse(body.message().contains("space"));
    }

    @Test
    void onTheRegistryProtocolAStorageFailureIsADistributionError() {
        Response response = StorageExceptionMapper.render("/v2/ns/repo/manifests/latest");

        assertEquals(500, response.getStatus());
        assertEquals(Map.of("errors", List.of(Map.of("code", "UNKNOWN", "message", "Internal server error."))),
                response.getEntity());
        assertEquals("InternalServerError",
                ((OciErrorResponse) StorageExceptionMapper.render("/20160918/policies").getEntity()).code());
        assertEquals("InternalServerError",
                ((OciErrorResponse) StorageExceptionMapper.render("/v2x").getEntity()).code());
    }
}
