package io.floci.oci.services.nosql;

import io.floci.core.storage.InMemoryStorage;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.OciEvents;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.storage.TenancyAwareStorageBackend;
import io.floci.oci.core.workrequest.StoredWorkRequest;
import io.floci.oci.core.workrequest.WorkRequestService;
import io.floci.oci.services.nosql.model.StoredNosqlRow;
import io.floci.oci.services.nosql.model.StoredNosqlTable;
import io.floci.oci.services.nosql.model.StoredNosqlTable.IndexKey;
import io.floci.oci.testing.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;

class NosqlServiceTest {

    private static final String COMPARTMENT = "ocid1.compartment.oc1..nosqltestcompartment";
    private static final String TERRAFORM_DDL = "CREATE TABLE IF NOT EXISTS test_table(id INTEGER GENERATED ALWAYS"
            + " AS IDENTITY, name STRING, age STRING, info JSON, guid STRING AS UUID, PRIMARY KEY(SHARD(id)))";
    private static final String USERS_DDL = "CREATE TABLE users (id INTEGER, name STRING, info JSON,"
            + " PRIMARY KEY (id)) USING TTL 2 DAYS";

    private NosqlService service;
    private EmulatorConfig config;
    private WorkRequestService workRequests;
    private InMemoryStorage<String, StoredNosqlRow> rows;
    private MutableClock clock;

    @BeforeEach
    void setUp() {
        config = mock(EmulatorConfig.class);
        lenient().when(config.defaultRealm()).thenReturn("oc1");
        lenient().when(config.defaultRegion()).thenReturn("us-ashburn-1");
        lenient().when(config.effectiveBaseUrl()).thenReturn("http://localhost:4599");
        workRequests = new WorkRequestService(new InMemoryStorage<>(), config);
        rows = new InMemoryStorage<>();
        clock = new MutableClock();
        service = new NosqlService(new InMemoryStorage<>(), rows, config, workRequests, clock);
    }

    private String createUsers() {
        return service.createTable("users", COMPARTMENT, USERS_DDL, null, null, null, null).tableId();
    }

    private static Map<String, Object> user(int id, String name) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("id", id);
        value.put("name", name);
        return value;
    }

    private NosqlService.PutOutcome put(String table, Map<String, Object> value, String option, String ifMatch) {
        return service.putRow(table, null, value, option, true, null, null, null, ifMatch);
    }

    @Test
    void createTableRecordsTableWorkRequestAndSchema() {
        NosqlService.WorkRequestOutcome outcome =
                service.createTable("test_table", COMPARTMENT, TERRAFORM_DDL, null, false, null, null);
        assertTrue(outcome.tableId().startsWith("ocid1.nosqltable.oc1.iad."));

        StoredWorkRequest wr = workRequests.get("nosql", outcome.workRequestId());
        assertEquals("CREATE_TABLE", wr.getOperationType());
        assertEquals("SUCCEEDED", wr.getStatus());
        assertNotNull(wr.getTimeFinished());
        assertEquals("TABLE", wr.getResources().getFirst().getEntityType());
        assertEquals("CREATED", wr.getResources().getFirst().getActionType());
        assertEquals(outcome.tableId(), wr.getResources().getFirst().getIdentifier());

        StoredNosqlTable table = service.getTable(outcome.tableId(), null);
        assertEquals(TERRAFORM_DDL, table.getDdlStatement());
        assertEquals("ACTIVE", table.getLifecycleState());
        assertEquals("ON_DEMAND", table.getTableLimits().getCapacityMode());
        assertEquals(25, table.getTableLimits().getMaxStorageInGBs());
        assertEquals(5, table.getColumns().size());
        assertEquals("id", table.getIdentity().getColumnName());
        assertTrue(table.getIdentity().isAlways());
        assertTrue(table.getColumns().get(4).isAsUuid());
    }

    @Test
    void listTables_wholeSecondAndOneMilliLater_ordersByInstantNotText() {
        String later = service.createTable("test_table", COMPARTMENT, TERRAFORM_DDL, null, null, null, null).tableId();
        String earlier = createUsers();
        service.getTable(later, null).setTimeCreated("2026-01-01T00:00:00.001Z");
        service.getTable(earlier, null).setTimeCreated("2026-01-01T00:00:00Z");

        List<String> ids = service.listTables(COMPARTMENT, null, null, null, null).stream()
                .map(StoredNosqlTable::getId).toList();

        assertEquals(List.of(later, earlier), ids);
    }

    @Test
    void createTableIfNotExistsReturnsTheExistingTable() {
        String first = service.createTable("test_table", COMPARTMENT, TERRAFORM_DDL, null, null, null, null).tableId();
        String second = service.createTable("test_table", COMPARTMENT, TERRAFORM_DDL, null, null, null, null).tableId();
        assertEquals(first, second);

        createUsers();
        OciException duplicate = assertThrows(OciException.class, this::createUsers);
        assertEquals(409, duplicate.getHttpStatus());
    }

    @Test
    void createTableRejectsBadDdlAndMismatchedName() {
        OciException syntax = assertThrows(OciException.class, () -> service.createTable("users", COMPARTMENT,
                "CREATE TABLE users (id INTEGER)", null, null, null, null));
        assertEquals("InvalidParameter", syntax.getCode());
        OciException mismatch = assertThrows(OciException.class, () -> service.createTable("people", COMPARTMENT,
                USERS_DDL, null, null, null, null));
        assertEquals("InvalidParameter", mismatch.getCode());
    }

    @Test
    void nameLookupWithoutCompartmentIs400() {
        createUsers();
        OciException error = assertThrows(OciException.class, () -> service.getTable("users", null));
        assertEquals(400, error.getHttpStatus());
        assertEquals("MissingParameter", error.getCode());
        assertEquals("users", service.getTable("USERS", COMPARTMENT).getName());
    }

    @Test
    void ifAbsentAndIfPresent() {
        String table = createUsers();
        NosqlService.PutOutcome created = put(table, user(1, "ana"), "IF_ABSENT", null);
        assertNotNull(created.version());

        NosqlService.PutOutcome again = put(table, user(1, "bo"), "IF_ABSENT", null);
        assertNull(again.version());
        assertEquals(created.version(), again.existingVersion());
        assertEquals("ana", again.existingValue().get("name"));

        NosqlService.PutOutcome missing = put(table, user(2, "cy"), "IF_PRESENT", null);
        assertNull(missing.version());
        assertNull(missing.existingValue());
        assertTrue(service.getRow(table, null, List.of("id:2")).isEmpty());

        NosqlService.PutOutcome updated = put(table, user(1, "dee"), "IF_PRESENT", null);
        assertNotNull(updated.version());
        assertNotEquals(created.version(), updated.version());
        assertEquals("dee", service.getRow(table, null, List.of("id:1")).orElseThrow().value().get("name"));
    }

    @Test
    void versionMismatchIsNotAnError() {
        String table = createUsers();
        String version = put(table, user(1, "ana"), null, null).version();

        NosqlService.PutOutcome stale = put(table, user(1, "bo"), null, "\"AAAAAAAAAAA=\"");
        assertNull(stale.version());
        assertEquals(version, stale.existingVersion());
        assertEquals("ana", stale.existingValue().get("name"));

        assertNotNull(put(table, user(1, "bo"), null, version).version());

        NosqlService.DeleteOutcome staleDelete = service.deleteRow(table, null, List.of("id:1"), true, version);
        assertFalse(staleDelete.success());
        assertEquals("bo", staleDelete.existingValue().get("name"));
        assertTrue(service.deleteRow(table, null, List.of("id:1"), false, null).success());
        assertFalse(service.deleteRow(table, null, List.of("id:1"), false, null).success());
    }

    @Test
    void ttlExpiryHidesThenSweepsRows() {
        String table = createUsers();
        put(table, user(1, "table-default"), null, null);
        service.putRow(table, null, user(2, "one-day"), null, false, 1, null, null, null);
        service.putRow(table, null, user(3, "forever"), null, false, 0, null, null, null);
        Optional<NosqlService.RowRead> row = service.getRow(table, null, List.of("id:2"));
        assertNotNull(row.orElseThrow().expiresAt());

        clock.advance(Duration.ofHours(25));
        assertTrue(service.getRow(table, null, List.of("id:2")).isEmpty());
        assertTrue(service.getRow(table, null, List.of("id:1")).isPresent());
        assertEquals(2, service.query(COMPARTMENT, "SELECT * FROM users", false, null).items().size());

        clock.advance(Duration.ofDays(1));
        assertEquals(2, service.purgeExpired(clock.millis()));
        assertEquals(1, rows.scan(k -> true).size());
        assertTrue(service.getRow(table, null, List.of("id:3")).isPresent());
    }

    @Test
    void identityAndUuidGeneration() {
        String table = service.createTable("test_table", COMPARTMENT, TERRAFORM_DDL, null, null, null, null)
                .tableId();
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("name", "ana");
        value.put("guid", UUID.randomUUID().toString());
        NosqlService.PutOutcome first = service.putRow(table, null, value, null, false, null, null, null, null);
        NosqlService.PutOutcome second = service.putRow(table, null, value, null, false, null, null, null, null);
        assertEquals("1", first.generatedValue());
        assertEquals("2", second.generatedValue());
        assertEquals(1, service.getRow(table, null, List.of("id:1")).orElseThrow().value().get("id"));

        Map<String, Object> explicit = new LinkedHashMap<>(value);
        explicit.put("id", 9);
        OciException always = assertThrows(OciException.class,
                () -> service.putRow(table, null, explicit, null, false, null, null, null, null));
        assertEquals("InvalidParameter", always.getCode());

        Map<String, Object> badUuid = new LinkedHashMap<>();
        badUuid.put("guid", "not-a-uuid");
        assertThrows(OciException.class,
                () -> service.putRow(table, null, badUuid, null, false, null, null, null, null));

        String generated = service.createTable("g", COMPARTMENT, "CREATE TABLE g (id STRING AS UUID GENERATED BY"
                + " DEFAULT, v INTEGER, PRIMARY KEY (id))", null, null, null, null).tableId();
        String uuid = service.putRow(generated, null, Map.of("v", 1), null, false, null, null, null, null)
                .generatedValue();
        assertEquals(uuid, UUID.fromString(uuid).toString());
    }

    @Test
    void rowValuesAreValidatedAgainstTheSchema() {
        String table = createUsers();
        assertThrows(OciException.class, () -> put(table, Map.of("id", "one"), null, null));
        assertThrows(OciException.class, () -> put(table, Map.of("name", "no key"), null, null));
        assertThrows(OciException.class, () -> service.putRow(table, null, Map.of("id", 1, "extra", 2), null,
                false, null, null, true, null));
        assertNotNull(put(table, Map.of("id", 1, "extra", 2), null, null).version());
        assertThrows(OciException.class, () -> service.getRow(table, null, List.of("name:x")));
        assertThrows(OciException.class, () -> service.getRow(table, null, List.of("id:abc")));
    }

    @Test
    void collectionMembersAndEnumValuesAreValidatedAgainstTheFullType() {
        String table = service.createTable("typed", COMPARTMENT, "CREATE TABLE typed (id INTEGER,"
                + " scores ARRAY(INTEGER), address RECORD(zip INTEGER, city STRING), color ENUM(red, green),"
                + " labels MAP(STRING), PRIMARY KEY (id))", null, null, null, null).tableId();

        assertTypeRejected(table, "scores", List.of(1, "bad"), "Column scores[1] is INTEGER and cannot hold bad");
        assertTypeRejected(table, "address", Map.of("zip", "bad"),
                "Column address.zip is INTEGER and cannot hold bad");
        assertTypeRejected(table, "address", Map.of("street", "Main"),
                "Column address is RECORD(zip INTEGER, city STRING) and has no field street");
        assertTypeRejected(table, "color", "blue", "Column color is ENUM(red, green) and cannot hold blue");
        assertTypeRejected(table, "labels", Map.of("a", 1), "Column labels.a is STRING and cannot hold 1");
        List<Object> withNull = new ArrayList<>();
        withNull.add(null);
        assertTypeRejected(table, "scores", withNull, "Column scores[0] is INTEGER and cannot hold null");

        Map<String, Object> value = new LinkedHashMap<>();
        value.put("id", 1);
        value.put("scores", List.of(1, 2L));
        value.put("address", Map.of("ZIP", 10115));
        value.put("color", "green");
        value.put("labels", Map.of("a", "x"));
        assertNotNull(put(table, value, null, null).version());

        Map<String, Object> stored = service.getRow(table, null, List.of("id:1")).orElseThrow().value();
        assertEquals(List.of(1, 2), stored.get("scores"));
        Map<String, Object> address = new LinkedHashMap<>();
        address.put("zip", 10115);
        address.put("city", null);
        assertEquals(address, stored.get("address"));
        assertEquals("green", stored.get("color"));
    }

    @Test
    void recordFieldsWithQuotedNamesCanBeWritten() {
        String table = service.createTable("quoted", COMPARTMENT, "CREATE TABLE quoted (id INTEGER,"
                + " person RECORD(`first-name` STRING, age INTEGER), PRIMARY KEY (id))", null, null, null, null)
                .tableId();
        assertEquals("RECORD(`first-name` STRING, age INTEGER)",
                service.getTable(table, null).getColumns().get(1).getType());

        Map<String, Object> value = new LinkedHashMap<>();
        value.put("id", 1);
        value.put("person", Map.of("first-name", "Ana", "age", 30));
        assertNotNull(put(table, value, null, null).version());
        assertTypeRejected(table, "person", Map.of("first-name", 7),
                "Column person.first-name is STRING and cannot hold 7");
    }

    private void assertTypeRejected(String table, String column, Object columnValue, String message) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("id", 1);
        value.put(column, columnValue);
        OciException error = assertThrows(OciException.class, () -> put(table, value, null, null));
        assertEquals(400, error.getHttpStatus());
        assertEquals("InvalidParameter", error.getCode());
        assertEquals(message, error.getMessage());
    }

    @Test
    void alterTableChangesSchemaAndEchoesTheStatement() {
        String table = createUsers();
        put(table, user(1, "ana"), null, null);
        String alter = "ALTER TABLE users (ADD email STRING DEFAULT 'none', DROP info)";
        NosqlService.WorkRequestOutcome outcome =
                service.updateTable(table, null, alter, null, null, null, null);
        assertEquals("UPDATE_TABLE", workRequests.get("nosql", outcome.workRequestId()).getOperationType());

        StoredNosqlTable altered = service.getTable(table, null);
        assertEquals(alter, altered.getDdlStatement());
        assertEquals(List.of("id", "name", "email"), altered.getColumns().stream().map(c -> c.getName()).toList());
        assertEquals("none", service.getRow(table, null, List.of("id:1")).orElseThrow().value().get("email"));

        assertThrows(OciException.class, () -> service.updateTable(table, null, "ALTER TABLE users (DROP id)",
                null, null, null, null));
        assertThrows(OciException.class, () -> service.updateTable(table, null, USERS_DDL, null, null, null,
                null));
    }

    @Test
    void rejectedAlterTableLeavesTheSchemaUnchanged() {
        String table = createUsers();
        String etag = service.getTable(table, null).getEtag();

        OciException error = assertThrows(OciException.class, () -> service.updateTable(table, null,
                "ALTER TABLE users (DROP info, ADD name STRING)", null, null, null, null));
        assertEquals(400, error.getHttpStatus());
        assertEquals("InvalidParameter", error.getCode());

        StoredNosqlTable after = service.getTable(table, null);
        assertEquals(List.of("id", "name", "info"), after.getColumns().stream().map(c -> c.getName()).toList());
        assertEquals(etag, after.getEtag());
        assertEquals(USERS_DDL, after.getDdlStatement());
    }

    @Test
    void droppedColumnValuesDoNotReturnWhenTheColumnIsAddedAgain() {
        String table = createUsers();
        String version = put(table, user(1, "ana"), null, null).version();

        service.updateTable(table, null, "ALTER TABLE users (DROP name)", null, null, null, null);
        assertFalse(rows.scan(k -> true).getFirst().getValue().containsKey("name"));
        service.updateTable(table, null, "ALTER TABLE users (ADD name INTEGER DEFAULT 0)", null, null, null,
                null);

        NosqlService.RowRead row = service.getRow(table, null, List.of("id:1")).orElseThrow();
        assertEquals(0, row.value().get("name"));
        assertEquals(version, row.version());
        assertEquals(0, service.query(COMPARTMENT, "SELECT name FROM users", false, null).items().getFirst()
                .get("name"));
    }

    @Test
    void tableChangesReplaceTheStoredTableSoReadersKeepAStableSnapshot() {
        String table = createUsers();
        StoredNosqlTable read = service.getTable(table, null);
        Map<String, Object> wire = NosqlWire.table(read);

        service.updateTable(table, null, "ALTER TABLE users (ADD email STRING, DROP info)", null, null, null,
                null);
        service.createIndex(table, null, "nameIdx", List.of(new IndexKey("name", null, null)), null);
        service.changeCompartment(table, null, "ocid1.compartment.oc1..other", null);

        assertEquals(List.of("id", "name", "info"), read.getColumns().stream().map(c -> c.getName()).toList());
        assertTrue(read.getIndexes().isEmpty());
        assertEquals(COMPARTMENT, read.getCompartmentId());
        assertEquals(wire, NosqlWire.table(read));

        StoredNosqlTable current = service.getTable(table, null);
        assertNotSame(read, current);
        assertEquals(List.of("id", "name", "email"), current.getColumns().stream().map(c -> c.getName()).toList());
        assertEquals(1, current.getIndexes().size());

        service.deleteIndex(table, null, "nameIdx", null, null);
        assertEquals(1, current.getIndexes().size());
        service.deleteTable(table, null, null, null);
        assertEquals("ACTIVE", current.getLifecycleState());
        assertEquals("DELETED", service.getTable(table, null).getLifecycleState());
    }

    @Test
    void indexesReportUpdateTable() {
        String table = createUsers();
        NosqlService.WorkRequestOutcome created = service.createIndex(table, null, "cityIdx",
                List.of(new IndexKey("info", "address.city", "STRING")), null);
        StoredWorkRequest wr = workRequests.get("nosql", created.workRequestId());
        assertEquals("UPDATE_TABLE", wr.getOperationType());
        assertEquals("TABLE", wr.getResources().getFirst().getEntityType());
        assertEquals("UPDATED", wr.getResources().getFirst().getActionType());
        assertEquals(table, wr.getResources().getFirst().getIdentifier());

        StoredNosqlTable stored = service.getTable(table, null);
        assertEquals("address.city", service.getIndex(stored, "cityIdx").getKeys().getFirst().getJsonPath());
        assertThrows(OciException.class, () -> service.createIndex(table, null, "nameIdx",
                List.of(new IndexKey("name", "a.b", null)), null));
        assertEquals(409, assertThrows(OciException.class, () -> service.createIndex(table, null, "cityIdx",
                List.of(new IndexKey("name", null, null)), false)).getHttpStatus());

        service.deleteIndex(table, null, "cityIdx", null, null);
        assertThrows(OciException.class, () -> service.getIndex(service.getTable(table, null), "cityIdx"));
        assertNotNull(service.deleteIndex(table, null, "cityIdx", true, null).workRequestId());
    }

    @Test
    void deleteTableLeavesATombstoneAndDropsRows() {
        String table = createUsers();
        put(table, user(1, "ana"), null, null);
        NosqlService.WorkRequestOutcome deleted = service.deleteTable(table, null, null, null);
        assertEquals("DELETED", workRequests.get("nosql", deleted.workRequestId()).getResources().getFirst()
                .getActionType());

        assertEquals("DELETED", service.getTable(table, null).getLifecycleState());
        assertThrows(OciException.class, () -> service.getTable("users", COMPARTMENT));
        assertTrue(rows.scan(k -> true).isEmpty());
        assertTrue(service.listTables(COMPARTMENT, null, null, null, null).isEmpty());
        assertEquals(1, service.listTables(COMPARTMENT, null, "ALL", null, null).size());
        assertNotEquals(table, createUsers());
    }

    @Test
    void queryPrepareAndSummarize() {
        String table = createUsers();
        for (int i = 1; i <= 5; i++) {
            put(table, user(i, "user" + i), null, null);
        }
        NosqlService.QueryOutcome outcome = service.query(COMPARTMENT,
                "SELECT id, name FROM users WHERE id > 2 ORDER BY id DESC", false, null);
        assertEquals(List.of(5, 4, 3), outcome.items().stream().map(r -> r.get("id")).toList());

        String prepared = service.prepare(COMPARTMENT, "DECLARE $id INTEGER; SELECT * FROM users WHERE id = $id");
        assertEquals("user4", service.query(COMPARTMENT, prepared, true, Map.of("$id", 4)).items().getFirst()
                .get("name"));

        assertThrows(OciException.class, () -> service.query(COMPARTMENT, "SELECT * FROM nope", false, null));
        assertEquals("InvalidParameter", assertThrows(OciException.class,
                () -> service.query(COMPARTMENT, "SELECT id FROM users GROUP BY id", false, null)).getCode());

        assertEquals(Map.of("operation", "SELECT", "tableName", "users"),
                service.summarize("SELECT * FROM users"));
        assertEquals("CREATE_INDEX", service.summarize("CREATE INDEX i ON users (name)").get("operation"));
        assertEquals("UPDATE", service.summarize("UPDATE users SET name = 'x' WHERE id = 1").get("operation"));
        assertTrue(service.summarize("SELECT * FORM users").containsKey("syntaxError"));
    }

    @Test
    void tablesCountAsCompartmentUsage() {
        createUsers();
        assertEquals(1, service.resourcesIn("ocid1.tenancy.oc1..test", COMPARTMENT).size());
    }

    private static final String EVENTS_DDL = "CREATE TABLE events (device STRING, seq INTEGER, kind STRING,"
            + " PRIMARY KEY (SHARD(device), seq))";

    private String createEvents() {
        return service.createTable("events", COMPARTMENT, EVENTS_DDL, null, null, null, null).tableId();
    }

    private static Map<String, Object> event(String device, int seq, String kind) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("device", device);
        value.put("seq", seq);
        value.put("kind", kind);
        return value;
    }

    private static NosqlService.PutOp putOp(Map<String, Object> value, String option, boolean abort) {
        return new NosqlService.PutOp(value, option, null, false, false, null, true, abort);
    }

    private static NosqlService.DeleteOp deleteOp(String device, int seq, String ifMatch, boolean abort) {
        return new NosqlService.DeleteOp(Map.of("device", device, "seq", seq), ifMatch, true, abort);
    }

    private Optional<NosqlService.RowRead> event(String table, String device, int seq) {
        return service.getRowByKey(table, null, Map.of("device", device, "seq", seq));
    }

    @Test
    void shardKeyIsTheShardClauseOrTheWholePrimaryKey() {
        StoredNosqlTable events = service.getTable(createEvents(), null);
        assertEquals(List.of("device"), NosqlService.shardKeyColumns(events));
        assertEquals(List.of("d1"), NosqlService.shardKeyOf(events, event("d1", 7, "x")));
        assertEquals("InvalidParameter", assertThrows(OciException.class,
                () -> NosqlService.shardKeyOf(events, Map.of("seq", 7))).getCode());

        StoredNosqlTable users = service.getTable(createUsers(), null);
        assertEquals(List.of("id"), NosqlService.shardKeyColumns(users));
        users.setShardKey(new ArrayList<>());
        assertEquals(List.of("id"), NosqlService.shardKeyColumns(users));
    }

    @Test
    void writeMultipleAppliesEveryOperationOnOneShardKey() {
        String table = createEvents();
        String v1 = service.putRow(table, null, event("d1", 1, "old"), null, false, null, null, null, null).version();

        NosqlService.WriteMultipleOutcome outcome = service.writeMultiple(table, null, List.of(
                putOp(event("d1", 2, "new"), null, true),
                putOp(event("d1", 1, "again"), "IF_ABSENT", false),
                deleteOp("d1", 1, v1, true)));

        assertTrue(outcome.success());
        assertEquals(3, outcome.results().size());
        assertNotNull(outcome.results().get(0).version());
        assertFalse(outcome.results().get(1).success());
        assertEquals("old", outcome.results().get(1).existingValue().get("kind"));
        assertTrue(outcome.results().get(2).success());
        assertTrue(event(table, "d1", 1).isEmpty());
        assertEquals("new", event(table, "d1", 2).orElseThrow().value().get("kind"));
    }

    @Test
    void writeMultipleAcrossShardKeysIsRejectedBeforeAnyWrite() {
        String table = createEvents();

        OciException e = assertThrows(OciException.class, () -> service.writeMultiple(table, null, List.of(
                putOp(event("d1", 1, "a"), null, false),
                putOp(event("d2", 1, "b"), null, false))));

        assertEquals("InvalidParameter", e.getCode());
        assertTrue(e.getMessage().contains("shard key"), e.getMessage());
        assertTrue(event(table, "d1", 1).isEmpty());
        assertEquals("InvalidParameter", assertThrows(OciException.class,
                () -> service.writeMultiple(table, null, List.of())).getCode());
    }

    @Test
    void writeMultipleAbortRestoresEveryRowItTouched() {
        String table = createEvents();
        String original = service.putRow(table, null, event("d1", 1, "keep"), null, false, null, null, null, null)
                .version();
        service.putRow(table, null, event("d1", 3, "stays"), null, false, null, null, null, null);

        NosqlService.WriteMultipleOutcome outcome = service.writeMultiple(table, null, List.of(
                putOp(event("d1", 1, "overwritten"), null, true),
                putOp(event("d1", 2, "inserted"), null, true),
                deleteOp("d1", 3, null, true),
                putOp(event("d1", 2, "dup"), "IF_ABSENT", true)));

        assertFalse(outcome.success());
        assertEquals(3, outcome.failedIndex());
        assertEquals(1, outcome.results().size());
        assertEquals("inserted", outcome.results().getFirst().existingValue().get("kind"));
        NosqlService.RowRead kept = event(table, "d1", 1).orElseThrow();
        assertEquals("keep", kept.value().get("kind"));
        assertEquals(original, kept.version());
        assertTrue(event(table, "d1", 2).isEmpty());
        assertEquals("stays", event(table, "d1", 3).orElseThrow().value().get("kind"));
    }

    @Test
    void multiDeleteNeedsTheShardKeyAndARangeOnTheNextKeyColumn() {
        String table = createEvents();
        for (int seq = 1; seq <= 6; seq++) {
            service.putRow(table, null, event("d1", seq, "k"), null, false, null, null, null, null);
        }
        service.putRow(table, null, event("d2", 1, "k"), null, false, null, null, null, null);

        assertEquals("InvalidParameter", assertThrows(OciException.class,
                () -> service.multiDelete(table, null, Map.of("seq", 1), null, 0)).getCode());
        assertEquals("InvalidParameter", assertThrows(OciException.class,
                () -> service.multiDelete(table, null, Map.of(), null, 0)).getCode());
        assertEquals("InvalidParameter", assertThrows(OciException.class, () -> service.multiDelete(table, null,
                Map.of("device", "d1"), new NosqlService.KeyRange("kind", "a", true, null, false), 0)).getCode());
        assertEquals("InvalidParameter", assertThrows(OciException.class, () -> service.multiDelete(table, null,
                Map.of("device", "d1", "seq", 1), new NosqlService.KeyRange("seq", 1, true, null, false), 0))
                .getCode());

        NosqlService.MultiDeleteOutcome ranged = service.multiDelete(table, null, Map.of("device", "d1"),
                new NosqlService.KeyRange("seq", 2, false, 4, true), 0);
        assertEquals(new NosqlService.MultiDeleteOutcome(2, false), ranged);
        assertTrue(event(table, "d1", 3).isEmpty());
        assertTrue(event(table, "d1", 2).isPresent());

        NosqlService.MultiDeleteOutcome firstPage = service.multiDelete(table, null, Map.of("device", "d1"), null, 3);
        assertEquals(new NosqlService.MultiDeleteOutcome(3, true), firstPage);
        assertEquals(new NosqlService.MultiDeleteOutcome(1, false),
                service.multiDelete(table, null, Map.of("device", "d1"), null, 3));
        assertTrue(event(table, "d2", 1).isPresent());
    }

    @Test
    void readersWaitForAWriteMultipleAndNeverSeeItsRolledBackRows() throws Exception {
        CountDownLatch paused = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        InMemoryStorage<String, StoredNosqlRow> pausingRows = new InMemoryStorage<>() {
            @Override
            public void put(String key, StoredNosqlRow value) {
                super.put(key, value);
                if ("doomed".equals(value.getValue().get("kind"))) {
                    paused.countDown();
                    try {
                        resume.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(e);
                    }
                }
            }
        };
        EmulatorConfig config = mock(EmulatorConfig.class);
        lenient().when(config.defaultRealm()).thenReturn("oc1");
        lenient().when(config.defaultRegion()).thenReturn("us-ashburn-1");
        lenient().when(config.effectiveBaseUrl()).thenReturn("http://localhost:4599");
        NosqlService locked = new NosqlService(new InMemoryStorage<>(), pausingRows, config,
                new WorkRequestService(new InMemoryStorage<>(), config), clock);
        String table = locked.createTable("events", COMPARTMENT, EVENTS_DDL, null, null, null, null).tableId();
        locked.putRow(table, null, event("d1", 2, "existing"), null, false, null, null, null, null);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<NosqlService.WriteMultipleOutcome> batch = pool.submit(() -> locked.writeMultiple(table, null,
                    List.of(putOp(event("d1", 1, "doomed"), null, true),
                            putOp(event("d1", 2, "dup"), "IF_ABSENT", true))));
            assertTrue(paused.await(5, TimeUnit.SECONDS));

            Future<Optional<NosqlService.RowRead>> read = pool.submit(
                    () -> locked.getRowByKey(table, null, Map.of("device", "d1", "seq", 1)));
            Future<NosqlService.QueryOutcome> query = pool.submit(
                    () -> locked.query(COMPARTMENT, "SELECT * FROM events", false, null));
            assertThrows(TimeoutException.class, () -> read.get(300, TimeUnit.MILLISECONDS));
            resume.countDown();

            assertFalse(batch.get(5, TimeUnit.SECONDS).success());
            assertTrue(read.get(5, TimeUnit.SECONDS).isEmpty());
            assertEquals(List.of("existing"),
                    query.get(5, TimeUnit.SECONDS).items().stream().map(r -> r.get("kind")).toList());
        } finally {
            resume.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void multiDeleteComparesTimestampKeysByInstant() {
        String table = service.createTable("readings", COMPARTMENT, "CREATE TABLE readings (device STRING,"
                + " at TIMESTAMP(3), PRIMARY KEY (SHARD(device), at))", null, null, null, null).tableId();
        for (String at : List.of("2026-01-01T00:00:00Z", "2026-01-01T00:00:00.500Z", "2026-01-01T00:00:01Z")) {
            service.putRow(table, null, Map.of("device", "d1", "at", at), null, false, null, null, null, null);
        }

        NosqlService.MultiDeleteOutcome outcome = service.multiDelete(table, null, Map.of("device", "d1"),
                new NosqlService.KeyRange("at", "2025-12-31T23:59:59.999Z", false, "2026-01-01T00:00:00.700",
                        true), 0);

        assertEquals(new NosqlService.MultiDeleteOutcome(2, false), outcome);
        List<Object> left = service.query(COMPARTMENT, "SELECT * FROM readings", false, null).items().stream()
                .map(r -> r.get("at")).toList();
        assertEquals(List.of("2026-01-01T00:00:01Z"), left);
    }

    private String createReadings() {
        return service.createTable("readings", COMPARTMENT, "CREATE TABLE readings (at TIMESTAMP(3), kind STRING,"
                + " seen RECORD(last TIMESTAMP(3)), PRIMARY KEY (at))", null, null, null, null).tableId();
    }

    private static Map<String, Object> reading(String at, String kind) {
        return Map.of("at", at, "kind", kind, "seen", Map.of("last", at));
    }

    private List<Object> kinds(String where) {
        return service.query(COMPARTMENT, "SELECT kind FROM readings " + where, false, null).items().stream()
                .map(r -> r.get("kind")).toList();
    }

    @Test
    void everySpellingOfATimestampKeyNamesTheSameRow() {
        String table = createReadings();
        put(table, reading("2026-01-01T00:00:00Z", "first"), null, null);
        for (String same : List.of("2026-01-01", "2026-01-01T00:00:00", "2026-01-01T00:00:00.000Z",
                "2026-01-01T02:00:00+02:00", "2026-01-01T00:00:00.0004Z")) {
            assertEquals("first", service.getRow(table, null, List.of("at:" + same)).orElseThrow().value().get("kind"),
                    same);
        }

        put(table, reading("2026-01-01T00:00:00.000Z", "second"), null, null);
        put(table, reading("2026-01-01T00:00:00.001Z", "next"), null, null);
        assertEquals(List.of("second", "next"), kinds(""));

        assertTrue(service.deleteRow(table, null, List.of("at:2026-01-01"), false, null).success());
        assertEquals(List.of("next"), kinds(""));
        OciException e = assertThrows(OciException.class,
                () -> service.getRow(table, null, List.of("at:yesterday")));
        assertEquals("InvalidParameter", e.getCode());
    }

    @Test
    void queriesCompareTimestampsByInstant() {
        String table = createReadings();
        put(table, reading("2026-01-01T00:00:00Z", "a"), null, null);
        put(table, reading("2026-01-01T00:00:00.500Z", "b"), null, null);
        put(table, reading("2026-01-01T02:00:01+02:00", "c"), null, null);

        assertEquals(List.of("a", "b", "c"), kinds(""));
        assertEquals(List.of("c", "b", "a"), kinds("ORDER BY at DESC"));
        assertEquals(List.of("a"), kinds("WHERE at = '2026-01-01'"));
        assertEquals(List.of("b", "c"), kinds("WHERE at > '2026-01-01T00:00:00.000Z'"));
        assertEquals(List.of("a", "b"), kinds("WHERE at BETWEEN '2026-01-01' AND '2026-01-01T00:00:00.5'"));
        assertEquals(List.of("a", "c"), kinds("WHERE at IN ('2026-01-01', '2026-01-01T00:00:01.000Z')"));
        assertEquals(List.of("c"), kinds("WHERE seen.last = '2026-01-01T00:00:01'"));
        assertEquals(List.of(), kinds("WHERE at = 'yesterday'"));
        assertEquals(List.of(Map.of("low", "2026-01-01T00:00:00Z", "high", "2026-01-01T02:00:01+02:00")),
                service.query(COMPARTMENT, "SELECT MIN(at) AS low, MAX(at) AS high FROM readings", false, null)
                        .items());
    }

    @Test
    void aTimestampReadsBackRoundedToItsPrecision() {
        String table = service.createTable("events", COMPARTMENT, "CREATE TABLE events (id INTEGER,"
                + " s TIMESTAMP(0), ms TIMESTAMP(3) DEFAULT '2026-01-01T00:00:00.0006', ns TIMESTAMP(9),"
                + " r RECORD(at TIMESTAMP(3)), l ARRAY(TIMESTAMP(3)), m MAP(TIMESTAMP(3)), PRIMARY KEY (id))",
                null, null, null, null).tableId();
        String written = "2026-01-01T00:00:59.123556789Z";
        String millis = "2026-01-01T00:00:59.124Z";
        put(table, Map.of("id", 1, "s", written, "ms", written, "ns", written, "r", Map.of("at", written),
                "l", List.of(written), "m", Map.of("k", written)), null, null);
        put(table, Map.of("id", 2, "s", "9999-12-31T23:59:59.999999999"), null, null);

        Map<String, Object> row = service.getRow(table, null, List.of("id:1")).orElseThrow().value();
        assertEquals("2026-01-01T00:00:59Z", row.get("s"));
        assertEquals(millis, row.get("ms"));
        assertEquals(written, row.get("ns"));
        assertEquals(Map.of("at", millis), row.get("r"));
        assertEquals(List.of(millis), row.get("l"));
        assertEquals(Map.of("k", millis), row.get("m"));

        Map<String, Object> latest = service.getRow(table, null, List.of("id:2")).orElseThrow().value();
        assertEquals("9999-12-31T23:59:59Z", latest.get("s"));
        assertEquals("2026-01-01T00:00:00.001Z", latest.get("ms"), "a DEFAULT is rounded too");
    }

    @Test
    void valuesThatRoundToOneKeyAreEqualEverywhere() {
        String table = service.createTable("events", COMPARTMENT, "CREATE TABLE events (at TIMESTAMP(3), seq INTEGER,"
                + " PRIMARY KEY (SHARD(at), seq))", null, null, null, null).tableId();
        Map<String, Object> written = Map.of("at", "2026-01-01T00:00:00.1235Z", "seq", 1);
        put(table, written, null, null);

        String rounded = "2026-01-01T00:00:00.124Z";
        assertTrue(service.getRow(table, null, List.of("at:" + rounded, "seq:1")).isPresent());
        for (String where : List.of("at = '" + rounded + "'", "at = '2026-01-01T00:00:00.1244Z'",
                "at >= '" + rounded + "'", "at IN ('" + rounded + "')")) {
            assertEquals(List.of(Map.of("at", rounded, "seq", 1)), service.query(COMPARTMENT, "SELECT * FROM events WHERE " + where, false,
                    null).items(), where);
        }
        assertEquals(List.of(), service.query(COMPARTMENT, "SELECT * FROM events WHERE at < '" + rounded + "'", false,
                null).items());
        assertTrue(service.writeMultiple(table, null, List.of(putOp(written, null, true),
                putOp(Map.of("at", rounded, "seq", 2), null, true))).success());
        assertEquals(new NosqlService.MultiDeleteOutcome(2, false),
                service.multiDelete(table, null, Map.of("at", rounded), null, 0));
    }

    @Test
    void rowsMovedToOneKeyKeepTheLaterOfTwoWritesInOneMillisecond() {
        InMemoryStorage<String, StoredNosqlRow> rawRows = new InMemoryStorage<>();
        String partition = TenancyAwareStorageBackend.regionalPartition("ocid1.tenancy.oc1..t", "us-ashburn-1");
        service = new NosqlService(new TenancyAwareStorageBackend<>(new InMemoryStorage<>(), () -> partition),
                new TenancyAwareStorageBackend<>(rawRows, () -> partition), config, workRequests, clock);
        String table = createReadings();
        // The older row already has the key both end up with.
        savedUnderText(rawRows, partition, table, "2026-01-01T00:00:00Z", "older", "2026-01-02T00:00:00Z", 1);
        savedUnderText(rawRows, partition, table, "2026-01-01", "newer", "2026-01-02T00:00:00Z", 2);

        assertEquals(1, service.rekeyTimestampRows());
        assertEquals(List.of("newer"), kinds(""));
    }

    @Test
    void rowsSavedUnderTheTextOfATimestampKeyAreMovedToItsInstant() {
        InMemoryStorage<String, StoredNosqlTable> rawTables = new InMemoryStorage<>();
        InMemoryStorage<String, StoredNosqlRow> rawRows = new InMemoryStorage<>();
        String partition = TenancyAwareStorageBackend.regionalPartition("ocid1.tenancy.oc1..t", "us-ashburn-1");
        service = new NosqlService(new TenancyAwareStorageBackend<>(rawTables, () -> partition),
                new TenancyAwareStorageBackend<>(rawRows, () -> partition), config, workRequests, clock);
        String table = createReadings();
        savedUnderText(rawRows, partition, table, "2026-01-01T00:00:00.000Z", "newer", "2026-01-02T00:00:00.001Z", 1);
        savedUnderText(rawRows, partition, table, "2026-01-01", "older", "2026-01-02T00:00:00Z", 2);
        savedUnderText(rawRows, partition, table, "2026-01-01T05:00:00", "other", "2026-01-02T00:00:00Z", 3);

        assertEquals(3, service.rekeyTimestampRows());
        assertEquals(0, service.rekeyTimestampRows());

        assertEquals(2, rawRows.keys().size());
        assertEquals(List.of("newer", "other"), kinds(""));
        assertEquals("newer", service.getRow(table, null, List.of("at:2026-01-01T00:00:00Z")).orElseThrow()
                .value().get("kind"));
    }

    private static void savedUnderText(InMemoryStorage<String, StoredNosqlRow> rawRows, String partition,
                                       String table, String at, String kind, String timeModified, long version) {
        StoredNosqlRow row = new StoredNosqlRow();
        row.setTableId(table);
        row.setPrimaryKey("[\"" + at + "\"]");
        row.setValue(new LinkedHashMap<>(reading(at, kind)));
        row.setVersion(Base64.getEncoder().encodeToString(ByteBuffer.allocate(Long.BYTES).putLong(version).array()));
        row.setTimeModified(timeModified);
        rawRows.put(partition + "/" + table + "|" + row.getPrimaryKey(), row);
    }

    @Test
    void tablesAndIndexesEmitTheirEvents() {
        List<OciEvents.Event> events = new ArrayList<>();
        service = new NosqlService(new InMemoryStorage<>(), rows, config, workRequests, clock, events::add);

        String table = createUsers();
        service.updateTable(table, null, "ALTER TABLE users (ADD email STRING)", null, null, null, null);
        service.createIndex(table, null, "nameIdx", List.of(new IndexKey("name", null, null)), null);
        service.deleteIndex(table, null, "nameIdx", null, null);
        service.changeCompartment(table, null, "ocid1.compartment.oc1..other", null);
        service.deleteTable(table, null, null, null);

        List<String> expected = new ArrayList<>();
        for (String operation : List.of("createtable", "altertable", "createindex", "dropindex",
                "changecompartment", "droptable")) {
            expected.add("com.oraclecloud.nosql." + operation + ".begin");
            expected.add("com.oraclecloud.nosql." + operation + ".end");
        }
        assertEquals(expected, events.stream().map(OciEvents.Event::eventType).toList());
        assertTrue(events.stream().allMatch(event -> "users".equals(event.resourceName())
                && table.equals(event.resourceId())), "an index event names its table");
        assertEquals(COMPARTMENT, events.get(8).compartmentId());
        assertEquals("ocid1.compartment.oc1..other", events.get(9).compartmentId());
    }
}
