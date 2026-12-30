package io.floci.oci.lifecycle;

import io.floci.core.storage.StorageFactory;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A reset right after a start on the data of an earlier run. */
@QuarkusTest
@TestProfile(StateResetPersistentIntegrationTest.SavedData.class)
class StateResetPersistentIntegrationTest {

    private static final String TENANCY = "ocid1.tenancy.oc1..flocitesttenancy00000000000000000000000000000000000000000";
    private static final String CONFIGURATION = "ocid1.mysqlconfiguration.oc1.iad.saved";
    private static final String CONFIGURATIONS = "mysql-configurations.json";

    public static class SavedData implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            try {
                Path data = Files.createTempDirectory("floci-oci-reset");
                Files.writeString(data.resolve(CONFIGURATIONS), """
                        {"%s:us-ashburn-1/%s": {"id": "%s", "displayName": "saved", "compartmentId": "%s",
                         "shapeName": "MySQL.2", "options": [], "variables": {}, "lifecycleState": "ACTIVE"}}
                        """.formatted(TENANCY, CONFIGURATION, CONFIGURATION, TENANCY));
                return Map.of("floci-oci.storage.mode", "persistent", "floci-oci.storage.persistent-path", data.toString());
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    @Inject
    StorageFactory storageFactory;

    @Test
    void resetClearsServicesNotUsedSinceTheStart() throws IOException {
        Path otherLock = Files.createFile(storageFactory.dataPath().resolve(".floci-gcp.lock"));
        String compartment = given().contentType("application/json")
                .body(Map.of("compartmentId", TENANCY, "name", "kept", "description", "d"))
                .post("/20160918/compartments").then().statusCode(200).extract().path("id");
        given().post("/_floci/state/reset").then().statusCode(500);
        given().get("/20160918/compartments/{id}", compartment).then().statusCode(200);
        Files.delete(otherLock);

        assertTrue(Files.exists(storageFactory.dataPath().resolve(CONFIGURATIONS)));
        given().post("/_floci/state/reset").then().statusCode(200).body("status", equalTo("OK"));
        given().get("/20160918/compartments/{id}", compartment).then().statusCode(404);
        given().queryParam("compartmentId", TENANCY).queryParam("type", "CUSTOM")
                .get("/20190415/configurations").then().statusCode(200).body("$", hasSize(0));
    }
}
