package io.floci.oci.compat;

import com.oracle.bmc.nosql.NosqlClient;
import com.oracle.bmc.nosql.requests.GetRowRequest;
import oracle.nosql.driver.NoSQLHandle;
import oracle.nosql.driver.TableNotFoundException;
import oracle.nosql.driver.ops.DeleteRequest;
import oracle.nosql.driver.ops.GetRequest;
import oracle.nosql.driver.ops.GetResult;
import oracle.nosql.driver.ops.GetTableRequest;
import oracle.nosql.driver.ops.PutRequest;
import oracle.nosql.driver.ops.PutResult;
import oracle.nosql.driver.ops.QueryRequest;
import oracle.nosql.driver.ops.QueryResult;
import oracle.nosql.driver.ops.TableLimits;
import oracle.nosql.driver.ops.TableRequest;
import oracle.nosql.driver.ops.TableResult;
import oracle.nosql.driver.values.MapValue;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static io.floci.oci.compat.EmulatorFixture.TENANCY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Validates the NoSQL native driver protocol (/V2/nosql/data) with the Oracle NoSQL Java driver. */
class NosqlDriverCompatibilityTest {

    private static NoSQLHandle handle;
    private static NosqlClient rest;

    @BeforeAll
    static void setUp() {
        handle = EmulatorFixture.nosqlDriver();
        rest = EmulatorFixture.nosql();
    }

    @AfterAll
    static void tearDown() {
        handle.close();
        rest.close();
    }

    @Test
    void driverTablesRowsAndQueries() {
        String name = "drv_users_" + System.nanoTime();
        TableResult created = handle.tableRequest(new TableRequest()
                .setStatement("CREATE TABLE " + name + " (id INTEGER, name STRING, info JSON, PRIMARY KEY (id))")
                .setTableLimits(new TableLimits(10, 10, 1)));
        created.waitForCompletion(handle, 30_000, 500);
        assertThat(created.getTableState()).isEqualTo(TableResult.State.ACTIVE);
        assertThat(created.getCompartmentId()).isEqualTo(TENANCY);

        PutResult put = handle.put(new PutRequest().setTableName(name).setValue(new MapValue()
                .put("id", 1).put("name", "ana").putFromJson("info", "{\"city\":\"Lima\"}", null)));
        assertThat(put.getVersion()).isNotNull();
        handle.put(new PutRequest().setTableName(name).setValue(new MapValue().put("id", 2).put("name", "bo")));

        GetResult got = handle.get(new GetRequest().setTableName(name).setKey(new MapValue().put("id", 1)));
        assertThat(got.getValue().getString("name")).isEqualTo("ana");

        Map<String, Object> restValue = rest.getRow(GetRowRequest.builder().tableNameOrId(name)
                .compartmentId(TENANCY).key(List.of("id:1")).build()).getRow().getValue();
        assertThat(restValue).containsEntry("name", "ana");

        try (QueryRequest query = new QueryRequest()
                .setStatement("SELECT id, name FROM " + name + " u WHERE u.info.city = 'Lima'")) {
            QueryResult result = handle.query(query);
            assertThat(result.getResults()).hasSize(1);
            assertThat(result.getResults().get(0).getInt("id")).isEqualTo(1);
        }

        assertThat(handle.delete(new DeleteRequest().setTableName(name)
                .setKey(new MapValue().put("id", 2))).getSuccess()).isTrue();

        TableResult dropped = handle.tableRequest(new TableRequest().setStatement("DROP TABLE " + name));
        dropped.waitForCompletion(handle, 30_000, 500);
        assertThat(dropped.getTableState()).isEqualTo(TableResult.State.DROPPED);
        assertThatThrownBy(() -> handle.getTable(new GetTableRequest().setTableName(name)))
                .isInstanceOf(TableNotFoundException.class);
    }
}
