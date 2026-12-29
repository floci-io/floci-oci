package io.floci.oci.services.nosql.query;

import io.floci.oci.services.nosql.query.NosqlQueryParser.DeleteStatement;
import io.floci.oci.services.nosql.query.NosqlQueryParser.Expr;
import io.floci.oci.services.nosql.query.NosqlQueryParser.InsertStatement;
import io.floci.oci.services.nosql.query.NosqlQueryParser.Literal;
import io.floci.oci.services.nosql.query.NosqlQueryParser.PathExpr;
import io.floci.oci.services.nosql.query.NosqlQueryParser.SelectQuery;
import io.floci.oci.services.nosql.query.NosqlQueryParser.UpdateStatement;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;

import static org.junit.jupiter.api.Assertions.*;

class NosqlQueryEvaluatorTest {

    private static final List<String> COLUMNS = List.of("id", "name", "age", "info");

    private static Map<String, Object> row(int id, String name, Object age, Map<String, Object> info) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id);
        row.put("name", name);
        row.put("age", age);
        row.put("info", info);
        return row;
    }

    private static final List<Map<String, Object>> ROWS = List.of(
            row(1, "ana", 31, Map.of("city", "Lima", "tier", 2)),
            row(2, "bo", 25, Map.of("city", "Oslo")),
            row(3, "cy", null, Map.of("city", "Lima", "tier", 1)),
            row(4, "di", 40.5, null),
            row(5, "ed", "unknown", Map.of("city", "Rome", "tier", 3)));

    private static List<Map<String, Object>> run(String sql) {
        return run(sql, Map.of());
    }

    private static List<Map<String, Object>> run(String sql, Map<String, Object> variables) {
        return new NosqlQueryEvaluator(NosqlQueryParser.parse(sql), variables, COLUMNS).execute(ROWS);
    }

    private static List<Object> ids(List<Map<String, Object>> results) {
        return results.stream().map(r -> r.get("id")).toList();
    }

    @Test
    void selectStarProjectsEveryColumn() {
        List<Map<String, Object>> results = run("SELECT * FROM users");
        assertEquals(5, results.size());
        assertEquals(COLUMNS, List.copyOf(results.getFirst().keySet()));
    }

    @Test
    void nestedWhereWithJsonPaths() {
        assertEquals(List.of(1, 3), ids(run("SELECT id FROM users u WHERE u.info.city = 'Lima'"
                + " AND (u.info.tier < 3 OR u.age IS NULL)")));
        assertEquals(List.of(5), ids(run("SELECT id FROM users WHERE NOT (info.city = 'Lima' OR"
                + " info.city = \"Oslo\") AND EXISTS info.tier")));
        assertEquals(List.of(2, 4), ids(run("SELECT id FROM users $u WHERE NOT EXISTS $u.info.tier")));
        assertEquals(List.of(1, 2), ids(run("SELECT id FROM users WHERE age BETWEEN 20 AND 35")));
        assertEquals(List.of(2, 5), ids(run("SELECT id FROM users WHERE name IN ('bo', 'ed', 'zz')")));
        assertEquals(List.of(3), ids(run("SELECT id FROM users WHERE age IS NULL")));
    }

    @Test
    void comparisonsWithNullOrMissingAreUnknown() {
        assertEquals(List.of(), ids(run("SELECT id FROM users WHERE info.missing = 1")));
        assertEquals(List.of(), ids(run("SELECT id FROM users WHERE info.missing != 1")));
        assertEquals(List.of(1, 2, 4), ids(run("SELECT id FROM users WHERE age > 1")));
    }

    @Test
    void mixedTypeOrderByPutsNumbersBeforeStringsAndNullsLast() {
        assertEquals(List.of(2, 1, 4, 5, 3), ids(run("SELECT id, age FROM users ORDER BY age")));
        assertEquals(List.of(3, 5, 4, 1, 2), ids(run("SELECT id FROM users ORDER BY age DESC")));
        assertEquals(List.of(3, 2, 1, 4, 5), ids(run("SELECT id FROM users ORDER BY age NULLS FIRST")));
    }

    @Test
    void limitAndOffset() {
        assertEquals(List.of(2, 3), ids(run("SELECT id FROM users ORDER BY id LIMIT 2 OFFSET 1")));
        assertEquals(List.of(), ids(run("SELECT id FROM users OFFSET 10")));
    }

    @Test
    void declaredVariablesBind() {
        Map<String, Object> variables = new HashMap<>();
        variables.put("$city", "Lima");
        variables.put("n", 1);
        assertEquals(List.of(3), ids(run("DECLARE $city STRING; $n INTEGER; SELECT id FROM users"
                + " WHERE info.city = $city ORDER BY id DESC LIMIT $n", variables)));
        assertThrows(NosqlSyntaxException.class,
                () -> run("DECLARE $city STRING; SELECT id FROM users WHERE info.city = $city"));
    }

    @Test
    void aggregates() {
        Map<String, Object> result = run("SELECT count(*), count(age) AS aged, min(id), max(id), sum(id),"
                + " avg(id) FROM users").getFirst();
        assertEquals(5, result.get("Column_1"));
        assertEquals(4, result.get("aged"));
        assertEquals(1, result.get("Column_3"));
        assertEquals(5, result.get("Column_4"));
        assertEquals(15L, result.get("Column_5"));
        assertEquals(3.0, result.get("Column_6"));
        assertEquals(2, run("SELECT count(*) FROM users WHERE info.city = 'Lima'").getFirst().get("Column_1"));
    }

    @Test
    void integerOverflowWidensToNumberInsteadOfWrapping() {
        long big = 4611686018427387904L;
        List<Map<String, Object>> rows = List.of(Map.of("id", 1, "v", big), Map.of("id", 2, "v", big));
        List<String> columns = List.of("id", "v");
        BigDecimal twice = BigDecimal.valueOf(big).multiply(BigDecimal.valueOf(2));

        Map<String, Object> sum = new NosqlQueryEvaluator(NosqlQueryParser.parse("SELECT sum(v) FROM t"),
                Map.of(), columns).execute(rows).getFirst();
        assertEquals(twice, sum.get("Column_1"));

        Map<String, Object> first = new NosqlQueryEvaluator(NosqlQueryParser.parse("SELECT v + v AS added,"
                + " v * 2 AS doubled, v * 2 - v AS back, -v - v - v AS negative, v - 1 AS small FROM t WHERE id = 1"),
                Map.of(), columns).execute(rows).getFirst();
        assertEquals(twice, first.get("added"));
        assertEquals(twice, first.get("doubled"));
        assertEquals(new BigDecimal(big), first.get("back"));
        assertEquals(BigDecimal.valueOf(big).multiply(BigDecimal.valueOf(3)).negate(), first.get("negative"));
        assertEquals(big - 1, first.get("small"));

        Map<String, Object> minimum = new NosqlQueryEvaluator(NosqlQueryParser.parse("SELECT -v AS n FROM t"
                + " WHERE id = 1"), Map.of(), columns).execute(List.of(Map.of("id", 1, "v", Long.MIN_VALUE)))
                .getFirst();
        assertEquals(BigDecimal.valueOf(Long.MIN_VALUE).negate(), minimum.get("n"));
    }

    @Test
    void projectionNamesAndArithmetic() {
        Map<String, Object> first = run("SELECT u.info.city, id * 10 AS scaled, id + 1 FROM users u"
                + " WHERE id = 1").getFirst();
        assertEquals("Lima", first.get("city"));
        assertEquals(10, first.get("scaled"));
        assertEquals(2, first.get("Column_3"));
    }

    @Test
    void unsupportedStatementsAreRejected() {
        assertThrows(NosqlSyntaxException.class, () -> NosqlQueryParser.parse("UPDATE users SET age = 1"));
        assertThrows(NosqlSyntaxException.class,
                () -> NosqlQueryParser.parse("SELECT name, count(*) FROM users GROUP BY name"));
        assertThrows(NosqlSyntaxException.class, () -> NosqlQueryParser.parse("SELECT id, count(*) FROM users"));
        assertThrows(NosqlSyntaxException.class, () -> NosqlQueryParser.parse("SELECT FROM users"));
    }

    private static String refusal(String sql) {
        return assertThrows(NosqlSyntaxException.class, () -> NosqlQueryParser.parseStatement(sql), sql).getMessage();
    }

    @Test
    void insertStatementsParse() {
        InsertStatement insert = assertInstanceOf(InsertStatement.class, NosqlQueryParser.parseStatement(
                "DECLARE $n STRING; INSERT INTO users AS u (id, name, age) VALUES (1, $n, DEFAULT)"
                        + " SET TTL 2 * 3 HOURS RETURNING u.id, name AS who"));
        assertFalse(insert.upsert());
        assertEquals("users", insert.tableName());
        assertEquals("u", insert.scope().alias());
        assertEquals(Map.of("$n", "STRING"), insert.scope().declared());
        assertEquals(List.of("id", "name", "age"), insert.columns());
        assertEquals(new Literal(1), insert.values().getFirst());
        assertNull(insert.values().get(2));
        assertTrue(insert.ttl().hours());
        assertEquals("who", insert.projection().items().get(1).alias());

        InsertStatement upsert = assertInstanceOf(InsertStatement.class, NosqlQueryParser.parseStatement(
                "upsert into users values (1, 'a', 2, {\"a\" : [1, null]}) set ttl using table default"));
        assertTrue(upsert.upsert());
        assertNull(upsert.columns());
        assertNull(upsert.ttl().amount());
        assertNull(upsert.projection());
    }

    @Test
    void updateStatementsParse() {
        UpdateStatement update = assertInstanceOf(UpdateStatement.class, NosqlQueryParser.parseStatement(
                "UPDATE users $u SET $u.age = age + 1, name = 'x', SET ttl = 3, SET TTL 1 DAYS, SET TTL 4 D"
                        + " WHERE id = 1 RETURNING *"));
        assertEquals("$u", update.scope().alias());
        assertEquals(List.of(List.of("$u", "age"), List.of("name"), List.of("ttl")),
                update.sets().stream().map(set -> set.target().steps()).toList());
        assertEquals(new Literal(4), update.ttl().amount());
        assertFalse(update.ttl().hours());
        assertNotNull(update.scope().where());
        assertNull(update.projection().items());
    }

    @Test
    void deleteStatementsParse() {
        DeleteStatement all = assertInstanceOf(DeleteStatement.class,
                NosqlQueryParser.parseStatement("DELETE FROM users"));
        assertNull(all.scope().where());
        assertNull(all.projection());
        DeleteStatement some = assertInstanceOf(DeleteStatement.class,
                NosqlQueryParser.parseStatement("DELETE FROM users u WHERE u.id = 1 RETURNING id"));
        assertNotNull(some.scope().where());
        assertEquals(1, some.projection().items().size());
        assertInstanceOf(SelectQuery.class, NosqlQueryParser.parseStatement("SELECT * FROM users"));
    }

    @Test
    void unsupportedDmlSyntaxIsRejectedAndNamed() {
        assertEquals("ADD clauses of UPDATE are not supported by floci-oci; use SET",
                refusal("UPDATE users ADD info.tags 1 WHERE id = 1"));
        assertEquals("PUT clauses of UPDATE are not supported by floci-oci; use SET",
                refusal("UPDATE users SET age = 1, PUT info {\"a\" : 1} WHERE id = 1"));
        assertEquals("REMOVE clauses of UPDATE are not supported by floci-oci; use SET",
                refusal("UPDATE users u REMOVE u.info.a WHERE id = 1"));
        assertEquals("JSON MERGE clauses of UPDATE are not supported by floci-oci; use SET",
                refusal("UPDATE users JSON MERGE info WITH PATCH {} WHERE id = 1"));
        assertEquals("Array steps in the target of SET are not supported by floci-oci",
                refusal("UPDATE users SET info.tags[0] = 1 WHERE id = 1"));
        assertTrue(refusal("UPDATE users SET age = 1").contains("WHERE"));
        assertTrue(refusal("UPDATE users SET TTL 1 DAYS, age = 1 WHERE id = 1").contains("Expected SET"));
        assertTrue(refusal("UPDATE users SET TTL 1 MINUTES WHERE id = 1").contains("Expected HOURS or DAYS"));
        assertTrue(refusal("INSERT INTO users VALUES (id, 1)").contains("has no row to read id from"));
        assertTrue(refusal("INSERT INTO users (id) VALUES (1) RETURNING count(*)").contains("Aggregates"));
        assertTrue(refusal("SELECT {\"a\" : 1} FROM users").contains("JSON constructors"));
        refusal("INSERT INTO users (id) VALUES (1), (2)");
        refusal("INSERT INTO users (id) SELECT id FROM users");
        refusal("INSERT INTO users (id) VALUES (1) WHERE id = 1");
        refusal("DELETE FROM users WHERE id = 1 LIMIT 1");
        refusal("DELETE FROM users WHERE id = 1 ORDER BY id");
        refusal("UPDATE users SET age = 1 WHERE id = 1 LIMIT 1");
        refusal("UPDATE users SET age = 1 WHERE id = 1; DELETE FROM users");
    }

    private static Object written(String value, Map<String, Object> row) {
        UpdateStatement update = (UpdateStatement) NosqlQueryParser.parseStatement(
                "UPDATE users SET info = " + value + " WHERE id = 1");
        Expr expr = update.sets().getFirst().value();
        return NosqlQueryEvaluator.forWrite(update.scope(), Map.of("$v", 7), COLUMNS, path -> OptionalInt.empty())
                .value(expr, row);
    }

    @Test
    void writtenValuesConstructJsonAndRefuseArithmeticThatWouldLoseThem() {
        Map<String, Object> row = ROWS.getFirst();
        Map<String, Object> expected = new LinkedHashMap<>();
        expected.put("a", List.of(31, "Lima", 7));
        expected.put("n", null);
        assertEquals(expected, written("{\"a\" : [age, info.city, $v, info.none], \"n\" : null,"
                + " \"gone\" : info.none}", row));
        assertEquals(Map.of(), written("{\"age\" : age}", ROWS.get(2)));
        assertEquals("tab\tquote\"\u00e9", written("\"tab\\tquote\\\"\\u00e9\"", row));
        assertEquals(new BigDecimal("0.12345678901234567890"), written("0.12345678901234567890", row));
        assertSame(NosqlQueryEvaluator.MISSING, written("info.none + 1", row));
        assertSame(NosqlQueryEvaluator.MISSING, written("-info.none", row));
        assertNull(written("age + 1", ROWS.get(2)));
        assertThrows(NosqlSyntaxException.class, () -> written("name + 1", row));
        assertThrows(NosqlSyntaxException.class, () -> written("-name", row));
        assertThrows(NosqlSyntaxException.class, () -> written("age / 0", row));
        assertEquals(new PathExpr(List.of("a", "b")), NosqlQueryParser.parse("SELECT a.b FROM t").items().getFirst()
                .expr());
    }
}
