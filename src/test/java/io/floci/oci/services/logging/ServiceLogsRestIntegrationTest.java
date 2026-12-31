package io.floci.oci.services.logging;

import io.floci.oci.testing.TestCompartments;
import io.floci.oci.testing.TestNetworks;
import io.floci.oci.testing.TestServiceLogs;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static io.floci.oci.testing.TestServiceLogs.data;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The entries Functions (in mock mode) and Object Storage write to the logs that ask for them. */
@QuarkusTest
class ServiceLogsRestIntegrationTest {

    private static final String NS = "floci-test";
    private static final String S3_HOST = NS + ".compat.objectstorage.us-ashburn-1.localhost.floci.io";

    private static String compartment;

    @BeforeEach
    void createTestCompartment() {
        if (compartment == null) {
            compartment = TestCompartments.create("itservicelogs");
        }
    }

    private static String bucket() {
        String name = "logged-" + System.nanoTime();
        given().contentType("application/json").body(Map.of("name", name, "compartmentId", compartment))
            .when().post("/n/" + NS + "/b").then().statusCode(200);
        return name;
    }

    private static List<Object> types(TestServiceLogs log) {
        return log.entries().stream().map(e -> e.get("type")).toList();
    }

    @Test
    void anInvocationWritesItsStartAndEnd() {
        String app = given().contentType("application/json")
                .body(Map.of("compartmentId", compartment, "displayName", "shop",
                        "subnetIds", List.of(TestNetworks.create(compartment).subnetId())))
            .when().post("/20181201/applications").then().statusCode(200).extract().path("id");
        String function = given().contentType("application/json")
                .body(Map.of("applicationId", app, "displayName", "pay", "image", "iad.ocir.io/tenant/pay:1",
                        "memoryInMBs", 128))
            .when().post("/20181201/functions").then().statusCode(200).extract().path("id");
        TestServiceLogs log = TestServiceLogs.create(compartment, "functions", "invoke", app);

        String requestId = given().body("x".getBytes())
            .when().post("/20181201/functions/" + function + "/actions/invoke")
            .then().statusCode(200).extract().header("opc-request-id");

        List<Map<String, Object>> entries = log.entries();
        assertEquals(2, entries.size());
        Map<String, Object> start = entries.getFirst();
        assertEquals("com.oraclecloud.functions.application.functioninvoke", start.get("type"));
        assertEquals("shop", start.get("source"));
        assertEquals("pay", start.get("subject"));
        assertEquals(Map.of("applicationId", app, "functionId", function, "requestId", requestId,
                "opcRequestId", requestId, "message", "Received function invocation request"), data(start));
        assertTrue(((String) data(entries.getLast()).get("message"))
                .matches("Served function invocation request in \\d+\\.\\d+ seconds"));

        log.setEnabled(false);
        given().body("x".getBytes()).when().post("/20181201/functions/" + function + "/actions/invoke")
            .then().statusCode(200);
        assertEquals(2, log.entries().size());
    }

    @Test
    void aBucketsReadsAndWritesGoToTheirOwnLog() {
        String bucket = bucket();
        TestServiceLogs reads = TestServiceLogs.create(compartment, "objectstorage", "read", bucket);
        TestServiceLogs writes = TestServiceLogs.create(compartment, "objectstorage", "write", bucket);
        String object = "/n/" + NS + "/b/" + bucket + "/o/dir/a.txt";

        String requestId = given().header("User-Agent", "it-agent").body("hello".getBytes())
            .when().put(object).then().statusCode(200).extract().header("opc-request-id");
        given().when().get(object).then().statusCode(200);
        given().when().get("/n/" + NS + "/b/" + bucket + "/o").then().statusCode(200);
        given().when().get("/n/" + NS + "/b/" + bucket + "/o/none").then().statusCode(404);
        given().when().delete(object).then().statusCode(204);
        given().when().delete("/n/" + NS + "/b/" + bucket).then().statusCode(204);

        assertEquals(List.of("com.oraclecloud.objectstorage.putobject",
                "com.oraclecloud.objectstorage.deleteobject", "com.oraclecloud.objectstorage.deletebucket"),
                types(writes));
        Map<String, Object> put = writes.entries().getFirst();
        assertEquals(bucket, put.get("source"));
        assertEquals("dir/a.txt", put.get("subject"));
        assertEquals("native", data(put).get("apiType"));
        assertEquals(bucket, data(put).get("bucketName"));
        assertEquals(compartment, data(put).get("compartmentId"));
        assertEquals(false, data(put).get("isPar"));
        assertEquals("Object uploaded.", data(put).get("message"));
        assertEquals(NS, data(put).get("namespaceName"));
        assertEquals("dir/a.txt", data(put).get("objectName"));
        assertEquals(requestId, data(put).get("opcRequestId"));
        assertEquals("PUT", data(put).get("requestAction"));
        assertEquals(object, data(put).get("requestResourcePath"));
        assertEquals(200, data(put).get("statusCode"));
        assertEquals("it-agent", data(put).get("userAgent"));
        assertEquals("127.0.0.1", data(put).get("clientIpAddress"));

        assertEquals(List.of("com.oraclecloud.objectstorage.getobject",
                "com.oraclecloud.objectstorage.listobjects", "com.oraclecloud.objectstorage.getobject"), types(reads));
        Map<String, Object> missing = data(reads.entries().getLast());
        assertEquals(404, missing.get("statusCode"));
        assertEquals("ObjectNotFound", missing.get("errorCode"));
        assertFalse(((String) missing.get("message")).isBlank());
    }

    @Test
    void aRefusedPreAuthenticatedRequestIsLoggedInTheTenancyOfItsBucket() {
        String tenancy = "ocid1.tenancy.oc1..itparlogtenancy";
        String signer = "Signature version=\"1\",keyId=\"" + tenancy
                + "/ocid1.user.oc1..ituser/aa:bb\",algorithm=\"rsa-sha256\",signature=\"x\"";
        String namespace = given().header("Authorization", signer)
            .when().get("/n").then().statusCode(200).extract().as(String.class);
        String bucket = "logged-" + System.nanoTime();
        given().header("Authorization", signer).contentType("application/json")
                .body(Map.of("name", bucket, "compartmentId", tenancy))
            .when().post("/n/" + namespace + "/b").then().statusCode(200);
        TestServiceLogs reads = TestServiceLogs.create(signer, tenancy, "objectstorage", "read", bucket);
        String accessUri = given().header("Authorization", signer).contentType("application/json")
                .body(Map.of("name", "par", "accessType", "ObjectRead", "objectName", "shared.txt",
                        "timeExpires", "2099-01-01T00:00:00Z"))
            .when().post("/n/" + namespace + "/b/" + bucket + "/p").then().statusCode(200).extract().path("accessUri");

        given().when().get(accessUri.replace("shared.txt", "other.txt")).then().statusCode(404);

        Map<String, Object> refused = data(reads.entries().getLast());
        assertEquals(true, refused.get("isPar"));
        assertEquals("other.txt", refused.get("objectName"));
        assertEquals(404, refused.get("statusCode"));
        assertEquals(tenancy, refused.get("tenantId"));
    }

    @Test
    void theS3ApiAndPreAuthenticatedRequestsAreLoggedToo() {
        String bucket = bucket();
        TestServiceLogs reads = TestServiceLogs.create(compartment, "objectstorage", "read", bucket);
        TestServiceLogs writes = TestServiceLogs.create(compartment, "objectstorage", "write", bucket);
        String accessUri = given().contentType("application/json")
                .body(Map.of("name", "par", "accessType", "ObjectWrite", "objectName", "par.txt",
                        "timeExpires", "2099-01-01T00:00:00Z"))
            .when().post("/n/" + NS + "/b/" + bucket + "/p").then().statusCode(200).extract().path("accessUri");

        given().body("x".getBytes()).when().put(accessUri).then().statusCode(200);
        given().header("Host", S3_HOST).when().get("/" + bucket + "/none").then().statusCode(404);

        Map<String, Object> par = data(writes.entries().getLast());
        assertEquals(true, par.get("isPar"));
        assertEquals("par.txt", par.get("objectName"));
        assertEquals("/n/" + NS + "/b/" + bucket + "/o/par.txt", par.get("requestResourcePath"));
        Map<String, Object> s3 = data(reads.entries().getLast());
        assertEquals("s3-compatible", s3.get("apiType"));
        assertEquals("NoSuchKey", s3.get("errorCode"));
        assertEquals("/" + bucket + "/none", s3.get("requestResourcePath"));
        assertEquals("com.oraclecloud.objectstorage.getobject", types(reads).getLast());
    }
}
