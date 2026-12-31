package io.floci.oci.services.objectstorage;

import io.floci.core.lifecycle.Resettable;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.testing.TestCompartments;
import io.floci.oci.testing.TestRegions;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ExtractableResponse;
import io.restassured.response.Response;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class ObjectStorageRestIntegrationTest {

    private static final String NS = "floci-test";
    private static String compartment;

    @Inject
    EmulatorConfig config;

    @Inject
    Instance<Resettable> resettables;

    @Test
    void stateResetReachesTheService() {
        assertTrue(resettables.stream().anyMatch(ObjectStorageService.class::isInstance));
    }

    private static String uniqueBucket(String prefix) {
        return prefix + "-" + System.nanoTime();
    }

    private void createBucket(String name) {
        given()
            .contentType("application/json")
            .body(Map.of("name", name, "compartmentId", compartment))
            .when().post("/n/" + NS + "/b")
            .then().statusCode(200)
                .header("etag", notNullValue())
                .body("namespace", equalTo(NS))
                .body("versioning", equalTo("Disabled"));
    }

    @Test
    void createBucket_invalidStorageTier_returns400AndCreatesNothing() {
        String bucket = uniqueBucket("tier");
        given()
            .contentType("application/json")
            .body(Map.of("name", bucket, "compartmentId", compartment, "storageTier", "Glacier"))
            .when().post("/n/" + NS + "/b")
            .then().statusCode(400)
                .header("opc-request-id", notNullValue())
                .body("code", equalTo("InvalidStorageTier"))
                .body("message", equalTo("Invalid storageTier 'Glacier'. Supported values are: Standard, Archive"));

        given()
            .when().get("/n/" + NS + "/b/" + bucket)
            .then().statusCode(404)
                .body("code", equalTo("BucketNotFound"));
    }

    @Test
    void createBucket_nonStringOrBlankStorageTier_returns400AndCreatesNothing() {
        for (Object tier : List.of(42, "", List.of("Archive"))) {
            String bucket = uniqueBucket("tiertype");
            given()
                .contentType("application/json")
                .body(Map.of("name", bucket, "compartmentId", compartment, "storageTier", tier))
                .when().post("/n/" + NS + "/b")
                .then().statusCode(400)
                    .body("code", equalTo("InvalidStorageTier"));

            given()
                .when().get("/n/" + NS + "/b/" + bucket)
                .then().statusCode(404);
        }
    }

    @Test
    void createBucket_archiveStorageTier_isEchoed() {
        String bucket = uniqueBucket("archive");
        given()
            .contentType("application/json")
            .body(Map.of("name", bucket, "compartmentId", compartment, "storageTier", "Archive"))
            .when().post("/n/" + NS + "/b")
            .then().statusCode(200)
                .body("storageTier", equalTo("Archive"));

        given()
            .when().get("/n/" + NS + "/b/" + bucket)
            .then().statusCode(200)
                .body("storageTier", equalTo("Archive"));
    }

    @BeforeEach
    void createTestCompartment() {
        if (compartment == null) {
            compartment = TestCompartments.create("ittestcompartment");
        }
    }

    @Test
    void denyPolicyRefusesNothingWhilePolicyEnforcementIsOff() {
        String bucket = uniqueBucket("not-enforced");
        createBucket(bucket);
        String policy = given()
            .contentType("application/json")
            .body(Map.of("compartmentId", config.defaultTenancyId(), "name", "p-" + System.nanoTime(),
                    "description", "d", "statements", List.of("Deny any-user to inspect all-resources in tenancy")))
            .when().post("/20160918/policies")
            .then().statusCode(200)
                .extract().path("id");

        given().when().delete("/n/" + NS + "/b/" + bucket).then().statusCode(204);

        given().when().delete("/20160918/policies/" + policy).then().statusCode(204);
    }

    @Test
    void namespaceEndpoints() {
        given()
            .when().get("/n")
            .then().statusCode(200)
                .header("opc-request-id", notNullValue())
                .body(equalTo("\"" + NS + "\""));

        given()
            .when().get("/n/" + NS)
            .then().statusCode(200)
                .body("namespace", equalTo(NS));
    }

    @Test
    void bucketCrudRoundtrip() {
        String bucket = uniqueBucket("it-bucket");
        createBucket(bucket);

        given()
            .contentType("application/json")
            .body(Map.of("name", bucket, "compartmentId", compartment))
            .when().post("/n/" + NS + "/b")
            .then().statusCode(409)
                .body("code", equalTo("BucketAlreadyExists"));

        given()
            .when().get("/n/" + NS + "/b/" + bucket)
            .then().statusCode(200)
                .header("etag", notNullValue())
                .body("name", equalTo(bucket))
                .body("id", startsWith("ocid1.bucket."));

        given()
            .when().head("/n/" + NS + "/b/" + bucket)
            .then().statusCode(200).header("etag", notNullValue());

        given()
            .queryParam("compartmentId", compartment)
            .when().get("/n/" + NS + "/b")
            .then().statusCode(200)
                .body("find { it.name == '" + bucket + "' }.namespace", equalTo(NS));

        given()
            .when().delete("/n/" + NS + "/b/" + bucket)
            .then().statusCode(204);

        given()
            .when().get("/n/" + NS + "/b/" + bucket)
            .then().statusCode(404)
                .body("code", equalTo("BucketNotFound"));
    }

    @Test
    void objectPutGetHeadDeleteWithMetadataAndRange() {
        String bucket = uniqueBucket("it-objects");
        createBucket(bucket);

        given()
            .contentType("text/plain")
            .header("opc-meta-owner", "integration-test")
            .body("hello object storage")
            .when().put("/n/" + NS + "/b/" + bucket + "/o/greeting.txt")
            .then().statusCode(200)
                .header("etag", notNullValue())
                .header("opc-content-md5", notNullValue());

        given()
            .when().get("/n/" + NS + "/b/" + bucket + "/o/greeting.txt")
            .then().statusCode(200)
                .header("etag", notNullValue())
                .header("opc-meta-owner", equalTo("integration-test"))
                .body(equalTo("hello object storage"));

        given()
            .header("Range", "bytes=0-4")
            .when().get("/n/" + NS + "/b/" + bucket + "/o/greeting.txt")
            .then().statusCode(206)
                .header("content-range", equalTo("bytes 0-4/20"))
                .body(equalTo("hello"));

        given()
            .when().head("/n/" + NS + "/b/" + bucket + "/o/greeting.txt")
            .then().statusCode(200)
                .header("content-length", equalTo("20"))
                .header("etag", notNullValue());

        given()
            .when().delete("/n/" + NS + "/b/" + bucket + "/o/greeting.txt")
            .then().statusCode(204);

        given()
            .when().get("/n/" + NS + "/b/" + bucket + "/o/greeting.txt")
            .then().statusCode(404)
                .body("code", equalTo("ObjectNotFound"));

        given().when().delete("/n/" + NS + "/b/" + bucket).then().statusCode(204);
    }

    private static final Map<String, String> CONTENT_HEADERS = Map.of(
            "Cache-Control", "max-age=3600, public",
            "Content-Disposition", "attachment; filename=\"report.pdf\"",
            "Content-Encoding", "br",
            "Content-Language", "pt-BR");

    private static void assertContentHeaders(String path) {
        given().when().get(path).then().statusCode(200).headers(CONTENT_HEADERS);
        given().when().head(path).then().statusCode(200).headers(CONTENT_HEADERS);
    }

    @Test
    void contentHeadersAreReturnedByGetAndHead() {
        String bucket = uniqueBucket("it-headers");
        createBucket(bucket);
        String objects = "/n/" + NS + "/b/" + bucket + "/o/";

        given().contentType("text/plain").headers(CONTENT_HEADERS).body("pdf")
            .when().put(objects + "report.pdf")
            .then().statusCode(200);
        assertContentHeaders(objects + "report.pdf");
        given().header("Range", "bytes=0-0")
            .when().get(objects + "report.pdf")
            .then().statusCode(206).headers(CONTENT_HEADERS);

        given().contentType("text/plain").body("pdf")
            .when().put(objects + "report.pdf")
            .then().statusCode(200);
        for (String header : CONTENT_HEADERS.keySet()) {
            given().when().head(objects + "report.pdf").then().statusCode(200).header(header, nullValue());
        }
    }

    @Test
    void contentHeadersFollowARenameAndACopy() {
        String bucket = uniqueBucket("it-headers-copy");
        createBucket(bucket);
        String objects = "/n/" + NS + "/b/" + bucket + "/o/";
        given().contentType("text/plain").headers(CONTENT_HEADERS).body("pdf")
            .when().put(objects + "original.pdf")
            .then().statusCode(200);

        given()
            .contentType("application/json")
            .body(Map.of("sourceName", "original.pdf", "newName", "renamed.pdf"))
            .when().post("/n/" + NS + "/b/" + bucket + "/actions/renameObject")
            .then().statusCode(200);
        assertContentHeaders(objects + "renamed.pdf");

        given()
            .contentType("application/json")
            .body(Map.of("sourceObjectName", "renamed.pdf", "destinationRegion", "us-ashburn-1",
                    "destinationNamespace", NS, "destinationBucket", bucket,
                    "destinationObjectName", "copied.pdf"))
            .when().post("/n/" + NS + "/b/" + bucket + "/actions/copyObject")
            .then().statusCode(202);
        assertContentHeaders(objects + "copied.pdf");
    }

    @Test
    void multipartUploadKeepsTheContentHeadersItWasCreatedWith() {
        String bucket = uniqueBucket("it-headers-mp");
        createBucket(bucket);
        String upload = "/n/" + NS + "/b/" + bucket + "/u";
        String uploadId = given()
                .contentType("application/json")
                .body(Map.of("object", "report.pdf",
                        "cacheControl", CONTENT_HEADERS.get("Cache-Control"),
                        "contentDisposition", CONTENT_HEADERS.get("Content-Disposition"),
                        "contentEncoding", CONTENT_HEADERS.get("Content-Encoding"),
                        "contentLanguage", CONTENT_HEADERS.get("Content-Language")))
            .when().post(upload)
            .then().statusCode(200).extract().path("uploadId");
        String etag = given()
                .contentType("application/octet-stream").body("pdf".getBytes())
                .queryParam("uploadId", uploadId).queryParam("uploadPartNum", 1)
            .when().put(upload + "/report.pdf")
            .then().statusCode(200).extract().header("etag");
        given()
            .contentType("application/json")
            .queryParam("uploadId", uploadId)
            .body(Map.of("partsToCommit", List.of(Map.of("partNum", 1, "etag", etag))))
            .when().post(upload + "/report.pdf")
            .then().statusCode(200);

        assertContentHeaders("/n/" + NS + "/b/" + bucket + "/o/report.pdf");
    }

    @Test
    void preauthenticatedRequestWritesAndReadsContentHeaders() {
        String bucket = uniqueBucket("it-headers-par");
        createBucket(bucket);
        String accessUri = given()
                .contentType("application/json")
                .body(Map.of("name", "share", "accessType", "ObjectReadWrite",
                        "timeExpires", "2999-01-01T00:00:00Z", "objectName", "report.pdf"))
            .when().post("/n/" + NS + "/b/" + bucket + "/p")
            .then().statusCode(200).extract().path("accessUri");

        given().contentType("text/plain").headers(CONTENT_HEADERS).body("pdf")
            .when().put(accessUri)
            .then().statusCode(200);
        given().when().get(accessUri).then().statusCode(200).headers(CONTENT_HEADERS);
        assertContentHeaders("/n/" + NS + "/b/" + bucket + "/o/report.pdf");
    }

    private static final Map<String, String> OVERRIDES = Map.of(
            "httpResponseContentDisposition", "attachment; filename=\"other name.pdf\"",
            "httpResponseCacheControl", "no-store",
            "httpResponseContentType", "application/pdf",
            "httpResponseContentLanguage", "es",
            "httpResponseContentEncoding", "identity",
            "httpResponseExpires", "Thu, 01 Dec 2033 16:00:00 GMT");

    private static final Map<String, String> OVERRIDDEN_HEADERS = Map.of(
            "Content-Disposition", "attachment; filename=\"other name.pdf\"",
            "Cache-Control", "no-store",
            "Content-Type", "application/pdf",
            "Content-Language", "es",
            "Content-Encoding", "identity",
            "Expires", "Thu, 01 Dec 2033 16:00:00 GMT");

    @Test
    void getObject_responseHeaderOverrides_replaceTheHeadersOfThatResponse() {
        String bucket = uniqueBucket("it-overrides");
        createBucket(bucket);
        String accessUri = given()
                .contentType("application/json")
                .body(Map.of("name", "share", "accessType", "ObjectRead",
                        "timeExpires", "2999-01-01T00:00:00Z", "objectName", "report.pdf"))
            .when().post("/n/" + NS + "/b/" + bucket + "/p")
            .then().statusCode(200).extract().path("accessUri");
        String object = "/n/" + NS + "/b/" + bucket + "/o/report.pdf";
        given().contentType("text/plain").headers(CONTENT_HEADERS).body("pdf")
            .when().put(object)
            .then().statusCode(200);

        for (String path : List.of(object, accessUri)) {
            Response response = given().queryParams(OVERRIDES).when().get(path);
            response.then().statusCode(200).headers(OVERRIDDEN_HEADERS).body(equalTo("pdf"));
            for (String header : OVERRIDDEN_HEADERS.keySet()) {
                assertEquals(1, response.headers().getValues(header).size(), header);
            }
            given().queryParams(OVERRIDES).header("Range", "bytes=0-0").when().get(path)
                .then().statusCode(206).headers(OVERRIDDEN_HEADERS).body(equalTo("p"));
            given().queryParam("httpResponseCacheControl", "no-store").queryParam("httpResponseContentLanguage", "")
                .when().get(path)
                .then().statusCode(200).header("Cache-Control", "no-store")
                .header("Content-Language", "pt-BR").header("Expires", nullValue());
        }
        assertContentHeaders(object);
    }

    @Test
    void getObject_overrideThatCannotBeAHeader_isRefused() {
        String bucket = uniqueBucket("it-overrides-bad");
        createBucket(bucket);
        String object = "/n/" + NS + "/b/" + bucket + "/o/a.txt";
        given().contentType("text/plain").body("a").when().put(object).then().statusCode(200);

        for (Map<String, String> bad : List.of(Map.of("httpResponseContentDisposition", "a\r\nX-Other: b"),
                Map.of("httpResponseContentType", "nonsense"),
                Map.of("httpResponseContentType", "application/pdf\r"),
                Map.of("httpResponseContentType", "application/pdf\u0000"),
                Map.of("httpResponseContentType", "application/pdf\u007f"))) {
            given().queryParams(bad).when().get(object)
                .then().statusCode(400).body("code", equalTo("InvalidParameter"))
                .header("opc-request-id", notNullValue());
        }
    }

    @Test
    void getObject_range_isSatisfiedRefusedOrMalformed() {
        String bucket = uniqueBucket("it-range");
        createBucket(bucket);
        String objects = "/n/" + NS + "/b/" + bucket + "/o/";
        given().contentType("text/plain").body("ninebytes").when().put(objects + "nine").then().statusCode(200);
        given().contentType("text/plain").body(new byte[0]).when().put(objects + "empty").then().statusCode(200);

        Map<String, String> satisfied = Map.of(
                "bytes=8-8", "bytes 8-8/9",
                "bytes=4-", "bytes 4-8/9",
                "bytes=-4", "bytes 5-8/9",
                "bytes=-20", "bytes 0-8/9",
                "bytes=0-5000000000", "bytes 0-8/9");
        satisfied.forEach((range, contentRange) -> given().header("Range", range).when().get(objects + "nine")
                .then().statusCode(206).header("content-range", equalTo(contentRange)));

        for (String range : List.of("bytes=9-9", "bytes=9-", "bytes=5000000000-", "bytes=-0")) {
            assertRangeRefused(objects + "nine", range, 416, "InvalidRange",
                    "The requested range is not satisfiable: " + range);
        }
        for (String range : List.of("bytes=-1", "bytes=0-", "bytes=0-0")) {
            assertRangeRefused(objects + "empty", range, 416, "InvalidRange",
                    "The requested range is not satisfiable: " + range);
        }
        for (String range : List.of("bytes=5-2", "bytes=-", "bytes=a-b", "bytes=--5", "bytes=0-1,3-4")) {
            assertRangeRefused(objects + "nine", range, 400, "InvalidParameter", "Invalid Range: " + range);
        }

        for (String name : List.of("nine", "empty")) {
            given().when().delete(objects + name).then().statusCode(204);
        }
        given().when().delete("/n/" + NS + "/b/" + bucket).then().statusCode(204);
    }

    private static void assertRangeRefused(String path, String range, int status, String code, String message) {
        given().header("Range", range).when().get(path)
            .then().statusCode(status)
                .header("opc-request-id", notNullValue())
                .header("content-range", nullValue())
                .body("code", equalTo(code))
                .body("message", equalTo(message));
    }

    @Test
    void objectNamesWithSlashesAndListing() {
        String bucket = uniqueBucket("it-list");
        createBucket(bucket);

        for (String name : List.of("logs/2026/01.log", "logs/2026/02.log", "readme.md")) {
            given().contentType("application/octet-stream").body("x".getBytes())
                .when().put("/n/" + NS + "/b/" + bucket + "/o/" + name)
                .then().statusCode(200);
        }

        given()
            .when().get("/n/" + NS + "/b/" + bucket + "/o")
            .then().statusCode(200)
                .body("objects", hasSize(3))
                .body("objects[0].name", equalTo("logs/2026/01.log"))
                .body("objects[0].size", equalTo(1))
                .body("objects[0].md5", notNullValue());

        given()
            .queryParam("delimiter", "/")
            .when().get("/n/" + NS + "/b/" + bucket + "/o")
            .then().statusCode(200)
                .body("objects", hasSize(1))
                .body("prefixes", equalTo(List.of("logs/")));

        given()
            .queryParam("prefix", "logs/")
            .queryParam("limit", 1)
            .when().get("/n/" + NS + "/b/" + bucket + "/o")
            .then().statusCode(200)
                .body("objects", hasSize(1))
                .body("nextStartWith", equalTo("logs/2026/02.log"));

        given()
            .queryParam("startAfter", "logs/2026/01.log")
            .when().get("/n/" + NS + "/b/" + bucket + "/o")
            .then().statusCode(200)
                .header("opc-request-id", notNullValue())
                .body("objects.name", equalTo(List.of("logs/2026/02.log", "readme.md")));

        for (String name : List.of("logs/2026/01.log", "logs/2026/02.log", "readme.md")) {
            given().when().delete("/n/" + NS + "/b/" + bucket + "/o/" + name).then().statusCode(204);
        }
        given().when().delete("/n/" + NS + "/b/" + bucket).then().statusCode(204);
    }

    @Test
    void renameAndCopyActions() {
        String bucket = uniqueBucket("it-actions");
        createBucket(bucket);
        given().contentType("text/plain").body("payload")
            .when().put("/n/" + NS + "/b/" + bucket + "/o/original.txt")
            .then().statusCode(200);

        given()
            .contentType("application/json")
            .body(Map.of("sourceName", "original.txt", "newName", "renamed.txt"))
            .when().post("/n/" + NS + "/b/" + bucket + "/actions/renameObject")
            .then().statusCode(200)
                .header("etag", notNullValue());

        String workRequestId = given()
                .contentType("application/json")
                .body(Map.of("sourceObjectName", "renamed.txt",
                        "destinationRegion", "us-ashburn-1",
                        "destinationNamespace", NS,
                        "destinationBucket", bucket,
                        "destinationObjectName", "copied.txt"))
            .when().post("/n/" + NS + "/b/" + bucket + "/actions/copyObject")
            .then().statusCode(202)
                .header("opc-work-request-id", notNullValue())
                .extract().header("opc-work-request-id");

        // Object Storage exposes work requests unversioned at the root.
        given()
            .when().get("/workRequests/" + workRequestId)
            .then().statusCode(200)
                .body("status", equalTo("COMPLETED"))
                .body("operationType", equalTo("COPY_OBJECT"));

        given()
            .when().get("/n/" + NS + "/b/" + bucket + "/o/copied.txt")
            .then().statusCode(200).body(equalTo("payload"));

        for (String name : List.of("renamed.txt", "copied.txt")) {
            given().when().delete("/n/" + NS + "/b/" + bucket + "/o/" + name).then().statusCode(204);
        }
        given().when().delete("/n/" + NS + "/b/" + bucket).then().statusCode(204);
    }

    @Test
    void batchDeleteObjectsAction() {
        String bucket = uniqueBucket("it-batch-delete");
        createBucket(bucket);
        for (String name : List.of("a.txt", "b.txt", "c.txt")) {
            given().contentType("text/plain").body("payload")
                .when().put("/n/" + NS + "/b/" + bucket + "/o/" + name)
                .then().statusCode(200);
        }

        // Mixed batch: two deletes succeed, a missing object and a stale ifMatch fail per-entry.
        given()
            .contentType("application/json")
            .body(Map.of("objects", List.of(
                    Map.of("objectName", "a.txt"),
                    Map.of("objectName", "b.txt"),
                    Map.of("objectName", "missing.txt"),
                    Map.of("objectName", "c.txt", "ifMatch", "stale-etag"))))
            .when().post("/n/" + NS + "/b/" + bucket + "/actions/batchDeleteObjects")
            .then().statusCode(200)
                .body("deleted.objectName", contains("a.txt", "b.txt"))
                .body("deleted[0].timeLastModified", notNullValue())
                .body("failed.objectName", contains("missing.txt", "c.txt"))
                .body("failed[0].statusCode", equalTo(404))
                .body("failed[1].statusCode", equalTo(412));

        given()
            .when().get("/n/" + NS + "/b/" + bucket + "/o/a.txt")
            .then().statusCode(404);

        // isSkipDeletedResult suppresses the deleted details; failed is omitted when empty.
        given()
            .contentType("application/json")
            .body(Map.of("isSkipDeletedResult", true,
                    "objects", List.of(Map.of("objectName", "c.txt"))))
            .when().post("/n/" + NS + "/b/" + bucket + "/actions/batchDeleteObjects")
            .then().statusCode(200)
                .body("deleted", empty())
                .body("$", not(hasKey("failed")));

        given()
            .contentType("application/json")
            .body(Map.of("objects", List.of()))
            .when().post("/n/" + NS + "/b/" + bucket + "/actions/batchDeleteObjects")
            .then().statusCode(400)
                .body("code", equalTo("MissingParameter"));

        given()
            .contentType("application/json")
            .body(Map.of("objects", List.of(Map.of("objectName", "x.txt"))))
            .when().post("/n/" + NS + "/b/no-such-bucket/actions/batchDeleteObjects")
            .then().statusCode(404)
                .body("code", equalTo("BucketNotFound"));

        given().when().delete("/n/" + NS + "/b/" + bucket).then().statusCode(204);
    }

    @Test
    void multipartUploadRoundtrip() {
        String bucket = uniqueBucket("it-multipart");
        createBucket(bucket);

        String uploadId = given()
                .contentType("application/json")
                .body(Map.of("object", "assembled.bin"))
            .when().post("/n/" + NS + "/b/" + bucket + "/u")
            .then().statusCode(200)
                .body("bucket", equalTo(bucket))
                .body("object", equalTo("assembled.bin"))
                .extract().path("uploadId");

        String etag1 = given()
                .contentType("application/octet-stream").body("hello ".getBytes())
                .queryParam("uploadId", uploadId).queryParam("uploadPartNum", 1)
            .when().put("/n/" + NS + "/b/" + bucket + "/u/assembled.bin")
            .then().statusCode(200)
                .header("opc-content-md5", notNullValue())
                .extract().header("etag");

        String etag2 = given()
                .contentType("application/octet-stream").body("multipart".getBytes())
                .queryParam("uploadId", uploadId).queryParam("uploadPartNum", 2)
            .when().put("/n/" + NS + "/b/" + bucket + "/u/assembled.bin")
            .then().statusCode(200).extract().header("etag");

        given()
            .contentType("application/json")
            .queryParam("uploadId", uploadId)
            .body(Map.of("partsToCommit", List.of(
                    Map.of("partNum", 1, "etag", etag1),
                    Map.of("partNum", 2, "etag", etag2))))
            .when().post("/n/" + NS + "/b/" + bucket + "/u/assembled.bin")
            .then().statusCode(200)
                .header("etag", notNullValue())
                .header("opc-multipart-md5", equalTo("aMNH1FXeMAO9uahcKdysYw==-2"));

        given()
            .when().get("/n/" + NS + "/b/" + bucket + "/o/assembled.bin")
            .then().statusCode(200)
                .body(equalTo("hello multipart"))
                .header("opc-multipart-md5", equalTo("aMNH1FXeMAO9uahcKdysYw==-2"))
                .header("content-md5", nullValue());

        given()
            .when().head("/n/" + NS + "/b/" + bucket + "/o/assembled.bin")
            .then().statusCode(200)
                .header("opc-multipart-md5", equalTo("aMNH1FXeMAO9uahcKdysYw==-2"))
                .header("content-md5", nullValue());

        given().contentType("text/plain").body("hello multipart")
            .when().put("/n/" + NS + "/b/" + bucket + "/o/assembled.bin")
            .then().statusCode(200);

        given()
            .when().head("/n/" + NS + "/b/" + bucket + "/o/assembled.bin")
            .then().statusCode(200)
                .header("content-md5", equalTo("b/2jdk+pb3Wctpm9JbEWlA=="))
                .header("opc-multipart-md5", nullValue());

        given().when().delete("/n/" + NS + "/b/" + bucket + "/o/assembled.bin").then().statusCode(204);
        given().when().delete("/n/" + NS + "/b/" + bucket).then().statusCode(204);
    }

    @Test
    void listMultipartUploadParts_pagesByPartNumberAndRefusesAnUnknownUpload() {
        String bucket = uniqueBucket("it-parts");
        createBucket(bucket);
        String path = "/n/" + NS + "/b/" + bucket + "/u/dir/big.bin";
        String uploadId = given().contentType("application/json").body(Map.of("object", "dir/big.bin"))
            .when().post("/n/" + NS + "/b/" + bucket + "/u")
            .then().statusCode(200).extract().path("uploadId");

        given().queryParam("uploadId", uploadId).when().get(path)
            .then().statusCode(200).header("opc-request-id", notNullValue()).body("$", hasSize(0));

        for (int number : List.of(10, 2, 1)) {
            given().contentType("application/octet-stream").body("part".getBytes())
                .queryParam("uploadId", uploadId).queryParam("uploadPartNum", number)
                .when().put(path).then().statusCode(200);
        }
        ExtractableResponse<Response> replaced = given()
                .contentType("application/octet-stream").body("hello ".getBytes())
                .queryParam("uploadId", uploadId).queryParam("uploadPartNum", 1)
            .when().put(path).then().statusCode(200).extract();

        String nextPage = given().queryParam("uploadId", uploadId).queryParam("limit", 2).when().get(path)
            .then().statusCode(200)
                .body("partNumber", equalTo(List.of(1, 2)))
                .body("[0]", equalTo(Map.of("etag", replaced.header("etag"),
                        "md5", replaced.header("opc-content-md5"), "size", 6, "partNumber", 1)))
                .header("opc-next-page", notNullValue())
                .extract().header("opc-next-page");
        given().queryParam("uploadId", uploadId).queryParam("limit", 2).queryParam("page", nextPage)
            .when().get(path)
            .then().statusCode(200)
                .body("partNumber", equalTo(List.of(10)))
                .header("opc-next-page", nullValue());

        given().when().get(path)
            .then().statusCode(400).body("code", equalTo("MissingParameter"));
        given().queryParam("uploadId", "UNKNOWN_UPLOAD_ID").when().get(path)
            .then().statusCode(404)
                .header("opc-request-id", notNullValue())
                .body("code", equalTo("UploadNotFound")).body("message", equalTo("No such upload"));
        given().queryParam("uploadId", uploadId).when().get("/n/" + NS + "/b/" + bucket + "/u/other.bin")
            .then().statusCode(404).body("code", equalTo("UploadNotFound"));

        given().queryParam("uploadId", uploadId).when().delete(path).then().statusCode(204);
        given().queryParam("uploadId", uploadId).when().get(path)
            .then().statusCode(404).body("code", equalTo("UploadNotFound"));
        given().when().delete("/n/" + NS + "/b/" + bucket).then().statusCode(204);
    }

    @Test
    void preauthenticatedRequestGrantsAnonymousAccess() {
        String bucket = uniqueBucket("it-par");
        createBucket(bucket);
        given().contentType("text/plain").body("par-payload")
            .when().put("/n/" + NS + "/b/" + bucket + "/o/shared.txt")
            .then().statusCode(200);

        String accessUri = given()
                .contentType("application/json")
                .body(Map.of("name", "share", "accessType", "ObjectRead",
                        "timeExpires", "2999-01-01T00:00:00Z", "objectName", "shared.txt"))
            .when().post("/n/" + NS + "/b/" + bucket + "/p")
            .then().statusCode(200)
                .body("id", notNullValue())
                .body("accessUri", startsWith("/p/"))
                .extract().path("accessUri");

        // Anonymous data-path read through the PAR.
        given()
            .when().get(accessUri)
            .then().statusCode(200).body(equalTo("par-payload"));

        // A read-only PAR must not allow writes.
        given().contentType("text/plain").body("overwrite")
            .when().put(accessUri)
            .then().statusCode(404);

        String parId = given()
                .when().get("/n/" + NS + "/b/" + bucket + "/p")
                .then().statusCode(200).body("$", hasSize(1))
                .extract().path("[0].id");

        given().when().delete("/n/" + NS + "/b/" + bucket + "/p/" + parId).then().statusCode(204);
        given().when().get(accessUri).then().statusCode(404);

        given().when().delete("/n/" + NS + "/b/" + bucket + "/o/shared.txt").then().statusCode(204);
        given().when().delete("/n/" + NS + "/b/" + bucket).then().statusCode(204);
    }

    @Test
    void preauthenticatedRequestFullPathIsAbsoluteAndOnlyReturnedOnCreate() {
        String bucket = uniqueBucket("it-par-fullpath");
        createBucket(bucket);
        given().contentType("text/plain").body("full-path-payload")
            .when().put("/n/" + NS + "/b/" + bucket + "/o/report.txt")
            .then().statusCode(200);

        Map<String, Object> created = given()
                .contentType("application/json")
                .body(Map.of("name", "share", "accessType", "ObjectRead",
                        "timeExpires", "2999-01-01T00:00:00Z", "objectName", "report.txt"))
            .when().post("/n/" + NS + "/b/" + bucket + "/p")
            .then().statusCode(200)
                .header("opc-request-id", notNullValue())
                .extract().path("$");
        String accessUri = (String) created.get("accessUri");
        String fullPath = (String) created.get("fullPath");
        assertEquals(config.effectiveBaseUrl() + accessUri, fullPath);

        given()
            .when().get(fullPath.substring(config.effectiveBaseUrl().length()))
            .then().statusCode(200).body(equalTo("full-path-payload"));

        String parId = (String) created.get("id");
        given()
            .when().get("/n/" + NS + "/b/" + bucket + "/p/" + parId)
            .then().statusCode(200)
                .body("id", equalTo(parId))
                .body("$", not(hasKey("accessUri")))
                .body("$", not(hasKey("fullPath")));
        given()
            .when().get("/n/" + NS + "/b/" + bucket + "/p")
            .then().statusCode(200)
                .body("$", hasSize(1))
                .body("[0]", not(hasKey("accessUri")))
                .body("[0]", not(hasKey("fullPath")));

        given().when().delete("/n/" + NS + "/b/" + bucket + "/p/" + parId).then().statusCode(204);
        given().when().delete("/n/" + NS + "/b/" + bucket + "/o/report.txt").then().statusCode(204);
        given().when().delete("/n/" + NS + "/b/" + bucket).then().statusCode(204);
    }

    @Test
    void preauthenticatedRequestFullPathUsesTheRegionalHostOfTheRequest() {
        String host = "objectstorage.us-ashburn-1.localhost.floci.io";
        String bucket = uniqueBucket("it-par-host");
        createBucket(bucket);

        String fullPath = given().header("Host", host)
                .contentType("application/json")
                .body(Map.of("name", "uploads", "accessType", "AnyObjectWrite",
                        "timeExpires", "2999-01-01T00:00:00Z"))
            .when().post("/n/" + NS + "/b/" + bucket + "/p")
            .then().statusCode(200)
                .extract().path("fullPath");
        assertTrue(fullPath.startsWith("http://" + host + "/p/"), fullPath);
        assertTrue(fullPath.endsWith("/n/" + NS + "/b/" + bucket + "/o/"), fullPath);

        String parId = given().when().get("/n/" + NS + "/b/" + bucket + "/p")
                .then().statusCode(200).extract().path("[0].id");
        given().when().delete("/n/" + NS + "/b/" + bucket + "/p/" + parId).then().statusCode(204);
        given().when().delete("/n/" + NS + "/b/" + bucket).then().statusCode(204);
    }

    @Test
    void prefixPreauthenticatedRequestGrantsWriteUnderPrefix() {
        String bucket = uniqueBucket("it-par-prefix");
        createBucket(bucket);

        String accessUri = given()
                .contentType("application/json")
                .body(Map.of("name", "uploads", "accessType", "AnyObjectWrite",
                        "timeExpires", "2999-01-01T00:00:00Z", "objectName", "uploads/"))
            .when().post("/n/" + NS + "/b/" + bucket + "/p")
            .then().statusCode(200)
                .body("accessUri", startsWith("/p/"))
                .extract().path("accessUri");

        // A prefix PAR must allow writes to any object name under that prefix.
        given().contentType("text/plain").body("under-prefix")
            .when().put(accessUri + "file.txt")
            .then().statusCode(200);

        given()
            .when().get("/n/" + NS + "/b/" + bucket + "/o/uploads/file.txt")
            .then().statusCode(200).body(equalTo("under-prefix"));

        // Writes outside the granted prefix must still be rejected — same PAR token,
        // an object name that does not start with "uploads/".
        String parBasePath = accessUri.substring(0, accessUri.length() - "uploads/".length());
        given().contentType("text/plain").body("outside-prefix")
            .when().put(parBasePath + "other/file.txt")
            .then().statusCode(404);

        given().when().delete("/n/" + NS + "/b/" + bucket + "/o/uploads/file.txt").then().statusCode(204);
        given().when().delete("/n/" + NS + "/b/" + bucket).then().statusCode(204);
    }

    @Test
    void listRetentionRulesAnswersEmptyCollection() {
        // Terraform's bucket Read calls ListRetentionRules unconditionally — a 404 here
        // makes the provider silently drop the bucket from state.
        String bucket = uniqueBucket("it-retention");
        createBucket(bucket);
        given()
            .when().get("/n/" + NS + "/b/" + bucket + "/retentionRules")
            .then().statusCode(200)
                .body("items", hasSize(0));
        given().when().delete("/n/" + NS + "/b/" + bucket).then().statusCode(204);
    }

    @Test
    void contentMd5MismatchIs400() {
        String bucket = uniqueBucket("it-md5");
        createBucket(bucket);
        given()
            .contentType("application/octet-stream")
            .header("Content-MD5", "bm90LXRoZS1yaWdodC1tZDU=")
            .body("abc".getBytes())
            .when().put("/n/" + NS + "/b/" + bucket + "/o/bad.bin")
            .then().statusCode(400)
                .body("code", equalTo("InvalidParameter"));
        given().when().delete("/n/" + NS + "/b/" + bucket).then().statusCode(204);
    }

    @Test
    void namespaceDefaultsAndBucketCreatorComeFromTheSigningKey() {
        String tenancy = "ocid1.tenancy.oc1..itossigner";
        String user = "ocid1.user.oc1..itossuser";
        String auth = "Signature version=\"1\",keyId=\"" + tenancy + "/" + user + "/aa:bb\","
                + "algorithm=\"rsa-sha256\",headers=\"date (request-target) host\","
                + "signature=\"ZmFrZXNpZ25hdHVyZQ==\"";

        String namespace = given().header("Authorization", auth)
            .when().get("/n")
            .then().statusCode(200)
                .extract().as(String.class);

        given().header("Authorization", auth)
            .when().get("/n/" + namespace)
            .then().statusCode(200)
                .body("defaultS3CompartmentId", equalTo(tenancy))
                .body("defaultSwiftCompartmentId", equalTo(tenancy));

        given().header("Authorization", auth)
                .contentType("application/json")
                .body(Map.of("name", "it-signed-" + System.nanoTime(), "compartmentId", tenancy))
            .when().post("/n/" + namespace + "/b")
            .then().statusCode(200)
                .body("createdBy", equalTo(user));
    }

    @Test
    void unsignedBucketCreatorFallsBackToTheDefaultTenancy() {
        given()
                .contentType("application/json")
                .body(Map.of("name", "it-unsigned-" + System.nanoTime(), "compartmentId", compartment))
            .when().post("/n/" + NS + "/b")
            .then().statusCode(200)
                .body("createdBy", equalTo(config.defaultTenancyId()));
    }

    @Test
    void eachTenancyGetsItsOwnNamespace() {
        String other = "ocid1.tenancy.oc1..itnamespacetenancy";
        String signed = given()
                .header("Authorization", "Signature version=\"1\",keyId=\"" + other
                        + "/ocid1.user.oc1..ituser/aa:bb\",algorithm=\"rsa-sha256\",signature=\"x\"")
            .when().get("/n")
            .then().statusCode(200)
                .header("opc-request-id", notNullValue())
                .extract().as(String.class);
        assertTrue(signed.matches("[a-z0-9]{12}"), signed);

        given().queryParam("compartmentId", other)
            .when().get("/n")
            .then().statusCode(200).body(equalTo("\"" + signed + "\""));

        given()
            .when().get("/n")
            .then().statusCode(200).body(equalTo("\"" + NS + "\""));
    }

    @Test
    void preauthenticatedRequestOfAnotherTenancyIsReachable() {
        String tenancy = "ocid1.tenancy.oc1..itpartenancy";
        String signer = "Signature version=\"1\",keyId=\"" + tenancy
                + "/ocid1.user.oc1..ituser/aa:bb\",algorithm=\"rsa-sha256\",signature=\"x\"";
        String ns = given().header("Authorization", signer)
            .when().get("/n").then().statusCode(200).extract().as(String.class);
        String bucket = uniqueBucket("it-par-tenancy");
        given().header("Authorization", signer).contentType("application/json")
                .body(Map.of("name", bucket, "compartmentId", tenancy))
            .when().post("/n/" + ns + "/b")
            .then().statusCode(200);
        given().header("Authorization", signer).contentType("text/plain").body("tenancy-payload")
            .when().put("/n/" + ns + "/b/" + bucket + "/o/shared.txt")
            .then().statusCode(200);
        String accessUri = given().header("Authorization", signer)
                .contentType("application/json")
                .body(Map.of("name", "share", "accessType", "ObjectRead",
                        "timeExpires", "2999-01-01T00:00:00Z", "objectName", "shared.txt"))
            .when().post("/n/" + ns + "/b/" + bucket + "/p")
            .then().statusCode(200)
                .body("accessUri", startsWith("/p/"))
                .extract().path("accessUri");

        given()
            .when().get(accessUri)
            .then().statusCode(200).body(equalTo("tenancy-payload"));

        given()
            .when().get(accessUri.replace("/n/" + ns + "/", "/n/" + NS + "/"))
            .then().statusCode(404)
                .header("opc-request-id", notNullValue())
                .body("code", equalTo("NotAuthorizedOrNotFound"));
    }

    @Test
    void copyObjectWritesIntoTheDestinationRegion() {
        String phoenix = "objectstorage.us-phoenix-1.oraclecloud.com";
        TestRegions.subscribe("ocid1.tenancy.oc1..flocitesttenancy00000000000000000000000000000000000000000", "PHX");
        String source = uniqueBucket("it-copy-src");
        String target = uniqueBucket("it-copy-dst");
        createBucket(source);
        given().header("Host", phoenix).contentType("application/json")
                .body(Map.of("name", target, "compartmentId", compartment))
            .when().post("/n/" + NS + "/b")
            .then().statusCode(200);
        given().contentType("text/plain").body("cross-region")
            .when().put("/n/" + NS + "/b/" + source + "/o/original.txt")
            .then().statusCode(200);

        String workRequestId = given().contentType("application/json")
                .body(Map.of("sourceObjectName", "original.txt", "destinationRegion", "us-phoenix-1",
                        "destinationNamespace", NS, "destinationBucket", target,
                        "destinationObjectName", "copied.txt"))
            .when().post("/n/" + NS + "/b/" + source + "/actions/copyObject")
            .then().statusCode(202)
                .extract().header("opc-work-request-id");

        given()
            .when().get("/workRequests/" + workRequestId)
            .then().statusCode(200).body("status", equalTo("COMPLETED"));
        given().header("Host", phoenix)
            .when().get("/n/" + NS + "/b/" + target + "/o/copied.txt")
            .then().statusCode(200).body(equalTo("cross-region"));
        given()
            .when().get("/n/" + NS + "/b/" + source + "/o/copied.txt")
            .then().statusCode(404);
    }

    @Test
    void copyObjectRequiresAKnownDestinationRegion() {
        String bucket = uniqueBucket("it-copy-region");
        createBucket(bucket);
        given().contentType("text/plain").body("x")
            .when().put("/n/" + NS + "/b/" + bucket + "/o/o.txt")
            .then().statusCode(200);

        given().contentType("application/json")
                .body(Map.of("sourceObjectName", "o.txt", "destinationNamespace", NS,
                        "destinationBucket", bucket, "destinationObjectName", "c.txt"))
            .when().post("/n/" + NS + "/b/" + bucket + "/actions/copyObject")
            .then().statusCode(400).body("code", equalTo("MissingParameter"));

        given().contentType("application/json")
                .body(Map.of("sourceObjectName", "o.txt", "destinationRegion", "xx-nowhere-1",
                        "destinationNamespace", NS, "destinationBucket", bucket,
                        "destinationObjectName", "c.txt"))
            .when().post("/n/" + NS + "/b/" + bucket + "/actions/copyObject")
            .then().statusCode(400).body("code", equalTo("InvalidParameter"));
    }
}
