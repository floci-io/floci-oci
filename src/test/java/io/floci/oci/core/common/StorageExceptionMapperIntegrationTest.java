package io.floci.oci.core.common;

import io.floci.core.storage.StorageException;
import io.floci.oci.services.queue.QueueService;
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
class StorageExceptionMapperIntegrationTest {

    private static final String QUEUE_ID = "ocid1.queue.oc1.iad.storagefailure";

    @InjectMock
    QueueService queueService;

    @Test
    void aStoreThatCannotBeReadAnswersInternalServerErrorInTheOciShape() {
        Mockito.when(queueService.getQueue(QUEUE_ID)).thenThrow(new StorageException(
                "Failed to persist data to /data/queue/queues.json", new IOException("No space left on device")));

        given()
            .when().get("/20210201/queues/" + QUEUE_ID)
            .then()
                .statusCode(500)
                .header("opc-request-id", notNullValue())
                .body("code", equalTo("InternalServerError"))
                .body("message", equalTo("Internal server error."))
                .body(not(containsString("/data/queue")));
    }
}
