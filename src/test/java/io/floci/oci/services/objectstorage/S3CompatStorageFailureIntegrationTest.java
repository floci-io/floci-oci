package io.floci.oci.services.objectstorage;

import io.floci.core.storage.StorageException;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.io.IOException;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;

@QuarkusTest
class S3CompatStorageFailureIntegrationTest {

    @InjectMock
    ObjectStorageService service;

    @Test
    void aStorageFailureIsAnS3InternalErrorWithoutThePathOrCause() {
        StorageException failure = new StorageException("Failed to persist data to /data/objectstorage/buckets.json",
                new IOException("No space left on device"));
        Mockito.when(service.createBucket(Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any(),
                Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any())).thenThrow(failure);

        given()
                .header("Host", "floci-test.compat.objectstorage.us-ashburn-1.localhost.floci.io")
            .when().put("/broken")
            .then()
                .statusCode(500)
                .contentType(containsString("xml"))
                .header("x-amz-request-id", notNullValue())
                .header("opc-request-id", notNullValue())
                .body("Error.Code", equalTo("InternalError"))
                .body("Error.Message", equalTo("Internal server error."))
                .body(not(containsString("/data/objectstorage")))
                .body(not(containsString("No space left")));

        Mockito.verify(service).createBucket(Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any(),
                Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any());
    }
}
