package io.floci.oci.services.nosql;

import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBatch;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.workrequest.WorkRequestService;
import io.floci.oci.services.nosql.NosqlService.QueryOutcome;
import io.floci.oci.services.nosql.NosqlService.RowRead;
import io.floci.oci.services.nosql.model.StoredNosqlRow;
import io.floci.oci.testing.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;

/** INSERT, UPSERT, UPDATE and DELETE through {@link NosqlService#query}. */
class NosqlDmlServiceTest {

    private static final String COMPARTMENT = "ocid1.compartment.oc1..nosqltestcompartment";
    private static final String OTHER = "ocid1.compartment.oc1..nosqlothercompartment";

    /** A row store whose next batch can be made to fail before it changes anything. */
    private static final class FailingStorage extends InMemoryStorage<String, StoredNosqlRow> {
        private boolean failing;

        @Override
        public synchronized void apply(StorageBatch<String, StoredNosqlRow> batch) {
            if (failing) {
                throw new IllegalStateException("disk full");
            }
            super.apply(batch);
        }
    }

    private NosqlService service;
    private FailingStorage rows;
    private MutableClock clock;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = mock(EmulatorConfig.class);
        lenient().when(config.defaultRealm()).thenReturn("oc1");
        lenient().when(config.defaultRegion()).thenReturn("us-ashburn-1");
        lenient().when(config.effectiveBaseUrl()).thenReturn("http://localhost:4599");
        rows = new FailingStorage();
        clock = new MutableClock();
        service = new NosqlService(new InMemoryStorage<>(), rows, config,
                new WorkRequestService(new InMemoryStorage<>(), config), clock);
        createTable("users", "CREATE TABLE users (id INTEGER, name STRING NOT NULL DEFAULT 'anon', age INTEGER,"
                + " info JSON, PRIMARY KEY (id)) USING TTL 2 DAYS");
    }

    private void createTable(String name, String ddl) {
        service.createTable(name, COMPARTMENT, ddl, null, null, null, null);
    }

    private QueryOutcome run(String sql) {
        return service.query(COMPARTMENT, sql, false, null);
    }

    private List<Map<String, Object>> items(String sql) {
        return run(sql).items();
    }

    private RowRead row(int id) {
        return service.getRow("users", COMPARTMENT, List.of("id:" + id)).orElseThrow();
    }

    /** The time between the row's last write and its expiry. */
    private Duration lifetime(int id) {
        RowRead row = row(id);
        return Duration.between(Instant.parse(row.timeModified()), Instant.ofEpochMilli(row.expiresAt()));
    }

    private String refused(String sql) {
        List<StoredNosqlRow> before = rows.scan(key -> true);
        OciException refusal = assertThrows(OciException.class, () -> run(sql), sql);
        assertEquals(400, refusal.getHttpStatus());
        assertEquals("InvalidParameter", refusal.getCode());
        List<StoredNosqlRow> after = rows.scan(key -> true);
        assertEquals(before.size(), after.size());
        for (StoredNosqlRow row : before) {
            assertTrue(after.stream().anyMatch(kept -> kept == row), sql + " changed a row");
        }
        return refusal.getMessage();
    }

    private void seed() {
        items("INSERT INTO users VALUES (1, 'ana', 31, {\"city\" : \"Lima\", \"tags\" : [1, 2]})");
        items("INSERT INTO users VALUES (2, 'bo', 25, null)");
    }

    // ── INSERT, UPSERT ─────────────────────────────────────────────────────────

    @Test
    void insertStoresARowAndLeavesAnExistingOneAlone() {
        QueryOutcome first = run("INSERT INTO users (id, age) VALUES (1, 30 + 1)");
        assertEquals(List.of(Map.of("NumRowsInserted", 1)), first.items());
        assertEquals(1, first.rowsWritten());
        RowRead stored = row(1);
        assertEquals("anon", stored.value().get("name"));
        assertEquals(31, stored.value().get("age"));
        assertNull(stored.value().get("info"));

        QueryOutcome second = run("INSERT INTO users (id, name) VALUES (1, 'other')");
        assertEquals(List.of(Map.of("NumRowsInserted", 0)), second.items());
        assertEquals(0, second.rowsWritten());
        assertEquals(stored, row(1));

        assertEquals(List.of(Map.of("name", "anon")),
                items("INSERT INTO users (id, name) VALUES (1, 'other') RETURNING name"));
        assertEquals(stored, row(1));
    }

    @Test
    void upsertReplacesTheWholeRowWithANewVersion() {
        seed();
        RowRead before = row(1);
        assertEquals(List.of(Map.of("NumRowsInserted", 0)), items("UPSERT INTO users (id, name) VALUES (1, 'eve')"));
        RowRead after = row(1);
        assertEquals("eve", after.value().get("name"));
        assertNull(after.value().get("age"));
        assertNotEquals(before.version(), after.version());
        assertEquals(List.of(Map.of("NumRowsInserted", 1)), items("UPSERT INTO users (id) VALUES (9)"));
        assertEquals(List.of(Map.of("id", 9, "name", "ian")),
                items("UPSERT INTO users (id, name) VALUES (9, 'ian') RETURNING id, name"));
    }

    @Test
    void insertGoesThroughTheChecksOfPutRow() {
        assertTrue(refused("INSERT INTO users (id, age) VALUES (1, 'old')").contains("cannot hold old"));
        assertTrue(refused("INSERT INTO users (id, name) VALUES (1, null)").contains("may not be null"));
        assertTrue(refused("INSERT INTO users (id, age) VALUES (1, 5000000000)").contains("cannot hold"));
        assertTrue(refused("INSERT INTO users (id) VALUES (null)").contains("may not be null"));
        assertEquals("No value specified for primary key column id",
                refused("INSERT INTO users (name) VALUES ('x')"));
        assertEquals("There is no default value for primary key column id",
                refused("INSERT INTO users (id, name) VALUES (DEFAULT, 'x')"));
        assertEquals("The number of VALUES expressions is not equal to the number of table columns",
                refused("INSERT INTO users VALUES (1, 'x')"));
        assertEquals("The number of VALUES expressions is not equal to the number of specified table columns",
                refused("INSERT INTO users (id, name) VALUES (1)"));
        assertEquals("Table users does not have a column named nick",
                refused("INSERT INTO users (id, nick) VALUES (1, 'x')"));
        assertTrue(refused("INSERT INTO users (id, ID) VALUES (1, 2)").contains("more than once"));
        assertEquals("Table users does not have a column named nick",
                refused("INSERT INTO users (id) VALUES (1) RETURNING nick"));
        assertTrue(refused("INSERT INTO users (id) VALUES ($id)").contains("$id"));
        assertTrue(refused("INSERT INTO users (id) VALUES (count(*))").contains("only allowed"));
        assertTrue(rows.keys().isEmpty());
    }

    @Test
    void bindVariablesGiveValuesTtlAndConditions() {
        String prepared = service.prepare(COMPARTMENT, "DECLARE $id INTEGER; $n STRING; $h INTEGER;"
                + " INSERT INTO users (id, name, info) VALUES ($id, $n, {\"n\" : $n}) SET TTL $h HOURS");
        assertTrue(rows.keys().isEmpty());
        assertEquals(List.of(Map.of("NumRowsInserted", 1)), service.query(COMPARTMENT, prepared, true,
                Map.of("$id", 7, "n", "gus", "$h", 3)).items());
        assertEquals(Map.of("n", "gus"), row(7).value().get("info"));
        assertEquals(Duration.ofHours(3), lifetime(7));
        assertThrows(OciException.class, () -> service.query(COMPARTMENT, prepared, true, Map.of("$id", 8)));
        assertEquals(List.of(Map.of("NumRowsUpdated", 1)), service.query(COMPARTMENT,
                "UPDATE users SET age = $a WHERE id = $id", false, Map.of("$a", 4, "$id", 7)).items());
        assertTrue(refused("UPDATE users SET age = $a WHERE id = 404").contains("$a"));
    }

    @Test
    void identityAndUuidColumnsAreGenerated() {
        createTable("always", "CREATE TABLE always (id INTEGER GENERATED ALWAYS AS IDENTITY, name STRING,"
                + " uid STRING AS UUID GENERATED BY DEFAULT, PRIMARY KEY (id))");
        assertEquals(List.of(Map.of("id", 1)), items("INSERT INTO always (name) VALUES ('a') RETURNING id"));
        assertEquals(List.of(Map.of("id", 2)),
                items("INSERT INTO always VALUES (DEFAULT, 'b', DEFAULT) RETURNING id"));
        assertNotNull(items("SELECT uid FROM always WHERE id = 2").getFirst().get("uid"));
        assertTrue(refused("INSERT INTO always (id, name) VALUES (9, 'c')").contains("GENERATED ALWAYS"));

        createTable("seq", "CREATE TABLE seq (id INTEGER, n INTEGER GENERATED ALWAYS AS IDENTITY,"
                + " name STRING, PRIMARY KEY (id))");
        assertTrue(refused("UPDATE seq SET n = 5 WHERE id = 1").contains("GENERATED ALWAYS"));
        createTable("onnull", "CREATE TABLE onnull (id INTEGER, n INTEGER GENERATED BY DEFAULT ON NULL AS IDENTITY,"
                + " PRIMARY KEY (id))");
        items("INSERT INTO onnull (id, n) VALUES (1, 50)");
        assertEquals(List.of(Map.of("n", 60)), items("UPDATE onnull SET n = 60 WHERE id = 1 RETURNING n"));
        assertEquals(List.of(Map.of("n", 1)), items("UPDATE onnull SET n = null WHERE id = 1 RETURNING n"));
    }

    // ── TTL ────────────────────────────────────────────────────────────────────

    @Test
    void ttlIsTheTableDefaultForANewRowAndKeptForAnExistingOne() {
        items("INSERT INTO users (id) VALUES (1)");
        assertEquals(Duration.ofDays(2), lifetime(1));
        long expiry = row(1).expiresAt();
        clock.advance(Duration.ofHours(5));
        items("UPSERT INTO users (id) VALUES (1)");
        assertEquals(expiry, row(1).expiresAt());
        items("UPDATE users SET age = 1 WHERE id = 1");
        assertEquals(expiry, row(1).expiresAt());

        items("UPSERT INTO users (id) VALUES (1) SET TTL USING TABLE DEFAULT");
        assertEquals(Duration.ofDays(2), lifetime(1));
        items("UPDATE users SET age = 3, SET TTL age DAYS WHERE id = 1");
        assertEquals(Duration.ofDays(3), lifetime(1));
        items("UPDATE users SET age = 3, SET TTL age DAYS, SET age = 4 WHERE id = 1");
        assertEquals(Duration.ofDays(4), lifetime(1), "the TTL is evaluated after every SET");
        items("UPDATE users SET TTL 1.9 DAYS WHERE id = 1");
        assertEquals(Duration.ofDays(1), lifetime(1), "a fraction is cut off");
        items("UPDATE users SET TTL 1 DAYS, SET TTL -4 HOURS WHERE id = 1");
        assertNull(row(1).expiresAt());
        items("UPDATE users SET TTL USING TABLE DEFAULT WHERE id = 1");
        assertEquals(Duration.ofDays(2), lifetime(1));

        refused("UPDATE users SET TTL name DAYS WHERE id = 1");
        refused("UPDATE users SET TTL 3000000000 DAYS WHERE id = 1");
        refused("UPSERT INTO users (id) VALUES (1) SET TTL null DAYS");
    }

    @Test
    void anExpiredRowDoesNotExistForAnyStatement() {
        items("INSERT INTO users (id, name) VALUES (1, 'old') SET TTL 1 HOURS");
        clock.advance(Duration.ofHours(2));
        assertEquals(List.of(Map.of("NumRowsUpdated", 0)), items("UPDATE users SET age = 1 WHERE id = 1"));
        assertEquals(List.of(Map.of("numRowsDeleted", 0L)), items("DELETE FROM users"));
        assertEquals(List.of(Map.of("NumRowsInserted", 1)), items("INSERT INTO users (id) VALUES (1)"));
        assertEquals("anon", row(1).value().get("name"));
    }

    // ── UPDATE ─────────────────────────────────────────────────────────────────

    @Test
    void updateChangesOneRowInClauseOrder() {
        seed();
        RowRead before = row(1);
        clock.advance(Duration.ofSeconds(1));
        QueryOutcome outcome = run("UPDATE users u SET age = age + 1, u.info.city = 'Oslo', SET name = info.city"
                + " WHERE u.id = 1");
        assertEquals(List.of(Map.of("NumRowsUpdated", 1)), outcome.items());
        assertEquals(1, outcome.rowsWritten());
        RowRead after = row(1);
        assertEquals(32, after.value().get("age"));
        assertEquals("Oslo", after.value().get("name"));
        assertEquals(Map.of("city", "Oslo", "tags", List.of(1, 2)), after.value().get("info"));
        assertEquals(Map.of("city", "Lima", "tags", List.of(1, 2)), before.value().get("info"));
        assertNotEquals(before.version(), after.version());
        assertNotEquals(before.timeModified(), after.timeModified());
        assertEquals(before.expiresAt(), after.expiresAt());
        assertEquals("bo", row(2).value().get("name"));
    }

    @Test
    void updateOfAPathTheRowDoesNotHaveChangesNothing() {
        seed();
        RowRead before = row(1);
        assertEquals(List.of(Map.of("NumRowsUpdated", 0)), items("UPDATE users SET info.zip = 1 WHERE id = 1"));
        assertEquals(List.of(Map.of("NumRowsUpdated", 0)), items("UPDATE users SET age = info.zip WHERE id = 1"));
        assertEquals(List.of(Map.of("NumRowsUpdated", 0)), items("UPDATE users SET info.city = 1 WHERE id = 2"));
        assertEquals(before, row(1));
        assertEquals(List.of(Map.of("age", 31)),
                items("UPDATE users SET info.zip = 1 WHERE id = 1 RETURNING age"));
        assertEquals(List.of(), items("UPDATE users SET age = 1 WHERE id = 404 RETURNING age"));
        assertEquals(List.of(Map.of("NumRowsUpdated", 0)), items("UPDATE users SET age = 1 WHERE id = 404"));
    }

    @Test
    void updateRefusals() {
        seed();
        assertTrue(refused("UPDATE users SET age = 1 WHERE name = 'ana'").contains("complete shard key"));
        assertTrue(refused("UPDATE users SET age = 1 WHERE id = 1 OR id = 2").contains("complete shard key"));
        assertTrue(refused("UPDATE users SET age = 1 WHERE id = age").contains("complete shard key"));
        assertTrue(refused("UPDATE users SET age = 1 WHERE id IN (1)").contains("complete shard key"));
        assertEquals("Cannot update a primary key column: id", refused("UPDATE users SET ID = 3 WHERE id = 1"));
        assertTrue(refused("UPDATE users SET nick = 3 WHERE id = 1").contains("named nick"));
        assertTrue(refused("UPDATE users SET age = nick WHERE id = 404").contains("named nick"));
        assertTrue(refused("UPDATE users SET name.first = 'x' WHERE id = 1").contains("no field first"));
        assertTrue(refused("UPDATE users SET name = null WHERE id = 1").contains("may not be null"));
        assertTrue(refused("UPDATE users SET age = 'x' WHERE id = 1").contains("cannot hold x"));
        assertTrue(refused("UPDATE users SET info.tags.a = 1 WHERE id = 1").contains("is an array"));
        assertTrue(refused("UPDATE users $u SET info = $u WHERE id = 1").contains("whole row"));
        refused("UPDATE users SET age = name + 1 WHERE id = 1");
    }

    @Test
    void readingAFieldARecordDoesNotDeclareIsRefused() {
        createTable("homes", "CREATE TABLE homes (id INTEGER, zip INTEGER, info JSON,"
                + " addr RECORD(street STRING, geo RECORD(lat DOUBLE)), PRIMARY KEY (id))");
        items("INSERT INTO homes (id, addr) VALUES (1, {\"street\" : \"a\"})");
        String unknown = "UPDATE homes SET zip = addr.city WHERE id = 1";
        assertEquals("There is no field named city in addr", refused(unknown));
        assertEquals("There is no field named city in addr",
                assertThrows(OciException.class, () -> service.prepare(COMPARTMENT, unknown)).getMessage());
        assertEquals("There is no field named lon in addr.geo",
                refused("DELETE FROM homes h WHERE h.addr.geo.lon = 1"));
        assertEquals("There is no field named city in addr",
                refused("DELETE FROM homes WHERE id = 1 RETURNING addr.city"));
        items("UPDATE homes SET addr.street = info.any.key WHERE id = 1");
        assertEquals(List.of(Map.of("NumRowsUpdated", 1)),
                items("UPDATE homes SET info = ADDR.street WHERE id = 1"));
    }

    @Test
    void recordFieldsAreFoundInAnyCaseAndMapAndJsonKeysOnlyInTheirOwn() {
        createTable("homes", "CREATE TABLE homes (id INTEGER, info JSON, tags MAP(RECORD(Hue STRING)),"
                + " addr RECORD(street STRING, geo RECORD(Lat DOUBLE), built TIMESTAMP(0)), PRIMARY KEY (id))");
        items("INSERT INTO homes VALUES (1, {\"city\" : \"Lima\"}, {\"door\" : {\"hue\" : \"red\"}},"
                + " {\"street\" : \"b\", \"geo\" : {\"lat\" : 1.5}, \"built\" : \"2020-01-01T00:00:00\"})");
        items("INSERT INTO homes (id, addr) VALUES (2, {\"street\" : \"a\"})");

        Map<String, Object> read = items("SELECT h.ADDR.Street AS s, addr.GEO.lat AS lat, tags.door.HUE AS hue"
                + " FROM homes h WHERE addr.STREET = 'b'").getFirst();
        assertEquals(Map.of("s", "b", "lat", 1.5, "hue", "red"), read);
        assertEquals(List.of(Map.of("id", 2), Map.of("id", 1)), items("SELECT id FROM homes ORDER BY addr.STREET"));
        assertEquals(1, items("SELECT id FROM homes WHERE addr.BUILT = '2020-01-01T00:00:00.000Z'").size());

        assertEquals(List.of(Map.of("NumRowsUpdated", 1)),
                items("UPDATE homes SET info = ADDR.Street WHERE id = 2"));
        assertEquals(List.of(Map.of("Street", "c")),
                items("UPDATE homes SET addr.STREET = 'c' WHERE id = 1 RETURNING addr.Street"));

        Map<String, Object> keys = items("SELECT homes.info.City AS json, tags.Door AS map FROM homes"
                + " WHERE id = 1").getFirst();
        assertNull(keys.get("json"));
        assertNull(keys.get("map"));
    }

    @Test
    void aNumberOutOfRangeIsASyntaxError() {
        seed();
        assertTrue(refused("UPDATE users SET age = 1e3000000000 WHERE id = 1").contains("out of range"));
        assertTrue(refused("SELECT * FROM users WHERE age < 1e3000000000").contains("out of range"));
        assertEquals(400, assertThrows(OciException.class,
                () -> service.prepare(COMPARTMENT, "SELECT 1e-3000000000 FROM users")).getHttpStatus());
        assertTrue(service.summarize("SELECT 1e3000000000 FROM users").containsKey("syntaxError"));
        assertTrue(refused("SELECT age + 1e999999999 FROM users").contains("out of range"));
        assertEquals(2, items("SELECT id FROM users WHERE age < 1e400").size());
    }

    @Test
    void anUpdateOfAShardKeyIsAllOrNothing() {
        createTable("orders", "CREATE TABLE orders (cust INTEGER, seq INTEGER, qty INTEGER, note STRING,"
                + " addr RECORD(street STRING, zip INTEGER), PRIMARY KEY (SHARD(cust), seq))");
        for (int seq = 1; seq <= 3; seq++) {
            items("INSERT INTO orders VALUES (1, " + seq + ", " + (seq == 3 ? "2147483647" : "" + seq)
                    + ", 'n', {\"street\" : \"a\"})");
        }
        items("INSERT INTO orders VALUES (2, 1, 5, 'n', null)");

        assertTrue(refused("UPDATE orders SET qty = qty + 1 WHERE cust = 1").contains("cannot hold"));
        assertTrue(refused("UPDATE orders SET note = 'x' WHERE cust = 1 RETURNING seq")
                .contains("complete primary key"));
        rows.failing = true;
        assertThrows(IllegalStateException.class, () -> run("UPDATE orders SET note = 'x' WHERE cust = 1"));
        assertThrows(IllegalStateException.class, () -> run("DELETE FROM orders"));
        rows.failing = false;
        assertEquals(4, items("SELECT * FROM orders WHERE note = 'n'").size());

        assertEquals(List.of(Map.of("NumRowsUpdated", 3)),
                items("UPDATE orders SET note = 'x', addr.ZIP = seq WHERE 1 = cust"));
        Map<String, Object> address = new LinkedHashMap<>();
        address.put("street", "a");
        address.put("zip", 2);
        assertEquals(List.of(Map.of("addr", address)), items("SELECT addr FROM orders WHERE cust = 1 AND seq = 2"));
        assertEquals("n", items("SELECT note FROM orders WHERE cust = 2").getFirst().get("note"));
        assertEquals(List.of(Map.of("qty", 9)),
                items("UPDATE orders SET qty = 9 WHERE cust = 1 AND seq = 2 RETURNING qty"));
        assertTrue(refused("UPDATE orders SET addr.city = 'x' WHERE cust = 1").contains("no field city"));
    }

    // ── DELETE ─────────────────────────────────────────────────────────────────

    @Test
    void deleteRemovesTheMatchingRowsAndReturnsThemInKeyOrder() {
        seed();
        items("INSERT INTO users (id, age) VALUES (3, 60)");
        assertTrue(refused("DELETE FROM users WHERE nick = 1").contains("named nick"));
        assertTrue(refused("DELETE FROM users WHERE age > 30 RETURNING name + 1").contains("Arithmetic"));
        assertEquals(List.of(Map.of("id", 1, "age", 31), Map.of("id", 3, "age", 60)),
                items("DELETE FROM users WHERE age > 30 RETURNING id, age"));
        QueryOutcome rest = run("DELETE FROM users");
        assertEquals(List.of(Map.of("numRowsDeleted", 1L)), rest.items());
        assertEquals(1, rest.rowsWritten());
        assertTrue(rows.keys().isEmpty());
        assertEquals(List.of(), items("DELETE FROM users RETURNING *"));
    }

    // ── All of them ────────────────────────────────────────────────────────────

    @Test
    void prepareAndSummarizeCheckButNeverWrite() {
        seed();
        RowRead before = row(1);
        for (String sql : List.of("INSERT INTO users (id) VALUES (5)", "UPSERT INTO users (id) VALUES (1)",
                "UPDATE users SET age = 0 WHERE id = 1", "DELETE FROM users")) {
            assertNotNull(service.prepare(COMPARTMENT, sql));
            assertEquals("users", service.summarize(sql).get("tableName"));
        }
        assertEquals(before, row(1));
        assertEquals(2, rows.keys().size());
        for (String sql : List.of("INSERT INTO users (nick) VALUES (5)", "UPDATE users SET id = 0 WHERE id = 1",
                "UPDATE users SET age = 0 WHERE age = 1", "DELETE FROM users WHERE nick = 1")) {
            assertThrows(OciException.class, () -> service.prepare(COMPARTMENT, sql), sql);
        }
    }

    @Test
    void anotherCompartmentsTableIsNotFound() {
        seed();
        service.createTable("users", OTHER, "CREATE TABLE users (id INTEGER, PRIMARY KEY (id))", null, null, null,
                null);
        assertEquals(List.of(Map.of("numRowsDeleted", 0L)),
                service.query(OTHER, "DELETE FROM users", false, null).items());
        assertEquals(2, rows.keys().size());
        assertEquals(404, assertThrows(OciException.class, () -> service.query(
                "ocid1.compartment.oc1..nosqlempty", "DELETE FROM users", false, null)).getHttpStatus());
    }

    @Test
    void aNextPageOfAStatementThatWritesIsRefusedBeforeItRuns() {
        seed();
        assertEquals(400, assertThrows(OciException.class, () -> service.query(COMPARTMENT, "DELETE FROM users",
                false, null, true)).getHttpStatus());
        assertEquals(2, rows.keys().size());
        assertFalse(run("DELETE FROM users").pageable());
        assertTrue(run("SELECT * FROM users").pageable());
    }

    @Test
    void concurrentUpdatesAreNotLost() throws Exception {
        items("INSERT INTO users (id, age) VALUES (1, 0)");
        List<Future<QueryOutcome>> updates = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(4)) {
            for (int i = 0; i < 40; i++) {
                updates.add(pool.submit(() -> run("UPDATE users SET age = age + 1 WHERE id = 1")));
            }
            for (Future<QueryOutcome> update : updates) {
                assertEquals(1, update.get().rowsWritten());
            }
        }
        assertEquals(40, row(1).value().get("age"));
    }

    @Test
    void rowsWrittenBySqlAreRowsOfTheOtherOperations() {
        items("INSERT INTO users (id) VALUES (1)");
        String version = row(1).version();
        assertTrue(service.deleteRow("users", COMPARTMENT, List.of("id:1"), null, version).success());
        assertEquals(Optional.empty(), service.getRow("users", COMPARTMENT, List.of("id:1")));
    }
}
