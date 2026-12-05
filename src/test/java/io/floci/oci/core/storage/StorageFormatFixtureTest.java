package io.floci.oci.core.storage;

import io.floci.core.storage.HybridStorage;
import io.floci.core.storage.PersistentStorage;
import io.floci.core.storage.StorageBatch;
import io.floci.core.storage.WalDialect;
import io.floci.core.storage.WalFormat;
import io.floci.core.storage.WalStorage;
import io.floci.oci.core.retrytoken.StoredRetryReceipt;
import io.floci.oci.services.objectstorage.model.StoredBucket;
import io.floci.oci.services.oke.model.StoredNodePool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.floci.core.storage.WalFormat.OP_BATCH;
import static io.floci.core.storage.WalFormat.OP_DELETE;
import static io.floci.core.storage.WalFormat.OP_DELETE_BATCH;
import static io.floci.core.storage.WalFormat.OP_MIXED_BATCH;
import static io.floci.core.storage.WalFormat.OP_PUT;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins what floci-oci writes to disk in every persistent storage mode, with files written by the
 * Jackson 2 storage code.
 *
 * <p>The fixtures under {@code storage/} were produced by the {@code StorageFactory} backends with the
 * values built below, under regional keys ({@code <tenancy>:<region>/<key>}):
 * <ul>
 *   <li>{@code wal-retry-receipts-snapshot.json} and {@code wal-retry-receipts.wal}: a
 *       {@link WalStorage} of {@link StoredRetryReceipt}s. {@code receipt-1} and {@code receipt-2} were
 *       put and the store compacted (the snapshot); then {@code receipt-3} was put, {@code receipt-1}
 *       deleted and {@code receipt-2} put again, invalidated (the log, read before compaction).</li>
 *   <li>{@code persistent-buckets.json}: a {@link PersistentStorage} of two {@link StoredBucket}s.</li>
 *   <li>{@code hybrid-node-pools.json}: a {@link HybridStorage} of two {@link StoredNodePool}s.</li>
 * </ul>
 *
 * <p>The records cover an {@link Instant} with and without a fraction, null fields, {@code NON_NULL}
 * omissions, {@code getIs*} boolean names, a {@code @JsonIgnore}d field, a read-only property, and
 * nested maps of strings, numbers and booleans.
 *
 * <p>The fixtures must stay byte for byte. If a change makes these tests fail, it changes the storage
 * format that existing users have on disk; never regenerate the fixtures to make it pass.
 */
class StorageFormatFixtureTest {

    static final String TENANCY = "ocid1.tenancy.oc1..aaaaaaaafixture";
    static final String PARTITION = TenancyAwareStorageBackend.regionalPartition(TENANCY, "us-ashburn-1");

    static final TypeReference<Map<String, StoredRetryReceipt>> RECEIPTS = new TypeReference<>() {};
    static final TypeReference<Map<String, StoredBucket>> BUCKETS = new TypeReference<>() {};
    static final TypeReference<Map<String, StoredNodePool>> NODE_POOLS = new TypeReference<>() {};

    private static final Map<String, String> FIXTURE_SHA256 = Map.of(
            "wal-retry-receipts-snapshot.json", "d9ccd52e3579217ded2dbf801ad7f4a3a6cff1af119cad0606e3151a9c6edca2",
            "wal-retry-receipts.wal", "440c5acb63c3bab7448e0e648aee1aaac79688255af080abcfe0fc46f06594cd",
            "persistent-buckets.json", "25fcebd186ae9f925c8caddb68ef532a17a5c603f436064627333d434f83cef4",
            "hybrid-node-pools.json", "160459f2c47d5f4bdd35b4ceca2b0acf25f569baa54cd4f290dee408c8ebbc36");

    @TempDir
    Path tempDir;

    // --- the fixture values ---

    static StoredRetryReceipt receipt1() {
        Map<String, List<String>> headers = new LinkedHashMap<>();
        headers.put("etag", List.of("etag-1"));
        headers.put("Location", List.of("/n/fixture/b/bucket-1"));
        return new StoredRetryReceipt("fingerprint-1", 200, "application/json", headers,
                "eyJpZCI6Im9jaWQxLmJ1Y2tldC5vYzEuLm9uZSJ9", "ocid1.bucket.oc1..one", false, null,
                Instant.parse("2026-11-30T10:15:30.123456789Z"), Instant.parse("2026-12-01T10:15:30.123456789Z"));
    }

    static StoredRetryReceipt receipt2() {
        Map<String, List<String>> headers = new LinkedHashMap<>();
        headers.put("opc-work-request-id", List.of("ocid1.workrequest.oc1..two"));
        return new StoredRetryReceipt("fingerprint-2", 202, null, headers, null, "ocid1.instance.oc1..two",
                false, "ocid1.workrequest.oc1..delete-two",
                Instant.parse("2026-11-30T11:00:00Z"), Instant.parse("2026-12-01T11:00:00Z"));
    }

    static StoredRetryReceipt receipt2Invalidated() {
        StoredRetryReceipt r = receipt2();
        return new StoredRetryReceipt(r.fingerprint(), r.status(), r.contentType(), r.headers(), r.body(),
                r.createdId(), true, null, r.createdAt(), r.expiresAt());
    }

    static StoredRetryReceipt receipt3() {
        return new StoredRetryReceipt("fingerprint-3", 204, null, new LinkedHashMap<>(), null, null, false, null,
                Instant.parse("2026-11-30T12:30:45.500Z"), Instant.parse("2026-12-01T12:30:45.500Z"));
    }

    static StoredBucket bucket1() {
        StoredBucket bucket = new StoredBucket();
        bucket.setNamespace("fixture");
        bucket.setName("bucket-1");
        bucket.setCompartmentId("ocid1.compartment.oc1..one");
        Map<String, String> metadata = new LinkedHashMap<>();
        metadata.put("owner", "team-a");
        bucket.setMetadata(metadata);
        bucket.setCreatedBy("ocid1.user.oc1..one");
        bucket.setTimeCreated("2026-11-30T10:15:30.123Z");
        bucket.setEtag("etag-bucket-1");
        bucket.setPublicAccessType("NoPublicAccess");
        bucket.setStorageTier("Standard");
        bucket.setObjectEventsEnabled(true);
        bucket.setVersioning("Enabled");
        bucket.setId("ocid1.bucket.oc1..one");
        Map<String, String> freeform = new LinkedHashMap<>();
        freeform.put("env", "dev");
        bucket.setFreeformTags(freeform);
        Map<String, Object> operations = new LinkedHashMap<>();
        operations.put("CostCenter", "42");
        operations.put("Count", 7);
        operations.put("Enabled", true);
        operations.put("Ratio", 1.5);
        Map<String, Map<String, Object>> defined = new LinkedHashMap<>();
        defined.put("Operations", operations);
        bucket.setDefinedTags(defined);
        bucket.setReplicationEnabled(true);
        bucket.setIsReadOnly(true);
        return bucket;
    }

    /** Null fields, which {@code NON_NULL} leaves out of the file. */
    static StoredBucket bucket2() {
        StoredBucket bucket = new StoredBucket();
        bucket.setNamespace("fixture");
        bucket.setName("bucket-2");
        bucket.setCompartmentId("ocid1.compartment.oc1..two");
        bucket.setTimeCreated("2026-11-30T11:00:00Z");
        bucket.setEtag("etag-bucket-2");
        bucket.setId("ocid1.bucket.oc1..two");
        return bucket;
    }

    static StoredNodePool nodePool1() {
        StoredNodePool pool = new StoredNodePool();
        pool.setId("ocid1.nodepool.oc1..one");
        pool.setName("pool-1");
        pool.setCompartmentId("ocid1.compartment.oc1..one");
        pool.setClusterId("ocid1.cluster.oc1..one");
        pool.setKubernetesVersion("v1.31.1");
        pool.setNodeShape("VM.Standard.E4.Flex");
        pool.setQuantityPerSubnet(3);
        pool.setSubnetIds(List.of("ocid1.subnet.oc1..a", "ocid1.subnet.oc1..b"));
        Map<String, Object> placement = new LinkedHashMap<>();
        placement.put("availabilityDomain", "AD-1");
        placement.put("subnetId", "ocid1.subnet.oc1..a");
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("size", 3);
        config.put("isPvEncryptionInTransitEnabled", false);
        config.put("placementConfigs", List.of(placement));
        pool.setNodeConfigDetails(config);
        pool.setLifecycleState("ACTIVE");
        // @JsonIgnore: never written to the file.
        pool.setTimeCreated(Instant.parse("2026-11-30T10:15:30.123456789Z"));
        Map<String, String> freeform = new LinkedHashMap<>();
        freeform.put("env", "dev");
        pool.setFreeformTags(freeform);
        pool.setDefinedTags(new LinkedHashMap<>());
        return pool;
    }

    /** Null fields: written as null, or left out where the field is {@code NON_NULL}. */
    static StoredNodePool nodePool2() {
        StoredNodePool pool = new StoredNodePool();
        pool.setId("ocid1.nodepool.oc1..two");
        pool.setName("pool-2");
        pool.setCompartmentId("ocid1.compartment.oc1..two");
        pool.setClusterId("ocid1.cluster.oc1..one");
        pool.setLifecycleState("CREATING");
        return pool;
    }

    static String key(String logicalKey) {
        return PARTITION + "/" + logicalKey;
    }

    // --- the tests ---

    @Test
    void fixturesAreUnchanged() throws Exception {
        for (Map.Entry<String, String> fixture : FIXTURE_SHA256.entrySet()) {
            assertEquals(fixture.getValue(), sha256(fixtureBytes(fixture.getKey())), fixture.getKey());
        }
    }

    @Test
    void walFixtureHasTheExpectedRecordSequence() throws IOException {
        List<WalRecord> records = parse(fixtureBytes("wal-retry-receipts.wal"));
        assertEquals(List.of(OP_PUT, OP_DELETE, OP_PUT),
                records.stream().map(WalRecord::op).toList());
    }

    @Test
    void snapshotAndWalReplayRebuildTheStore() throws IOException {
        Path snapshot = copyFixture("wal-retry-receipts-snapshot.json");
        Path wal = copyFixture("wal-retry-receipts.wal");
        WalStorage<String, StoredRetryReceipt> storage =
                new WalStorage<>(snapshot, wal, RECEIPTS, 3_600_000, WalDialect.PUT_DELETE);
        try {
            storage.load();
            TenancyAwareStorageBackend<StoredRetryReceipt> receipts =
                    new TenancyAwareStorageBackend<>(storage, () -> PARTITION);

            assertEquals(Set.of(key("receipt-2"), key("receipt-3")), storage.keys());
            assertEquals(Set.of(PARTITION), receipts.tenancies());
            assertEquals(receipt2Invalidated(), receipts.get("receipt-2").orElseThrow());
            assertEquals(receipt3(), receipts.get("receipt-3").orElseThrow());
            assertTrue(receipts.get("receipt-1").isEmpty());
        } finally {
            storage.shutdown();
        }
        // floci-core folds a log without its version 1 header into the snapshot on load and replaces the
        // log with an empty version 1 log; the snapshot keeps its JSON format.
        assertArrayEquals(WalFormat.header(), Files.readAllBytes(wal));
        assertEquals(Set.of(key("receipt-2"), key("receipt-3")),
                WalStorage.readContents(snapshot, tempDir.resolve("none.wal"), RECEIPTS, WalDialect.PUT_DELETE)
                        .keySet());
    }

    @Test
    void snapshotFixtureLoadsTheReceipts() throws IOException {
        Path snapshot = copyFixture("wal-retry-receipts-snapshot.json");
        WalStorage<String, StoredRetryReceipt> storage =
                new WalStorage<>(snapshot, tempDir.resolve("empty.wal"), RECEIPTS, 3_600_000, WalDialect.PUT_DELETE);
        try {
            storage.load();
            assertEquals(Set.of(key("receipt-1"), key("receipt-2")), storage.keys());
            StoredRetryReceipt r1 = storage.get(key("receipt-1")).orElseThrow();
            assertEquals(receipt1(), r1);
            assertEquals(Instant.parse("2026-11-30T10:15:30.123456789Z"), r1.createdAt());
            StoredRetryReceipt r2 = storage.get(key("receipt-2")).orElseThrow();
            assertEquals(receipt2(), r2);
            assertNull(r2.contentType());
            assertNull(r2.body());
        } finally {
            storage.shutdown();
        }
    }

    @Test
    void freshWalRecordsMatchTheFixtureBytes() throws IOException {
        Path wal = tempDir.resolve("fresh.wal");
        WalStorage<String, StoredRetryReceipt> storage =
                new WalStorage<>(tempDir.resolve("fresh-snapshot.json"), wal, RECEIPTS,
                        3_600_000, WalDialect.PUT_DELETE);
        byte[] fresh;
        try {
            storage.load();
            storage.put(key("receipt-3"), receipt3());
            storage.delete(key("receipt-1"));
            storage.put(key("receipt-2"), receipt2Invalidated());
            // Read before shutdown(), which compacts and truncates the WAL.
            fresh = Files.readAllBytes(wal);
        } finally {
            storage.shutdown();
        }
        // A new log starts with floci-core's version 1 header; the PUT and DELETE records after it are the
        // fixture's, byte for byte.
        assertArrayEquals(concat(WalFormat.header(), fixtureBytes("wal-retry-receipts.wal")), fresh);
    }

    /**
     * One batch per call writes floci-core's version 1 batch records (a map of puts, an array of
     * deletes), which replay to the store the fixture's PUT and DELETE records hold.
     */
    @Test
    void applyOneEntryAtATimeWritesTheFixtureBytes() throws IOException {
        Path wal = tempDir.resolve("apply-single.wal");
        WalStorage<String, StoredRetryReceipt> storage =
                new WalStorage<>(tempDir.resolve("apply-single-snapshot.json"), wal, RECEIPTS,
                        3_600_000, WalDialect.PUT_DELETE);
        byte[] fresh;
        try {
            storage.load();
            storage.apply(StorageBatch.puts(Map.of(key("receipt-3"), receipt3())));
            storage.apply(StorageBatch.deletes(List.of(key("receipt-1"))));
            storage.apply(StorageBatch.of(Map.of(key("receipt-2"), receipt2Invalidated()), List.of()));
            fresh = Files.readAllBytes(wal);
        } finally {
            storage.shutdown();
        }
        assertEquals(List.of(OP_BATCH, OP_DELETE_BATCH, OP_BATCH), v1Ops(fresh));
        assertReplaysLikeTheFixture(fresh);
    }

    /**
     * A combined batch writes one floci-core version 1 mixed batch record, which replays to the store
     * the fixture's PUT and DELETE records hold.
     */
    @Test
    void combinedApplyWritesTheFixtureRecordsDeletesFirst() throws IOException {
        Path wal = tempDir.resolve("apply-combined.wal");
        WalStorage<String, StoredRetryReceipt> storage =
                new WalStorage<>(tempDir.resolve("apply-combined-snapshot.json"), wal, RECEIPTS,
                        3_600_000, WalDialect.PUT_DELETE);
        byte[] fresh;
        try {
            storage.load();
            Map<String, StoredRetryReceipt> puts = new LinkedHashMap<>();
            puts.put(key("receipt-3"), receipt3());
            puts.put(key("receipt-2"), receipt2Invalidated());
            storage.apply(StorageBatch.of(puts, List.of(key("receipt-1"))));
            fresh = Files.readAllBytes(wal);
        } finally {
            storage.shutdown();
        }

        assertEquals(List.of(OP_MIXED_BATCH), v1Ops(fresh));
        assertReplaysLikeTheFixture(fresh);
    }

    @Test
    void freshSnapshotMatchesTheFixtureBytes() throws IOException {
        Path snapshot = tempDir.resolve("fresh-snapshot.json");
        WalStorage<String, StoredRetryReceipt> storage =
                new WalStorage<>(snapshot, tempDir.resolve("fresh.wal"), RECEIPTS, 3_600_000, WalDialect.PUT_DELETE);
        try {
            storage.load();
            storage.put(key("receipt-1"), receipt1());
            storage.put(key("receipt-2"), receipt2());
            storage.flush();
        } finally {
            storage.shutdown();
        }
        assertSameText("wal-retry-receipts-snapshot.json", snapshot);
    }

    @Test
    void persistentFixtureLoadsTheBuckets() throws IOException {
        Path file = copyFixture("persistent-buckets.json");
        PersistentStorage<String, StoredBucket> storage = new PersistentStorage<>(file, BUCKETS);
        storage.load();

        assertEquals(Set.of(key("bucket-1"), key("bucket-2")), storage.keys());
        assertBucket(bucket1(), storage.get(key("bucket-1")).orElseThrow());
        StoredBucket b2 = storage.get(key("bucket-2")).orElseThrow();
        assertBucket(bucket2(), b2);
        assertNull(b2.getObjectEventsEnabled());
        assertNull(b2.getDefinedTags());
        assertFalse(b2.getIsReadOnly());
    }

    @Test
    void freshPersistentWritesMatchTheFixtureBytes() throws IOException {
        Path file = tempDir.resolve("fresh-buckets.json");
        PersistentStorage<String, StoredBucket> storage = new PersistentStorage<>(file, BUCKETS);
        storage.load();
        storage.put(key("bucket-1"), bucket1());
        storage.put(key("bucket-2"), bucket2());
        storage.flush();
        assertSameText("persistent-buckets.json", file);
    }

    @Test
    void hybridFixtureLoadsTheNodePools() throws IOException {
        Path file = copyFixture("hybrid-node-pools.json");
        HybridStorage<String, StoredNodePool> storage = new HybridStorage<>(file, NODE_POOLS, 3_600_000);
        try {
            storage.load();

            assertEquals(Set.of(key("node-pool-1"), key("node-pool-2")), storage.keys());
            StoredNodePool p1 = storage.get(key("node-pool-1")).orElseThrow();
            assertNodePool(nodePool1(), p1);
            assertNull(p1.getTimeCreated(), "timeCreated is @JsonIgnore'd and never stored");
            StoredNodePool p2 = storage.get(key("node-pool-2")).orElseThrow();
            assertNodePool(nodePool2(), p2);
            assertNull(p2.getSubnetIds());
            assertNull(p2.getKubernetesVersion());
        } finally {
            storage.shutdown();
        }
    }

    @Test
    void freshHybridFlushMatchesTheFixtureBytes() throws IOException {
        Path file = tempDir.resolve("fresh-node-pools.json");
        HybridStorage<String, StoredNodePool> storage = new HybridStorage<>(file, NODE_POOLS, 3_600_000);
        try {
            storage.load();
            storage.put(key("node-pool-1"), nodePool1());
            storage.put(key("node-pool-2"), nodePool2());
            storage.flush();
        } finally {
            storage.shutdown();
        }
        assertSameText("hybrid-node-pools.json", file);
    }

    // --- helpers ---

    /** Replays {@code log} over the fixture snapshot and compares the store with the fixture log's replay. */
    private void assertReplaysLikeTheFixture(byte[] log) throws IOException {
        Path snapshot = copyFixture("wal-retry-receipts-snapshot.json");
        Path written = tempDir.resolve("written.wal");
        Files.write(written, log);
        Path fixtureLog = copyFixture("wal-retry-receipts.wal");
        assertEquals(WalStorage.readContents(snapshot, fixtureLog, RECEIPTS, WalDialect.PUT_DELETE),
                WalStorage.readContents(snapshot, written, RECEIPTS, WalDialect.PUT_DELETE));
    }

    /** The op bytes of a version 1 log's records, after its header. */
    private static List<Byte> v1Ops(byte[] log) throws IOException {
        assertArrayEquals(WalFormat.header(), Arrays.copyOf(log, WalFormat.HEADER_LENGTH), "version 1 header");
        List<Byte> ops = new ArrayList<>();
        try (DataInputStream in = new DataInputStream(
                new ByteArrayInputStream(log, WalFormat.HEADER_LENGTH, log.length - WalFormat.HEADER_LENGTH))) {
            while (in.available() > 0) {
                byte op = in.readByte();
                ops.add(op);
                readFrame(in);
                if (op == OP_PUT) {
                    readFrame(in);
                }
            }
        }
        return ops;
    }

    private static void assertBucket(StoredBucket expected, StoredBucket actual) {
        assertEquals(expected.getNamespace(), actual.getNamespace());
        assertEquals(expected.getName(), actual.getName());
        assertEquals(expected.getCompartmentId(), actual.getCompartmentId());
        assertEquals(expected.getMetadata(), actual.getMetadata());
        assertEquals(expected.getCreatedBy(), actual.getCreatedBy());
        assertEquals(expected.getTimeCreated(), actual.getTimeCreated());
        assertEquals(expected.getEtag(), actual.getEtag());
        assertEquals(expected.getPublicAccessType(), actual.getPublicAccessType());
        assertEquals(expected.getStorageTier(), actual.getStorageTier());
        assertEquals(expected.getObjectEventsEnabled(), actual.getObjectEventsEnabled());
        assertEquals(expected.getVersioning(), actual.getVersioning());
        assertEquals(expected.getId(), actual.getId());
        assertEquals(expected.getFreeformTags(), actual.getFreeformTags());
        assertEquals(expected.getDefinedTags(), actual.getDefinedTags());
        assertEquals(expected.getReplicationEnabled(), actual.getReplicationEnabled());
        assertEquals(expected.getIsReadOnly(), actual.getIsReadOnly());
    }

    private static void assertNodePool(StoredNodePool expected, StoredNodePool actual) {
        assertEquals(expected.getId(), actual.getId());
        assertEquals(expected.getName(), actual.getName());
        assertEquals(expected.getCompartmentId(), actual.getCompartmentId());
        assertEquals(expected.getClusterId(), actual.getClusterId());
        assertEquals(expected.getKubernetesVersion(), actual.getKubernetesVersion());
        assertEquals(expected.getNodeShape(), actual.getNodeShape());
        assertEquals(expected.getQuantityPerSubnet(), actual.getQuantityPerSubnet());
        assertEquals(expected.getSubnetIds(), actual.getSubnetIds());
        assertEquals(expected.getNodeConfigDetails(), actual.getNodeConfigDetails());
        assertEquals(expected.getLifecycleState(), actual.getLifecycleState());
        assertEquals(expected.getFreeformTags(), actual.getFreeformTags());
        assertEquals(expected.getDefinedTags(), actual.getDefinedTags());
    }

    /**
     * Compares a freshly written JSON file with its fixture. The written file starts out missing, so a
     * write that failed (the backends log and swallow write errors) fails here instead of comparing an
     * old file. Line endings are normalised because Jackson's pretty printer uses the platform separator.
     */
    private void assertSameText(String fixture, Path written) throws IOException {
        assertTrue(Files.exists(written), fixture + ": nothing was written to " + written);
        assertEquals(lf(new String(fixtureBytes(fixture), StandardCharsets.UTF_8)),
                lf(Files.readString(written)), fixture + " written with different bytes");
    }

    private static String lf(String text) {
        return text.replace("\r\n", "\n");
    }

    private Path copyFixture(String name) throws IOException {
        Path copy = tempDir.resolve(name);
        Files.write(copy, fixtureBytes(name));
        return copy;
    }

    /** One WAL record: the op byte and, for a put, the key and value frames concatenated. */
    private record WalRecord(byte op, byte[] payload) {}

    private static List<WalRecord> parse(byte[] log) throws IOException {
        List<WalRecord> records = new ArrayList<>();
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(log))) {
            while (in.available() > 0) {
                byte op = in.readByte();
                if (op == OP_PUT) {
                    byte[] key = readFrame(in);
                    byte[] value = readFrame(in);
                    byte[] both = new byte[key.length + value.length];
                    System.arraycopy(key, 0, both, 0, key.length);
                    System.arraycopy(value, 0, both, key.length, value.length);
                    records.add(new WalRecord(op, both));
                } else if (op == OP_DELETE) {
                    records.add(new WalRecord(op, readFrame(in)));
                } else {
                    throw new IOException("Unknown WAL op byte " + op);
                }
            }
        }
        return records;
    }

    private static byte[] concat(byte[]... parts) {
        int total = 0;
        for (byte[] part : parts) {
            total += part.length;
        }
        byte[] all = new byte[total];
        int at = 0;
        for (byte[] part : parts) {
            System.arraycopy(part, 0, all, at, part.length);
            at += part.length;
        }
        return all;
    }

    private static byte[] readFrame(DataInputStream in) throws IOException {
        int length = in.readInt();
        byte[] bytes = in.readNBytes(length);
        if (bytes.length < length) {
            throw new EOFException("Truncated WAL record");
        }
        return bytes;
    }

    private static byte[] fixtureBytes(String name) throws IOException {
        String resource = "/storage/" + name;
        try (InputStream in = StorageFormatFixtureTest.class.getResourceAsStream(resource)) {
            assertNotNull(in, "missing test resource " + resource);
            return in.readAllBytes();
        }
    }

    private static String sha256(byte[] bytes) throws NoSuchAlgorithmException {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
