package io.floci.oci.services.nosql;

import io.floci.oci.testing.TestCompartments;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import oracle.nosql.driver.BatchOperationNumberLimitException;
import oracle.nosql.driver.FieldRange;
import oracle.nosql.driver.NoSQLHandle;
import oracle.nosql.driver.NoSQLHandleConfig;
import oracle.nosql.driver.NoSQLHandleFactory;
import oracle.nosql.driver.ResourceNotFoundException;
import oracle.nosql.driver.TableExistsException;
import oracle.nosql.driver.TableNotFoundException;
import oracle.nosql.driver.TimeToLive;
import oracle.nosql.driver.Version;
import oracle.nosql.driver.iam.SignatureProvider;
import oracle.nosql.driver.kv.StoreAccessTokenProvider;
import oracle.nosql.driver.ops.DeleteRequest;
import oracle.nosql.driver.ops.DeleteResult;
import oracle.nosql.driver.ops.GetIndexesRequest;
import oracle.nosql.driver.ops.GetIndexesResult;
import oracle.nosql.driver.ops.GetRequest;
import oracle.nosql.driver.ops.GetResult;
import oracle.nosql.driver.ops.GetTableRequest;
import oracle.nosql.driver.ops.ListTablesRequest;
import oracle.nosql.driver.ops.ListTablesResult;
import oracle.nosql.driver.ops.MultiDeleteRequest;
import oracle.nosql.driver.ops.MultiDeleteResult;
import oracle.nosql.driver.ops.PrepareRequest;
import oracle.nosql.driver.ops.PrepareResult;
import oracle.nosql.driver.ops.PreparedStatement;
import oracle.nosql.driver.ops.PutRequest;
import oracle.nosql.driver.ops.PutResult;
import oracle.nosql.driver.ops.QueryIterableResult;
import oracle.nosql.driver.ops.QueryRequest;
import oracle.nosql.driver.ops.QueryResult;
import oracle.nosql.driver.ops.TableLimits;
import oracle.nosql.driver.ops.TableRequest;
import oracle.nosql.driver.ops.TableResult;
import oracle.nosql.driver.ops.TableUsageRequest;
import oracle.nosql.driver.ops.TableUsageResult;
import oracle.nosql.driver.ops.WriteMultipleRequest;
import oracle.nosql.driver.ops.WriteMultipleResult;
import oracle.nosql.driver.ops.WriteMultipleResult.OperationResult;
import oracle.nosql.driver.values.FieldValue;
import oracle.nosql.driver.values.IntegerValue;
import oracle.nosql.driver.values.MapValue;
import oracle.nosql.driver.values.TimestampValue;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.URL;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.*;

/** Drives {@code /V2/nosql/data} with the Oracle NoSQL Java driver, the way an application does. */
@QuarkusTest
class NosqlDriverIntegrationTest {

    private static final String TENANCY =
            "ocid1.tenancy.oc1..flocitesttenancy00000000000000000000000000000000000000000";
    private static final int WAIT_MS = 10_000;

    @TestHTTPResource("/")
    URL baseUrl;

    private final List<NoSQLHandle> handles = new ArrayList<>();

    @AfterEach
    void closeHandles() {
        handles.forEach(NoSQLHandle::close);
        handles.clear();
    }

    /** An unsigned, cloudsim-style handle: it works in the tenancy's root compartment. */
    private NoSQLHandle unsignedHandle() {
        NoSQLHandleConfig config = new NoSQLHandleConfig(endpoint());
        config.setAuthorizationProvider(new StoreAccessTokenProvider());
        config.setRequestTimeout(WAIT_MS);
        NoSQLHandle handle = NoSQLHandleFactory.createNoSQLHandle(config);
        handles.add(handle);
        return handle;
    }

    /** A handle that signs every request like the cloud service expects, with a throwaway key. */
    private NoSQLHandle signedHandle(String compartmentId) throws NoSuchAlgorithmException {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair keyPair = generator.generateKeyPair();
        String pem = "-----BEGIN PRIVATE KEY-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(keyPair.getPrivate().getEncoded())
                + "\n-----END PRIVATE KEY-----\n";
        NoSQLHandleConfig config = new NoSQLHandleConfig(endpoint());
        config.setAuthorizationProvider(new SignatureProvider(TENANCY,
                "ocid1.user.oc1..nosqldriveruser", "aa:bb:cc:dd:ee:ff:00:11:22:33:44:55:66:77:88:99", pem, null));
        config.setDefaultCompartment(compartmentId);
        config.setRequestTimeout(WAIT_MS);
        NoSQLHandle handle = NoSQLHandleFactory.createNoSQLHandle(config);
        handles.add(handle);
        return handle;
    }

    private String endpoint() {
        return "http://" + baseUrl.getHost() + ":" + baseUrl.getPort();
    }

    private static TableResult createTable(NoSQLHandle handle, String ddl) {
        TableResult result = handle.tableRequest(new TableRequest().setStatement(ddl)
                .setTableLimits(new TableLimits(10, 10, 1)));
        result.waitForCompletion(handle, WAIT_MS, 100);
        return result;
    }

    private static TableResult ddl(NoSQLHandle handle, String statement) {
        TableResult result = handle.tableRequest(new TableRequest().setStatement(statement));
        result.waitForCompletion(handle, WAIT_MS, 100);
        return result;
    }

    private static PutResult put(NoSQLHandle handle, String table, MapValue value) {
        return handle.put(new PutRequest().setTableName(table).setValue(value));
    }

    private static MapValue user(int id, String name) {
        return new MapValue().put("id", id).put("name", name);
    }

    @Test
    void tableDdlGetTableAndListTables() {
        NoSQLHandle handle = unsignedHandle();
        String name = "drv_tables_" + System.nanoTime();
        String ddl = "CREATE TABLE " + name + " (id INTEGER, name STRING, PRIMARY KEY (id))";

        TableResult created = createTable(handle, ddl);
        assertEquals(TableResult.State.ACTIVE, created.getTableState());
        assertEquals(name, created.getTableName());
        assertThat(created.getTableId(), startsWith("ocid1.nosqltable."));
        assertEquals(TENANCY, created.getCompartmentId());
        assertEquals(10, created.getTableLimits().getReadUnits());
        assertEquals(TableLimits.CapacityMode.PROVISIONED, created.getTableLimits().getMode());

        TableResult fetched = handle.getTable(new GetTableRequest().setTableName(name));
        assertEquals(TableResult.State.ACTIVE, fetched.getTableState());
        assertEquals(ddl, fetched.getDdl());
        assertEquals(created.getTableId(), fetched.getTableId());

        ListTablesResult listed = handle.listTables(new ListTablesRequest());
        assertThat(Arrays.asList(listed.getTables()), hasItem(name));
        assertEquals(listed.getTables().length, listed.getLastReturnedIndex());

        given().queryParam("compartmentId", TENANCY)
            .when().get("/20190828/tables/" + name)
            .then().statusCode(200)
                .body("id", equalTo(created.getTableId()))
                .body("ddlStatement", equalTo(ddl));

        assertThrows(TableExistsException.class, () -> handle.tableRequest(new TableRequest().setStatement(ddl)));
        TableResult same = handle.tableRequest(new TableRequest()
                .setStatement(ddl.replace("CREATE TABLE", "CREATE TABLE IF NOT EXISTS")));
        assertEquals(created.getTableId(), same.getTableId());

        TableResult dropped = ddl(handle, "DROP TABLE " + name);
        assertEquals(TableResult.State.DROPPED, dropped.getTableState());
        assertThrows(TableNotFoundException.class, () -> handle.getTable(new GetTableRequest().setTableName(name)));
        TableResult droppedAgain = handle.tableRequest(new TableRequest()
                .setStatement("DROP TABLE IF EXISTS " + name));
        assertEquals(TableResult.State.DROPPED, droppedAgain.getTableState());
    }

    @Test
    void alterTableAndIndexes() {
        NoSQLHandle handle = unsignedHandle();
        String name = "drv_idx_" + System.nanoTime();
        createTable(handle, "CREATE TABLE " + name + " (id INTEGER, name STRING, info JSON, PRIMARY KEY (id))");

        TableResult altered = ddl(handle, "ALTER TABLE " + name + " (ADD age INTEGER)");
        assertEquals(TableResult.State.ACTIVE, altered.getTableState());

        ddl(handle, "CREATE INDEX byName ON " + name + " (name)");
        GetIndexesResult indexes = handle.getIndexes(new GetIndexesRequest().setTableName(name));
        assertEquals(1, indexes.getIndexes().length);
        assertEquals("byName", indexes.getIndexes()[0].getIndexName());
        assertArrayEquals(new String[] {"name"}, indexes.getIndexes()[0].getFieldNames());

        ddl(handle, "DROP INDEX byName ON " + name);
        assertEquals(0, handle.getIndexes(new GetIndexesRequest().setTableName(name)).getIndexes().length);

        TableResult resized = handle.tableRequest(new TableRequest().setTableName(name)
                .setTableLimits(new TableLimits(20, 30, 2)));
        assertEquals(20, resized.getTableLimits().getReadUnits());
        assertEquals(30, resized.getTableLimits().getWriteUnits());
    }

    @Test
    void putGetDeleteWithConditionsAndVersions() {
        NoSQLHandle handle = unsignedHandle();
        String name = "drv_rows_" + System.nanoTime();
        createTable(handle, "CREATE TABLE " + name + " (id INTEGER, name STRING, info JSON, big LONG,"
                + " ts TIMESTAMP(3), data BINARY, PRIMARY KEY (id))");

        MapValue row = user(1, "ana").put("big", 1L << 40)
                .put("ts", new TimestampValue("2026-01-02T03:04:05.6775Z"))
                .put("data", new byte[] {1, 2, 3})
                .putFromJson("info", "{\"city\":\"Lima\",\"tags\":[1,2],\"none\":null}", null);
        PutResult first = put(handle, name, row);
        assertNotNull(first.getVersion());

        GetResult got = handle.get(new GetRequest().setTableName(name).setKey(new MapValue().put("id", 1)));
        assertNotNull(got.getValue());
        assertEquals("ana", got.getValue().getString("name"));
        assertEquals(1L << 40, got.getValue().getLong("big"));
        assertEquals("Lima", got.getValue().get("info").asMap().getString("city"));
        assertTrue(got.getValue().get("info").asMap().get("none").isJsonNull());
        assertArrayEquals(new byte[] {1, 2, 3}, got.getValue().getBinary("data"));
        assertTrue(got.getValue().get("ts").isTimestamp());
        assertEquals(new TimestampValue("2026-01-02T03:04:05.678Z"), got.getValue().get("ts"));
        assertArrayEquals(first.getVersion().getBytes(), got.getVersion().getBytes());
        assertTrue(got.getModificationTime() > 0);

        PutResult absent = handle.put(new PutRequest().setTableName(name).setValue(user(1, "again"))
                .setOption(PutRequest.Option.IfAbsent).setReturnRow(true));
        assertNull(absent.getVersion());
        assertEquals("ana", absent.getExistingValue().getString("name"));

        PutResult second = put(handle, name, user(1, "bea"));
        Version stale = first.getVersion();
        PutResult staleWrite = handle.put(new PutRequest().setTableName(name).setValue(user(1, "cid"))
                .setOption(PutRequest.Option.IfVersion).setMatchVersion(stale));
        assertNull(staleWrite.getVersion());
        PutResult freshWrite = handle.put(new PutRequest().setTableName(name).setValue(user(1, "dee"))
                .setOption(PutRequest.Option.IfVersion).setMatchVersion(second.getVersion()));
        assertNotNull(freshWrite.getVersion());

        PutResult present = handle.put(new PutRequest().setTableName(name).setValue(user(2, "eve"))
                .setOption(PutRequest.Option.IfPresent));
        assertNull(present.getVersion());

        DeleteResult staleDelete = handle.delete(new DeleteRequest().setTableName(name)
                .setKey(new MapValue().put("id", 1)).setMatchVersion(stale));
        assertFalse(staleDelete.getSuccess());
        DeleteResult deleted = handle.delete(new DeleteRequest().setTableName(name)
                .setKey(new MapValue().put("id", 1)));
        assertTrue(deleted.getSuccess());
        assertFalse(handle.delete(new DeleteRequest().setTableName(name)
                .setKey(new MapValue().put("id", 1))).getSuccess());
        assertNull(handle.get(new GetRequest().setTableName(name).setKey(new MapValue().put("id", 1))).getValue());
    }

    @Test
    void identityColumnAndTtl() {
        NoSQLHandle handle = unsignedHandle();
        String name = "drv_ident_" + System.nanoTime();
        createTable(handle, "CREATE TABLE " + name + " (id LONG GENERATED ALWAYS AS IDENTITY, name STRING,"
                + " PRIMARY KEY (id))");
        PutResult generated = handle.put(new PutRequest().setTableName(name)
                .setValue(new MapValue().put("name", "auto")).setTTL(TimeToLive.ofHours(5)));
        assertNotNull(generated.getVersion());
        assertEquals(1L, generated.getGeneratedValue().getLong());

        GetResult got = handle.get(new GetRequest().setTableName(name).setKey(new MapValue().put("id", 1L)));
        assertEquals("auto", got.getValue().getString("name"));
        assertEquals(5 * 3_600_000L, got.getExpirationTime() - got.getModificationTime());
    }

    @Test
    void queriesPrepareBindAndPage() {
        NoSQLHandle handle = unsignedHandle();
        String name = "drv_query_" + System.nanoTime();
        createTable(handle, "CREATE TABLE " + name + " (id INTEGER, name STRING, PRIMARY KEY (id))");
        for (int i = 1; i <= 5; i++) {
            put(handle, name, user(i, "user" + i));
        }

        QueryRequest simple = new QueryRequest().setStatement("SELECT * FROM " + name + " WHERE id > 2");
        QueryResult result = handle.query(simple);
        assertEquals(List.of(3, 4, 5), result.getResults().stream().map(r -> r.getInt("id")).toList());
        assertTrue(simple.isDone());

        List<Integer> paged = new ArrayList<>();
        try (QueryRequest request = new QueryRequest().setStatement("SELECT id FROM " + name).setLimit(2);
             QueryIterableResult iterable = handle.queryIterable(request)) {
            for (MapValue value : iterable) {
                paged.add(value.getInt("id"));
            }
        }
        assertEquals(List.of(1, 2, 3, 4, 5), paged);

        PrepareResult prepared = handle.prepare(new PrepareRequest()
                .setStatement("DECLARE $id INTEGER; SELECT name FROM " + name + " WHERE id = $id"));
        PreparedStatement statement = prepared.getPreparedStatement();
        statement.setVariable("$id", new IntegerValue(4));
        QueryResult bound = handle.query(new QueryRequest().setPreparedStatement(statement));
        assertEquals(1, bound.getResults().size());
        assertEquals("user4", bound.getResults().get(0).getString("name"));

        assertThrows(IllegalArgumentException.class,
                () -> handle.query(new QueryRequest().setStatement("SELEC nonsense")));
        assertThrows(TableNotFoundException.class,
                () -> handle.query(new QueryRequest().setStatement("SELECT * FROM missing_" + System.nanoTime())));
    }

    @Test
    void queryExpressionsKeepTheirOwnTypeWhateverTheirName() {
        NoSQLHandle handle = unsignedHandle();
        String name = "drv_exprtype_" + System.nanoTime();
        createTable(handle, "CREATE TABLE " + name + " (id INTEGER, name STRING, PRIMARY KEY (id))");
        put(handle, name, user(3, "three"));

        MapValue plain = handle.query(new QueryRequest().setStatement(
                "SELECT id, t.id AS tid FROM " + name + " t")).getResults().getFirst();
        assertEquals(FieldValue.Type.INTEGER, plain.get("id").getType());
        assertEquals(FieldValue.Type.INTEGER, plain.get("tid").getType());

        MapValue divided = handle.query(new QueryRequest().setStatement(
                "SELECT id / 2 AS id FROM " + name)).getResults().getFirst();
        assertEquals(FieldValue.Type.DOUBLE, divided.get("id").getType());
        assertEquals(1.5, divided.getDouble("id"));

        MapValue large = handle.query(new QueryRequest().setStatement(
                "SELECT id * 10000000000 AS id, name AS id2 FROM " + name)).getResults().getFirst();
        assertEquals(FieldValue.Type.LONG, large.get("id").getType());
        assertEquals(30_000_000_000L, large.getLong("id"));
        assertEquals("three", large.getString("id2"));
    }

    @Test
    void minAndMaxOverAColumnKeepItsType() {
        NoSQLHandle handle = unsignedHandle();
        String name = "drv_minmax_" + System.nanoTime();
        createTable(handle, "CREATE TABLE " + name + " (id INTEGER, ts TIMESTAMP(3), PRIMARY KEY (id))");
        handle.put(new PutRequest().setTableName(name).setValue(new MapValue().put("id", 1)
                .put("ts", new TimestampValue("2026-01-01T00:00:00.000Z"))));
        handle.put(new PutRequest().setTableName(name).setValue(new MapValue().put("id", 2)
                .put("ts", new TimestampValue("2026-06-01T00:00:00.000Z"))));

        MapValue result = handle.query(new QueryRequest().setStatement(
                "SELECT MIN(ts) AS ts, MAX(ts) AS latest, MAX(id) AS top FROM " + name)).getResults().getFirst();

        assertEquals(FieldValue.Type.TIMESTAMP, result.get("ts").getType());
        assertEquals(FieldValue.Type.TIMESTAMP, result.get("latest").getType());
        assertEquals(FieldValue.Type.INTEGER, result.get("top").getType());
        assertEquals(2, result.getInt("top"));
    }

    @Test
    void driverAndRestShareRows() {
        NoSQLHandle handle = unsignedHandle();
        String name = "drv_shared_" + System.nanoTime();
        createTable(handle, "CREATE TABLE " + name + " (id INTEGER, name STRING, PRIMARY KEY (id))");
        put(handle, name, user(1, "from-driver"));

        given().queryParam("compartmentId", TENANCY).queryParam("key", "id:1")
            .when().get("/20190828/tables/" + name + "/rows")
            .then().statusCode(200)
                .body("value.name", equalTo("from-driver"));

        given().contentType("application/json")
                .body(Map.of("compartmentId", TENANCY, "value", Map.of("id", 2, "name", "from-rest")))
            .when().put("/20190828/tables/" + name + "/rows")
            .then().statusCode(200);
        GetResult got = handle.get(new GetRequest().setTableName(name).setKey(new MapValue().put("id", 2)));
        assertEquals("from-rest", got.getValue().getString("name"));
    }

    @Test
    void missingTableIsTableNotFound() {
        NoSQLHandle handle = unsignedHandle();
        String name = "drv_missing_" + System.nanoTime();
        assertThrows(TableNotFoundException.class,
                () -> handle.get(new GetRequest().setTableName(name).setKey(new MapValue().put("id", 1))));
        assertThrows(TableNotFoundException.class, () -> put(handle, name, user(1, "x")));
        assertThrows(TableNotFoundException.class, () -> handle.tableRequest(new TableRequest()
                .setStatement("DROP TABLE " + name)));
    }

    @Test
    void signedRequestsUseTheCompartmentHeader() throws NoSuchAlgorithmException {
        String compartment = TestCompartments.create("itnosqldriver");
        NoSQLHandle handle = signedHandle(compartment);
        String name = "drv_signed_" + System.nanoTime();
        TableResult created = createTable(handle,
                "CREATE TABLE " + name + " (id INTEGER, name STRING, PRIMARY KEY (id))");
        assertEquals(compartment, created.getCompartmentId());
        put(handle, name, user(7, "signed"));

        given().queryParam("compartmentId", compartment).queryParam("key", "id:7")
            .when().get("/20190828/tables/" + name + "/rows")
            .then().statusCode(200)
                .body("value.name", equalTo("signed"));
        given().queryParam("compartmentId", TENANCY)
            .when().get("/20190828/tables/" + name)
            .then().statusCode(404);
        assertThrows(TableNotFoundException.class,
                () -> unsignedHandle().getTable(new GetTableRequest().setTableName(name)));
    }

    @Test
    void otherSerialVersionsAreUnsupportedProtocol() {
        byte[] response = given().contentType("application/octet-stream")
                .header("x-nosql-request-id", "42")
                .body(new byte[] {0, 3, 1})
            .when().post("/V2/nosql/data")
            .then().statusCode(200)
                .header("x-nosql-request-id", "42")
                .header("opc-request-id", notNullValue())
                .contentType("application/octet-stream")
                .extract().asByteArray();
        assertEquals(24, response[0]);
    }

    @Test
    void unknownCompartmentIsRefused() throws NoSuchAlgorithmException {
        NoSQLHandle handle = signedHandle("ocid1.compartment.oc1..doesnotexist");
        assertThrows(ResourceNotFoundException.class,
                () -> handle.listTables(new ListTablesRequest()));
    }

    private static final String EVENTS_COLUMNS = " (device STRING, seq INTEGER, kind STRING,"
            + " PRIMARY KEY (SHARD(device), seq))";

    private static MapValue event(String device, int seq, String kind) {
        return new MapValue().put("device", device).put("seq", seq).put("kind", kind);
    }

    private static MapValue eventKey(String device, int seq) {
        return new MapValue().put("device", device).put("seq", seq);
    }

    private static GetResult getEvent(NoSQLHandle handle, String table, String device, int seq) {
        return handle.get(new GetRequest().setTableName(table).setKey(eventKey(device, seq)));
    }

    @Test
    void writeMultipleAppliesPutsAndDeletesWithVersions() {
        NoSQLHandle handle = unsignedHandle();
        String name = "drv_wm_" + System.nanoTime();
        createTable(handle, "CREATE TABLE " + name + EVENTS_COLUMNS);
        PutResult first = put(handle, name, event("d1", 1, "old"));
        put(handle, name, event("d1", 9, "gone"));

        WriteMultipleResult result = handle.writeMultiple(new WriteMultipleRequest()
                .add(new PutRequest().setTableName(name).setValue(event("d1", 2, "new")), true)
                .add(new PutRequest().setTableName(name).setValue(event("d1", 1, "upd"))
                        .setOption(PutRequest.Option.IfVersion).setMatchVersion(first.getVersion()), true)
                .add(new PutRequest().setTableName(name).setValue(event("d1", 2, "dup"))
                        .setOption(PutRequest.Option.IfAbsent).setReturnRow(true), false)
                .add(new DeleteRequest().setTableName(name).setKey(eventKey("d1", 9)), true)
                .add(new DeleteRequest().setTableName(name).setKey(eventKey("d1", 1))
                        .setMatchVersion(first.getVersion()), false));

        assertTrue(result.getSuccess());
        assertEquals(-1, result.getFailedOperationIndex());
        List<OperationResult> results = result.getResults();
        assertEquals(5, results.size());
        assertTrue(results.get(0).getSuccess());
        assertNotNull(results.get(0).getVersion());
        assertTrue(results.get(1).getSuccess());
        assertFalse(results.get(2).getSuccess());
        assertNull(results.get(2).getVersion());
        assertEquals("new", results.get(2).getExistingValue().getString("kind"));
        assertTrue(results.get(3).getSuccess());
        assertFalse(results.get(4).getSuccess());

        GetResult updated = getEvent(handle, name, "d1", 1);
        assertEquals("upd", updated.getValue().getString("kind"));
        assertArrayEquals(results.get(1).getVersion().getBytes(), updated.getVersion().getBytes());
        assertEquals("new", getEvent(handle, name, "d1", 2).getValue().getString("kind"));
        assertNull(getEvent(handle, name, "d1", 9).getValue());
    }

    @Test
    void writeMultipleAbortsAndRollsBackOnAFailedOperation() {
        NoSQLHandle handle = unsignedHandle();
        String name = "drv_wm_abort_" + System.nanoTime();
        createTable(handle, "CREATE TABLE " + name + EVENTS_COLUMNS);
        PutResult existing = put(handle, name, event("d1", 1, "keep"));

        WriteMultipleResult result = handle.writeMultiple(new WriteMultipleRequest()
                .add(new PutRequest().setTableName(name).setValue(event("d1", 2, "rolled-back")), true)
                .add(new DeleteRequest().setTableName(name).setKey(eventKey("d1", 1)), true)
                .add(new PutRequest().setTableName(name).setValue(event("d1", 2, "dup"))
                        .setOption(PutRequest.Option.IfAbsent).setReturnRow(true), true));

        assertFalse(result.getSuccess());
        assertEquals(2, result.getFailedOperationIndex());
        OperationResult failed = result.getFailedOperationResult();
        assertFalse(failed.getSuccess());
        assertEquals("rolled-back", failed.getExistingValue().getString("kind"));
        assertNull(getEvent(handle, name, "d1", 2).getValue());
        GetResult kept = getEvent(handle, name, "d1", 1);
        assertEquals("keep", kept.getValue().getString("kind"));
        assertArrayEquals(existing.getVersion().getBytes(), kept.getVersion().getBytes());
    }

    @Test
    void writeMultipleEnforcesTheShardKeyAndTheOperationLimit() {
        NoSQLHandle handle = unsignedHandle();
        String name = "drv_wm_limits_" + System.nanoTime();
        createTable(handle, "CREATE TABLE " + name + EVENTS_COLUMNS);

        IllegalArgumentException crossShard = assertThrows(IllegalArgumentException.class,
                () -> handle.writeMultiple(new WriteMultipleRequest()
                        .add(new PutRequest().setTableName(name).setValue(event("d1", 1, "a")), false)
                        .add(new PutRequest().setTableName(name).setValue(event("d2", 1, "b")), false)));
        assertThat(crossShard.getMessage(), containsString("shard key"));
        assertNull(getEvent(handle, name, "d1", 1).getValue());

        WriteMultipleRequest tooMany = new WriteMultipleRequest();
        for (int seq = 0; seq <= 50; seq++) {
            tooMany.add(new PutRequest().setTableName(name).setValue(event("d1", seq, "x")), false);
        }
        assertThrows(BatchOperationNumberLimitException.class, () -> handle.writeMultiple(tooMany));
        assertNull(getEvent(handle, name, "d1", 0).getValue());
    }

    @Test
    void multiDeleteByShardKeyWithARangeAndAContinuation() {
        NoSQLHandle handle = unsignedHandle();
        String name = "drv_md_" + System.nanoTime();
        createTable(handle, "CREATE TABLE " + name + EVENTS_COLUMNS);
        for (int seq = 1; seq <= 10; seq++) {
            put(handle, name, event("d1", seq, "k"));
        }
        put(handle, name, event("d2", 1, "other"));

        MultiDeleteResult ranged = handle.multiDelete(new MultiDeleteRequest().setTableName(name)
                .setKey(new MapValue().put("device", "d1"))
                .setRange(new FieldRange("seq").setStart(new IntegerValue(3), true)
                        .setEnd(new IntegerValue(5), false)));
        assertEquals(2, ranged.getNumDeletions());
        assertNull(ranged.getContinuationKey());
        assertNull(getEvent(handle, name, "d1", 3).getValue());
        assertNull(getEvent(handle, name, "d1", 4).getValue());
        assertNotNull(getEvent(handle, name, "d1", 5).getValue());

        int deleted = 0;
        int calls = 0;
        byte[] continuation = null;
        do {
            MultiDeleteResult page = handle.multiDelete(new MultiDeleteRequest().setTableName(name)
                    .setKey(new MapValue().put("device", "d1")).setMaxWriteKB(3)
                    .setContinuationKey(continuation));
            deleted += page.getNumDeletions();
            continuation = page.getContinuationKey();
            calls++;
        } while (continuation != null);
        assertEquals(8, deleted);
        assertEquals(3, calls);
        assertNull(getEvent(handle, name, "d1", 10).getValue());
        assertEquals("other", getEvent(handle, name, "d2", 1).getValue().getString("kind"));

        assertThrows(IllegalArgumentException.class, () -> handle.multiDelete(new MultiDeleteRequest()
                .setTableName(name).setKey(new MapValue().put("seq", 1))));
    }

    @Test
    void getTableUsageReturnsZeroUsageRecordsByMinute() {
        NoSQLHandle handle = unsignedHandle();
        String name = "drv_usage_" + System.nanoTime();
        createTable(handle, "CREATE TABLE " + name + " (id INTEGER, name STRING, PRIMARY KEY (id))");

        TableUsageResult latest = handle.getTableUsage(new TableUsageRequest().setTableName(name));
        assertEquals(name, latest.getTableName());
        assertEquals(1, latest.getUsageRecords().length);
        assertEquals(60, latest.getUsageRecords()[0].getSecondsInPeriod());
        assertEquals(0, latest.getUsageRecords()[0].getReadUnits());

        TableUsageRequest range = new TableUsageRequest().setTableName(name)
                .setStartTime("2025-12-31T23:00:00").setEndTime("2025-12-31T23:10:00").setLimit(4);
        TableUsageResult firstPage = handle.getTableUsage(range);
        assertEquals(4, firstPage.getUsageRecords().length);
        assertEquals(new TimestampValue("2025-12-31T23:00:00").getLong(),
                firstPage.getUsageRecords()[0].getStartTime());
        assertEquals(4, firstPage.getLastReturnedIndex());
        TableUsageResult lastPage = handle.getTableUsage(range.setStartIndex(8));
        assertEquals(2, lastPage.getUsageRecords().length);
        assertEquals(10, lastPage.getLastReturnedIndex());

        assertThrows(TableNotFoundException.class, () -> handle.getTableUsage(new TableUsageRequest()
                .setTableName("drv_usage_missing_" + System.nanoTime())));
    }

    @Test
    void dmlStatementsRunAndPrepare() {
        NoSQLHandle handle = unsignedHandle();
        String name = "drv_dml_" + System.nanoTime();
        createTable(handle, "CREATE TABLE " + name + " (id INTEGER, name STRING, seen TIMESTAMP(3), big LONG,"
                + " PRIMARY KEY (id))");

        PreparedStatement insert = handle.prepare(new PrepareRequest().setStatement("DECLARE $id INTEGER;"
                + " $seen TIMESTAMP(3); INSERT INTO " + name + " VALUES ($id, 'new', $seen, 5)"))
                .getPreparedStatement();
        assertTrue(insert.doesWrites());
        assertTrue(handle.query(new QueryRequest().setStatement("SELECT * FROM " + name)).getResults().isEmpty());
        for (int id = 1; id <= 3; id++) {
            insert.setVariable("$id", new IntegerValue(id));
            insert.setVariable("$seen", new TimestampValue("2026-01-02T03:04:05.678"));
            QueryResult inserted = handle.query(new QueryRequest().setPreparedStatement(insert));
            assertEquals(1, inserted.getResults().getFirst().getInt("NumRowsInserted"));
            assertEquals(1, inserted.getWriteKB());
        }

        QueryResult updated = handle.query(new QueryRequest().setStatement("UPDATE " + name
                + " SET name = 'changed' WHERE id = 2 RETURNING *"));
        MapValue row = updated.getResults().getFirst();
        assertEquals("changed", row.getString("name"));
        assertEquals(FieldValue.Type.LONG, row.get("big").getType());
        assertEquals(FieldValue.Type.TIMESTAMP, row.get("seen").getType());
        assertEquals(1, handle.query(new QueryRequest().setStatement("UPDATE " + name + " SET big = 6 WHERE id = 1"))
                .getResults().getFirst().getInt("NumRowsUpdated"));

        assertThrows(IllegalArgumentException.class, () -> handle.query(new QueryRequest()
                .setStatement("UPDATE " + name + " SET id = 9 WHERE id = 1")));

        QueryRequest delete = new QueryRequest().setStatement("DELETE FROM " + name + " WHERE id < 3").setLimit(1);
        QueryResult deleted = handle.query(delete);
        assertEquals(FieldValue.Type.LONG, deleted.getResults().getFirst().get("numRowsDeleted").getType());
        assertEquals(2, deleted.getResults().getFirst().getLong("numRowsDeleted"));
        assertTrue(delete.isDone());
        assertEquals(List.of(3), handle.query(new QueryRequest().setStatement("SELECT id FROM " + name))
                .getResults().stream().map(r -> r.getInt("id")).toList());
    }
}
