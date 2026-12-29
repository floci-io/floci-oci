package io.floci.oci.services.objectstorage;

import io.floci.core.json.CoreJackson;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageException;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.storage.TenancyAwareStorageBackend;
import io.floci.oci.core.workrequest.WorkRequestService;
import io.floci.oci.services.objectstorage.ObjectStorageService.ObjectListing;
import io.floci.oci.services.objectstorage.model.StoredBucket;
import io.floci.oci.services.objectstorage.model.StoredMultipartUpload;
import io.floci.oci.services.objectstorage.model.StoredOsObject;
import io.floci.oci.services.objectstorage.model.StoredPar;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static io.floci.oci.services.objectstorage.ObjectStorageController.batchDeleteItems;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.params.provider.Arguments.argumentSet;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;

class ObjectStorageServiceTest {

    private static final String TENANCY = "ocid1.tenancy.oc1..testtenancy";
    private static final String NS = "floci-test";
    private static final String COMPARTMENT = "ocid1.compartment.oc1..testcompartment";

    private EmulatorConfig config;
    private ObjectStorageService service;
    private WorkRequestService workRequests;

    @BeforeEach
    void setUp() {
        config = mock(EmulatorConfig.class);
        lenient().when(config.defaultTenancyId()).thenReturn(TENANCY);
        lenient().when(config.defaultRealm()).thenReturn("oc1");
        lenient().when(config.defaultRegion()).thenReturn("us-ashburn-1");
        lenient().when(config.defaultNamespace()).thenReturn(NS);
        workRequests = new WorkRequestService(new InMemoryStorage<>(), config);
        service = new ObjectStorageService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), config, workRequests);
    }

    @Test
    void listMultipartUploads_ordersByInstantNotText() {
        InMemoryStorage<String, StoredMultipartUpload> uploads = new InMemoryStorage<>();
        ObjectStorageService seeded = new ObjectStorageService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                uploads, new InMemoryStorage<>(), config, workRequests);
        seeded.createBucket(NS, "ordered", COMPARTMENT, null, null, null, null, null, null, null);
        uploads.put("ordered/later", upload("later", "2026-01-01T00:00:00.001Z"));
        uploads.put("ordered/earlier", upload("earlier", "2026-01-01T00:00:00Z"));
        assertEquals(List.of("earlier", "later"), seeded.listMultipartUploads(NS, "ordered").stream()
                .map(StoredMultipartUpload::getUploadId).toList());
    }

    private static StoredMultipartUpload upload(String uploadId, String timeCreated) {
        StoredMultipartUpload upload = new StoredMultipartUpload();
        upload.setNamespace(NS);
        upload.setBucket("ordered");
        upload.setObject("object-" + uploadId);
        upload.setUploadId(uploadId);
        upload.setTimeCreated(timeCreated);
        return upload;
    }

    @Test
    void createBucket_archiveTier_isStored() {
        StoredBucket b = service.createBucket(NS, "archived", COMPARTMENT, null, null, "Archive",
                null, null, null, null);
        assertEquals("Archive", b.getStorageTier());
    }

    @Test
    void createBucket_unknownOrMiscasedTier_isRejectedBeforeAnythingIsStored() {
        for (String tier : List.of("Glacier", "standard")) {
            OciException e = assertThrows(OciException.class, () -> service.createBucket(NS, "tiered", COMPARTMENT,
                    null, null, tier, null, null, null, null));
            assertEquals(400, e.getHttpStatus());
            assertEquals("InvalidStorageTier", e.getCode());
        }
        assertThrows(OciException.class, () -> service.getBucket(NS, "tiered"));
    }

    private StoredBucket bucket(String name) {
        return service.createBucket(NS, name, COMPARTMENT, null, null, null, null, null, null, null);
    }

    private StoredOsObject put(String bucket, String name, String content) {
        return service.putObject(NS, bucket, name, content.getBytes(StandardCharsets.UTF_8),
                "text/plain", null, null, null, null);
    }

    @Test
    void bucketLifecycle() {
        StoredBucket b = bucket("b1");
        assertEquals(NS, b.getNamespace());
        assertEquals("NoPublicAccess", b.getPublicAccessType());
        assertEquals("Standard", b.getStorageTier());
        assertTrue(b.getId().startsWith("ocid1.bucket.oc1.iad."));
        assertNotNull(b.getEtag());

        assertThrows(OciException.class, () -> bucket("b1"));

        assertEquals(1, service.listBuckets(NS, COMPARTMENT).size());
        service.deleteBucket(NS, "b1", null);
        assertThrows(OciException.class, () -> service.getBucket(NS, "b1"));
    }

    @Test
    void bucketNotFoundUsesBucketNotFoundCode() {
        OciException e = assertThrows(OciException.class, () -> service.getBucket(NS, "missing"));
        assertEquals("BucketNotFound", e.getCode());
        assertEquals(404, e.getHttpStatus());
    }

    @Test
    void updateBucket_thatCannotBeSaved_leavesTheBucketAsItWas() {
        FailingSaves<StoredBucket> buckets = new FailingSaves<>();
        ObjectStorageService failing = new ObjectStorageService(buckets, new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), config, workRequests);
        String etag = failing.createBucket(NS, "kept", COMPARTMENT, Map.of("k", "before"), null, null, null,
                Map.of("tag", "before"), null, null).getEtag();

        buckets.failing = true;
        assertThrows(StorageException.class, () -> failing.updateBucket(NS, "kept", Map.of("k", "after"),
                "ObjectRead", true, Map.of("tag", "after"), null, ObjectVersions.ENABLED, etag));
        buckets.failing = false;

        StoredBucket stored = failing.getBucket(NS, "kept");
        assertEquals(etag, stored.getEtag());
        assertEquals(Map.of("k", "before"), stored.getMetadata());
        assertEquals("NoPublicAccess", stored.getPublicAccessType());
        assertFalse(stored.getObjectEventsEnabled());
        assertEquals(Map.of("tag", "before"), stored.getFreeformTags());
        assertEquals(ObjectVersions.DISABLED, stored.getVersioning());
    }

    @Test
    void uploadPart_thatCannotBeSaved_isNotKept() {
        FailingSaves<StoredMultipartUpload> uploads = new FailingSaves<>();
        ObjectStorageService failing = new ObjectStorageService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                uploads, new InMemoryStorage<>(), config, workRequests);
        failing.createBucket(NS, "mp", COMPARTMENT, null, null, null, null, null, null, null);
        String uploadId = failing.createMultipartUpload(NS, "mp", "big.bin", null, null).getUploadId();

        uploads.failing = true;
        assertThrows(StorageException.class,
                () -> failing.uploadPart(NS, "mp", "big.bin", uploadId, 1, "lost".getBytes()));
        uploads.failing = false;

        assertTrue(failing.getUpload("mp", uploadId, "big.bin").getParts().isEmpty());
    }

    /** A store whose puts fail while {@code failing} is set, keeping the previous value as a failed save does. */
    private static final class FailingSaves<V> extends InMemoryStorage<String, V> {

        boolean failing;

        @Override
        public synchronized void put(String key, V value) {
            if (failing) {
                throw new StorageException("Simulated failed save of " + key);
            }
            super.put(key, value);
        }
    }

    @Test
    void deleteNonEmptyBucketIsBucketNotEmpty() {
        bucket("full");
        put("full", "o1", "data");
        OciException e = assertThrows(OciException.class,
                () -> service.deleteBucket(NS, "full", null));
        assertEquals(409, e.getHttpStatus());
        assertEquals("BucketNotEmpty", e.getCode());
    }

    @Test
    void putGetDeleteObjectWithMd5() {
        bucket("data");
        StoredOsObject o = put("data", "hello.txt", "hello world");
        assertEquals(ObjectStorageService.md5Base64("hello world".getBytes(StandardCharsets.UTF_8)),
                o.getMd5());

        StoredOsObject fetched = service.getObject(NS, "data", "hello.txt");
        assertArrayEquals("hello world".getBytes(StandardCharsets.UTF_8), fetched.getData());

        service.deleteObject(NS, "data", "hello.txt", null, null);
        OciException e = assertThrows(OciException.class,
                () -> service.getObject(NS, "data", "hello.txt"));
        assertEquals("ObjectNotFound", e.getCode());
    }

    public static Stream<Arguments> invalidBatchDeleteItems() {
        return Stream.of(
                argumentSet("invalid objects",
                        new HashMap<String, Object>() {
                            {
                                put("namespaceName", NS);
                                put("bucketName", "data");
                                put("objects", List.of("foo"));
                            }}
                ),
                argumentSet("invalid objects - not a list",
                        new HashMap<String, Object>() {
                            {
                                put("namespaceName", NS);
                                put("bucketName", "data");
                                put("objects", "not a list");
                            }}
                ),
                argumentSet("missing object name",
                        new HashMap<String, Object>() {{
                            put("namespaceName", NS);
                            put("bucketName", "data");
                            put("objects", List.of(
                                    Map.of("objectName", "hello.txt"),
                                    Map.of("name", "world.txt")
                            ));
                        }}
                ),
                argumentSet("invalid ifMatch",
                        new HashMap<String, Object>() {{
                            put("namespaceName", NS);
                            put("bucketName", "data");
                            put("objects", List.of(
                                    Map.of("objectName", "hello.txt", "ifMatch", 2137)
                            ));
                        }}
                )
        );
    }

    @ParameterizedTest
    @MethodSource("invalidBatchDeleteItems")
    @NullAndEmptySource
    void test_batchDeleteItems_with_invalid_list(Map<String, Object> invalidObjects) {
        assertThrows(OciException.class, () -> batchDeleteItems(invalidObjects));
    }

    @Test
    void contentMd5MismatchIsRejected() {
        bucket("md5");
        OciException e = assertThrows(OciException.class,
                () -> service.putObject(NS, "md5", "x", "abc".getBytes(StandardCharsets.UTF_8),
                        null, "bm90LXRoZS1yaWdodC1tZDU=", null, null, null));
        assertEquals(400, e.getHttpStatus());
    }

    @Test
    void putObjectTellsBeforeWriteWhetherItReplacesAndWritesNothingWhenThatThrows() {
        bucket("gate");
        byte[] data = "v1".getBytes(StandardCharsets.UTF_8);
        List<Boolean> replaces = new ArrayList<>();
        service.putObject(NS, "gate", "o", data, null, null, null, null, null, null, replaces::add);
        service.putObject(NS, "gate", "o", data, null, null, null, null, null, null, replaces::add);
        assertEquals(List.of(false, true), replaces);

        assertThrows(IllegalStateException.class, () -> service.putObject(NS, "gate", "new", data, null, null,
                null, null, null, null, ignored -> {
                    throw new IllegalStateException();
                }));
        assertThrows(OciException.class, () -> service.getObject(NS, "gate", "new"));
    }

    @Test
    void ifNoneMatchStarPreventsOverwrite() {
        bucket("cond");
        put("cond", "o", "v1");
        OciException e = assertThrows(OciException.class,
                () -> service.putObject(NS, "cond", "o", "v2".getBytes(StandardCharsets.UTF_8),
                        null, null, null, null, "*"));
        assertEquals(412, e.getHttpStatus());
    }

    @Test
    void listObjectsPrefixDelimiterAndTruncation() {
        bucket("list");
        put("list", "a/1.txt", "x");
        put("list", "a/2.txt", "x");
        put("list", "b/3.txt", "x");
        put("list", "top.txt", "x");

        ObjectListing all = service.listObjects(NS, "list", null, null, null, null, null);
        assertEquals(4, all.objects().size());
        assertNull(all.nextStartWith());

        ObjectListing grouped = service.listObjects(NS, "list", null, null, null, "/", null);
        assertEquals(List.of("a/", "b/"), grouped.prefixes());
        assertEquals(1, grouped.objects().size());
        assertEquals("top.txt", grouped.objects().get(0).getName());

        ObjectListing prefixed = service.listObjects(NS, "list", "a/", null, null, null, null);
        assertEquals(2, prefixed.objects().size());

        ObjectListing truncated = service.listObjects(NS, "list", null, null, null, null, 2);
        assertEquals(2, truncated.objects().size());
        assertEquals("b/3.txt", truncated.nextStartWith());

        ObjectListing resumed = service.listObjects(NS, "list", null, truncated.nextStartWith(), null, null, null);
        assertEquals(2, resumed.objects().size());
    }

    @Test
    void listObjects_startAfter_excludesTheNameItself() {
        bucket("after");
        for (String name : List.of("a", "b", "b/1", "c", "d")) {
            put("after", name, "x");
        }

        ObjectListing page = service.listObjects(NS, "after", null, null, null, "b", null, 2);
        assertEquals(List.of("b/1", "c"), page.objects().stream().map(StoredOsObject::getName).toList());
        assertEquals("d", page.nextStartWith());

        ObjectListing bounded = service.listObjects(NS, "after", null, "a", "d", "b/1", null, null);
        assertEquals(List.of("c"), bounded.objects().stream().map(StoredOsObject::getName).toList());

        assertTrue(service.listObjects(NS, "after", null, null, null, "d", null, null).objects().isEmpty());
    }

    @Test
    void renameObjectMovesData() {
        bucket("mv");
        put("mv", "old", "content");
        StoredOsObject renamed = service.renameObject(NS, "mv", "old", "new", null, null, null);
        assertEquals("new", renamed.getName());
        assertThrows(OciException.class, () -> service.getObject(NS, "mv", "old"));
        assertArrayEquals("content".getBytes(StandardCharsets.UTF_8),
                service.getObject(NS, "mv", "new").getData());
    }

    @Test
    void copyObjectCompletesViaWorkRequest() {
        bucket("src");
        bucket("dst");
        put("src", "o", "payload");
        String workRequestId = service.copyObject(NS, "src", "o", "us-ashburn-1", NS, "dst", "o-copy", null, null);
        assertEquals("COMPLETED", workRequests.get(workRequestId).getStatus());
        assertArrayEquals("payload".getBytes(StandardCharsets.UTF_8),
                service.getObject(NS, "dst", "o-copy").getData());
    }

    @Test
    void multipartUploadAssemblesPartsInOrder() {
        bucket("mp");
        StoredMultipartUpload u = service.createMultipartUpload(NS, "mp", "big.bin", null, null);
        String etag2 = service.uploadPart(NS, "mp", "big.bin", u.getUploadId(), 2, "world".getBytes()).etag();
        String etag1 = service.uploadPart(NS, "mp", "big.bin", u.getUploadId(), 1, "hello ".getBytes()).etag();

        StoredOsObject o = service.commitMultipartUpload(NS, "mp", "big.bin", u.getUploadId(),
                List.of(Map.of("partNum", 2, "etag", etag2), Map.of("partNum", 1, "etag", etag1)));
        assertArrayEquals("hello world".getBytes(StandardCharsets.UTF_8), o.getData());
        assertTrue(service.listMultipartUploads(NS, "mp").isEmpty());
    }

    @Test
    void uploadPart_keepsTheMd5ItAnswers() {
        bucket("mp-part-md5");
        StoredMultipartUpload u = service.createMultipartUpload(NS, "mp-part-md5", "x", null, null);
        String md5 = service.uploadPart(NS, "mp-part-md5", "x", u.getUploadId(), 1, "hello".getBytes()).md5();

        StoredMultipartUpload.Part part = service.getUpload("mp-part-md5", u.getUploadId(), "x").getParts().get(1);
        assertEquals("XUFAKrxLKna5cZ2REBfFkg==", md5);
        assertEquals(md5, part.getMd5());
        part.setMd5("kept");
        assertEquals("kept", ObjectStorageService.partMd5(part));
    }

    @Test
    void partMd5_isComputedForAPartStoredWithoutOne() {
        StoredMultipartUpload.Part part = CoreJackson.jsonMapper().readValue(
                "{\"etag\":\"e\",\"data\":\"aGVsbG8=\"}", StoredMultipartUpload.Part.class);
        assertNull(part.getMd5());
        assertEquals("XUFAKrxLKna5cZ2REBfFkg==", ObjectStorageService.partMd5(part));
    }

    private StoredOsObject commitHelloMultipart(String bucket, String objectName) {
        StoredMultipartUpload u = service.createMultipartUpload(NS, bucket, objectName, null, null);
        String etag2 = service.uploadPart(NS, bucket, objectName, u.getUploadId(), 2, "multipart".getBytes()).etag();
        String etag1 = service.uploadPart(NS, bucket, objectName, u.getUploadId(), 1, "hello ".getBytes()).etag();
        return service.commitMultipartUpload(NS, bucket, objectName, u.getUploadId(),
                List.of(Map.of("partNum", 2, "etag", etag2), Map.of("partNum", 1, "etag", etag1)));
    }

    @Test
    void multipartCommitComputesCompositeMd5InPartOrder() {
        bucket("mp-md5");
        StoredOsObject o = commitHelloMultipart("mp-md5", "x");
        assertEquals("aMNH1FXeMAO9uahcKdysYw==-2", o.getMultipartMd5());
        assertEquals("b/2jdk+pb3Wctpm9JbEWlA==", o.getMd5());
        assertEquals("aMNH1FXeMAO9uahcKdysYw==-2",
                service.getObject(NS, "mp-md5", "x").getMultipartMd5());
    }

    @Test
    void multipartMd5ForSinglePartHasCountOfOne() {
        bucket("mp-one");
        StoredMultipartUpload u = service.createMultipartUpload(NS, "mp-one", "x", null, null);
        String etag = service.uploadPart(NS, "mp-one", "x", u.getUploadId(), 1, "hello ".getBytes()).etag();
        StoredOsObject o = service.commitMultipartUpload(NS, "mp-one", "x", u.getUploadId(),
                List.of(Map.of("partNum", 1, "etag", etag)));
        assertEquals("h13er7duykBB6UN5iMV8xg==-1", o.getMultipartMd5());
    }

    @Test
    void multipartMd5CountsOnlyCommittedParts() {
        bucket("mp-subset");
        StoredMultipartUpload u = service.createMultipartUpload(NS, "mp-subset", "x", null, null);
        String etag1 = service.uploadPart(NS, "mp-subset", "x", u.getUploadId(), 1, "hello ".getBytes()).etag();
        service.uploadPart(NS, "mp-subset", "x", u.getUploadId(), 2, "skipped".getBytes());
        String etag3 = service.uploadPart(NS, "mp-subset", "x", u.getUploadId(), 3, "multipart".getBytes()).etag();
        StoredOsObject o = service.commitMultipartUpload(NS, "mp-subset", "x", u.getUploadId(),
                List.of(Map.of("partNum", 1, "etag", etag1), Map.of("partNum", 3, "etag", etag3)));
        assertEquals("aMNH1FXeMAO9uahcKdysYw==-2", o.getMultipartMd5());
    }

    @Test
    void plainPutClearsMultipartMd5() {
        bucket("mp-over");
        commitHelloMultipart("mp-over", "x");
        assertNull(put("mp-over", "x", "plain").getMultipartMd5());
        assertNull(service.getObject(NS, "mp-over", "x").getMultipartMd5());
    }

    @Test
    void renameAndCopyKeepMultipartMd5() {
        bucket("mp-src");
        bucket("mp-dst");
        commitHelloMultipart("mp-src", "x");
        service.renameObject(NS, "mp-src", "x", "y", null, null, null);
        assertEquals("aMNH1FXeMAO9uahcKdysYw==-2", service.getObject(NS, "mp-src", "y").getMultipartMd5());
        service.copyObject(NS, "mp-src", "y", "us-ashburn-1", NS, "mp-dst", "z", null, null);
        assertEquals("aMNH1FXeMAO9uahcKdysYw==-2", service.getObject(NS, "mp-dst", "z").getMultipartMd5());
    }

    @Test
    void commitWithWrongEtagFails() {
        bucket("mp2");
        StoredMultipartUpload u = service.createMultipartUpload(NS, "mp2", "x", null, null);
        service.uploadPart(NS, "mp2", "x", u.getUploadId(), 1, "data".getBytes());
        assertThrows(OciException.class,
                () -> service.commitMultipartUpload(NS, "mp2", "x", u.getUploadId(),
                        List.of(Map.of("partNum", 1, "etag", "wrong"))));
    }

    @Test
    void abortDiscardsUpload() {
        bucket("mp3");
        StoredMultipartUpload u = service.createMultipartUpload(NS, "mp3", "x", null, null);
        service.abortMultipartUpload(NS, "mp3", "x", u.getUploadId());
        assertThrows(OciException.class,
                () -> service.uploadPart(NS, "mp3", "x", u.getUploadId(), 1, "d".getBytes()));
    }

    @Test
    void parLifecycleAndExpiry() {
        bucket("par");
        put("par", "secret.txt", "s3cret");
        StoredPar par = service.createPar(NS, "par", "read-par", "ObjectRead",
                Instant.now().plusSeconds(3600).toString(), "secret.txt", null);
        assertNotNull(par.getToken());

        StoredPar resolved = service.resolveParToken(par.getToken(), NS).par();
        assertEquals("par", resolved.getBucket());

        assertEquals(1, service.listPars(NS, "par").size());
        service.deletePar(NS, "par", par.getId());
        assertThrows(OciException.class, () -> service.resolveParToken(par.getToken(), NS));
    }

    private StoredPar resolvedPar(String bucket) {
        StoredPar par = service.createPar(NS, bucket, "cached", "ObjectRead",
                Instant.now().plusSeconds(3600).toString(), "secret.txt", null);
        service.resolveParToken(par.getToken(), NS);
        assertEquals(1, service.parOwnerCount());
        return par;
    }

    @Test
    void deleteParForgetsItsOwner() {
        bucket("par-owner");
        StoredPar par = resolvedPar("par-owner");
        service.deletePar(NS, "par-owner", par.getId());
        assertEquals(0, service.parOwnerCount());
    }

    @Test
    void deleteBucketForgetsItsParOwners() {
        bucket("par-bucket");
        resolvedPar("par-bucket");
        service.deleteBucket(NS, "par-bucket", null);
        assertEquals(0, service.parOwnerCount());
    }

    @Test
    void clearForgetsParOwners() {
        bucket("par-clear");
        resolvedPar("par-clear");
        service.clear();
        assertEquals(0, service.parOwnerCount());
    }

    @Test
    void expiredParIsRejected() {
        bucket("par2");
        StoredPar par = service.createPar(NS, "par2", "old", "ObjectRead",
                Instant.now().minusSeconds(60).toString(), null, null);
        OciException e = assertThrows(OciException.class,
                () -> service.resolveParToken(par.getToken(), NS));
        assertEquals(404, e.getHttpStatus());
    }

    @Test
    void namespaceIsConfigured() {
        assertEquals(NS, service.namespace());
        assertEquals(NS, service.namespaceMetadata(NS).get("namespace"));
    }

    @Test
    void eachTenancyHasItsOwnStableNamespace() {
        String other = "ocid1.tenancy.oc1..othertenancy";
        assertEquals(NS, service.namespaceOf(TENANCY));
        String derived = service.namespaceOf(other);
        assertTrue(derived.matches("[a-z0-9]{12}"), derived);
        assertEquals(derived, service.namespaceOf(other));
        assertNotEquals(derived, service.namespaceOf("ocid1.tenancy.oc1..thirdtenancy"));

        assertEquals(NS, service.namespaceFor(null));
        assertEquals(derived, service.namespaceFor(other));
        assertEquals(NS, service.namespaceFor("ocid1.compartment.oc1..somecompartment"));
        assertEquals("InvalidParameter",
                assertThrows(OciException.class, () -> service.namespaceFor("not-an-ocid")).getCode());
    }

    @Test
    void anotherTenancysNamespaceIsNamespaceNotFound() {
        assertDoesNotThrow(() -> service.requireNamespace(NS));
        OciException e = assertThrows(OciException.class, () -> service.requireNamespace("someoneelses"));
        assertEquals(404, e.getHttpStatus());
        assertEquals("NamespaceNotFound", e.getCode());
    }

    @Test
    void migrateSavedNamespacesMovesEachTenancysBucketsAndUploadsToItsOwnNamespace() {
        String other = "ocid1.tenancy.oc1..othertenancy";
        String otherPartition = TenancyAwareStorageBackend.regionalPartition(other, "us-ashburn-1");
        String ownPartition = TenancyAwareStorageBackend.regionalPartition(TENANCY, "us-ashburn-1");
        TenancyAwareStorageBackend<StoredBucket> buckets =
                new TenancyAwareStorageBackend<>(new InMemoryStorage<>(), () -> ownPartition);
        TenancyAwareStorageBackend<StoredMultipartUpload> uploads =
                new TenancyAwareStorageBackend<>(new InMemoryStorage<>(), () -> ownPartition);
        StoredBucket saved = new StoredBucket();
        saved.setName("saved");
        saved.setNamespace(NS);
        buckets.putForTenancy(otherPartition, "saved", saved);
        StoredBucket own = new StoredBucket();
        own.setName("own");
        own.setNamespace(NS);
        buckets.putForTenancy(ownPartition, "own", own);
        StoredMultipartUpload upload = new StoredMultipartUpload();
        upload.setNamespace(NS);
        uploads.putForTenancy(otherPartition, "saved/u-1", upload);
        ObjectStorageService upgraded = new ObjectStorageService(buckets, new InMemoryStorage<>(), uploads,
                new InMemoryStorage<>(), config, workRequests);

        assertEquals(2, upgraded.migrateSavedNamespaces());

        String otherNamespace = upgraded.namespaceOf(other);
        assertNotEquals(NS, otherNamespace);
        assertEquals(otherNamespace, buckets.getForTenancy(otherPartition, "saved").orElseThrow().getNamespace());
        assertEquals(otherNamespace, uploads.getForTenancy(otherPartition, "saved/u-1").orElseThrow().getNamespace());
        assertEquals(NS, buckets.getForTenancy(ownPartition, "own").orElseThrow().getNamespace());
        assertEquals(0, upgraded.migrateSavedNamespaces());
    }
}
