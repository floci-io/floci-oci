package io.floci.oci.services.nosql;

import io.floci.oci.services.nosql.ddl.NosqlDdlParser.ColumnType;
import io.floci.oci.services.nosql.ddl.NosqlDdlParser.RecordField;
import io.floci.oci.services.nosql.model.StoredNosqlTable;
import io.floci.oci.services.nosql.model.StoredNosqlTable.Column;
import io.floci.oci.services.nosql.query.NosqlQueryEvaluator;
import io.floci.oci.services.nosql.query.NosqlQueryParser;
import io.floci.oci.services.nosql.query.NosqlQueryParser.Aggregate;
import io.floci.oci.services.nosql.query.NosqlQueryParser.And;
import io.floci.oci.services.nosql.query.NosqlQueryParser.Compare;
import io.floci.oci.services.nosql.query.NosqlQueryParser.DeleteStatement;
import io.floci.oci.services.nosql.query.NosqlQueryParser.Expr;
import io.floci.oci.services.nosql.query.NosqlQueryParser.InsertStatement;
import io.floci.oci.services.nosql.query.NosqlQueryParser.PathExpr;
import io.floci.oci.services.nosql.query.NosqlQueryParser.SelectItem;
import io.floci.oci.services.nosql.query.NosqlQueryParser.SelectQuery;
import io.floci.oci.services.nosql.query.NosqlQueryParser.SetClause;
import io.floci.oci.services.nosql.query.NosqlQueryParser.Statement;
import io.floci.oci.services.nosql.query.NosqlQueryParser.TtlClause;
import io.floci.oci.services.nosql.query.NosqlQueryParser.UpdateStatement;
import io.floci.oci.services.nosql.query.NosqlQueryParser.Variable;
import io.floci.oci.services.nosql.query.NosqlSyntaxException;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What an INSERT, UPSERT, UPDATE or DELETE has to satisfy against the table's schema before any row is
 * read, which PrepareStatement and Query check alike, and how a SET clause changes a row.
 */
final class NosqlDml {

    private static final BigDecimal MAX_TTL = BigDecimal.valueOf(Integer.MAX_VALUE);

    private NosqlDml() {
    }

    static void check(StoredNosqlTable table, Statement statement) {
        switch (statement) {
            case SelectQuery ignored -> {
                return;
            }
            case InsertStatement insert -> checkInsert(table, insert);
            case UpdateStatement update -> checkUpdate(table, update);
            case DeleteStatement ignored -> { }
        }
        for (Expr expr : expressions(statement)) {
            checkExpression(table, scope(statement), expr);
        }
    }

    /** The table, alias and WHERE clause of a DML statement. */
    static SelectQuery scope(Statement statement) {
        return switch (statement) {
            case SelectQuery query -> query;
            case InsertStatement insert -> insert.scope();
            case UpdateStatement update -> update.scope();
            case DeleteStatement delete -> delete.scope();
        };
    }

    /** Every expression of a DML statement, except the targets of SET. */
    static List<Expr> expressions(Statement statement) {
        List<Expr> expressions = new ArrayList<>();
        TtlClause ttl = null;
        if (statement instanceof InsertStatement insert) {
            insert.values().stream().filter(value -> value != null).forEach(expressions::add);
            ttl = insert.ttl();
        } else if (statement instanceof UpdateStatement update) {
            update.sets().stream().map(SetClause::value).forEach(expressions::add);
            ttl = update.ttl();
        }
        if (ttl != null && ttl.amount() != null) {
            expressions.add(ttl.amount());
        }
        if (scope(statement).where() != null) {
            expressions.add(scope(statement).where());
        }
        if (statement.projection() != null && statement.projection().items() != null) {
            statement.projection().items().stream().map(SelectItem::expr).forEach(expressions::add);
        }
        return expressions;
    }

    private static void checkExpression(StoredNosqlTable table, SelectQuery scope, Expr expr) {
        switch (expr) {
            case PathExpr path -> checkRead(table, columnPath(scope, path));
            case Variable variable when variable.name().equalsIgnoreCase(scope.alias()) ->
                    throw new NosqlSyntaxException("Reading the whole row as " + variable.name()
                            + " is not supported by floci-oci");
            case Aggregate aggregate -> throw new NosqlSyntaxException(aggregate.function()
                    + "() is only allowed in the SELECT list");
            default -> NosqlQueryParser.operands(expr).forEach(operand -> checkExpression(table, scope, operand));
        }
    }

    /** A RECORD declares its fields, so naming another one is an error; a MAP or JSON value may lack any key. */
    private static void checkRead(StoredNosqlTable table, List<String> steps) {
        ColumnType type = NosqlService.columnType(requireColumn(table, steps.getFirst()));
        for (int i = 1; i < steps.size() && type != null; i++) {
            ColumnType member = memberType(type, steps.get(i));
            if (member == null && "RECORD".equals(type.base())) {
                throw new NosqlSyntaxException("There is no field named " + steps.get(i) + " in "
                        + String.join(".", steps.subList(0, i)));
            }
            type = member;
        }
    }

    /** The steps of a path from its column on, without the table name or alias. */
    static List<String> columnPath(SelectQuery scope, PathExpr path) {
        List<String> steps = path.steps();
        return steps.size() > 1 && NosqlQueryEvaluator.namesTable(scope, steps.getFirst())
                ? steps.subList(1, steps.size()) : steps;
    }

    private static Column requireColumn(StoredNosqlTable table, String name) {
        Column column = table.column(name);
        if (column == null) {
            throw new NosqlSyntaxException("Table " + table.getName() + " does not have a column named " + name);
        }
        return column;
    }

    // ── INSERT, UPSERT ─────────────────────────────────────────────────────────

    private static void checkInsert(StoredNosqlTable table, InsertStatement insert) {
        List<String> columns = insertColumns(table, insert);
        if (columns.size() != insert.values().size()) {
            throw new NosqlSyntaxException("The number of VALUES expressions is not equal to the number of "
                    + (insert.columns() == null ? "table columns" : "specified table columns"));
        }
        Set<String> seen = new HashSet<>();
        for (String column : columns) {
            if (!seen.add(column)) {
                throw new NosqlSyntaxException("Column " + column + " appears more than once in the column list");
            }
        }
        for (String key : table.getPrimaryKey()) {
            int position = columns.indexOf(table.column(key).getName());
            if ((position < 0 || insert.values().get(position) == null) && !isGenerated(table, key)) {
                throw new NosqlSyntaxException(position < 0
                        ? "No value specified for primary key column " + key
                        : "There is no default value for primary key column " + key);
            }
        }
    }

    /** The columns the VALUES go to, in their declared spelling. */
    static List<String> insertColumns(StoredNosqlTable table, InsertStatement insert) {
        if (insert.columns() == null) {
            return table.getColumns().stream().map(Column::getName).toList();
        }
        return insert.columns().stream().map(name -> requireColumn(table, name).getName()).toList();
    }

    private static boolean isGenerated(StoredNosqlTable table, String name) {
        Column column = table.column(name);
        return isIdentity(table, column) || (column.isAsUuid() && column.isUuidGenerated());
    }

    private static boolean isIdentity(StoredNosqlTable table, Column column) {
        return table.getIdentity() != null
                && table.getIdentity().getColumnName().equalsIgnoreCase(column.getName());
    }

    // ── UPDATE ─────────────────────────────────────────────────────────────────

    private static void checkUpdate(StoredNosqlTable table, UpdateStatement update) {
        for (SetClause set : update.sets()) {
            checkTarget(table, columnPath(update.scope(), set.target()));
        }
        Set<String> fixed = new HashSet<>();
        collectFixedColumns(table, update.scope(), update.scope().where(), fixed);
        if (!fixesAll(table, NosqlService.shardKeyColumns(table), fixed)) {
            throw new NosqlSyntaxException("A complete shard key must be specified in the WHERE clause: "
                    + String.join(", ", NosqlService.shardKeyColumns(table)));
        }
        if (update.returning() != null && !fixesAll(table, table.getPrimaryKey(), fixed)) {
            throw new NosqlSyntaxException("RETURNING clause is not supported unless the complete primary key"
                    + " is specified in the WHERE clause");
        }
    }

    private static void checkTarget(StoredNosqlTable table, List<String> steps) {
        Column column = requireColumn(table, steps.getFirst());
        if (table.getPrimaryKey().stream().anyMatch(key -> key.equalsIgnoreCase(column.getName()))) {
            throw new NosqlSyntaxException("Cannot update a primary key column: " + column.getName());
        }
        if (isIdentity(table, column) && table.getIdentity().isAlways()) {
            throw new NosqlSyntaxException("Cannot update " + column.getName()
                    + ", which is GENERATED ALWAYS AS IDENTITY");
        }
        ColumnType type = NosqlService.columnType(column);
        for (int i = 1; i < steps.size(); i++) {
            type = memberType(type, steps.get(i));
            if (type == null) {
                throw new NosqlSyntaxException("Column " + String.join(".", steps.subList(0, i))
                        + " has no field " + steps.get(i) + " to update");
            }
        }
    }

    /** The type of one member of a RECORD, MAP or JSON value; null when the type has no such member. */
    private static ColumnType memberType(ColumnType type, String step) {
        return switch (type.base()) {
            case "RECORD" -> type.fields().stream().filter(field -> field.name().equalsIgnoreCase(step))
                    .map(RecordField::type).findFirst().orElse(null);
            case "MAP" -> type.element();
            case "JSON" -> type;
            default -> null;
        };
    }

    /** Collects the columns every matching row holds one given value of: {@code col = value}, joined by AND. */
    private static void collectFixedColumns(StoredNosqlTable table, SelectQuery scope, Expr where,
                                            Set<String> fixed) {
        if (where instanceof And and) {
            collectFixedColumns(table, scope, and.left(), fixed);
            collectFixedColumns(table, scope, and.right(), fixed);
        } else if (where instanceof Compare compare && "=".equals(compare.op())) {
            addFixedColumn(table, scope, compare.left(), compare.right(), fixed);
            addFixedColumn(table, scope, compare.right(), compare.left(), fixed);
        }
    }

    private static void addFixedColumn(StoredNosqlTable table, SelectQuery scope, Expr side, Expr other,
                                       Set<String> fixed) {
        if (side instanceof PathExpr path && !readsRow(other)) {
            List<String> steps = columnPath(scope, path);
            if (steps.size() == 1) {
                fixed.add(requireColumn(table, steps.getFirst()).getName());
            }
        }
    }

    private static boolean readsRow(Expr expr) {
        return expr instanceof PathExpr || NosqlQueryParser.operands(expr).stream().anyMatch(NosqlDml::readsRow);
    }

    private static boolean fixesAll(StoredNosqlTable table, List<String> keyColumns, Set<String> fixed) {
        return keyColumns.stream().allMatch(key -> fixed.contains(table.column(key).getName()));
    }

    /**
     * The value of the column {@code steps} starts at after the member the path leads to becomes
     * {@code value}, or {@link NosqlQueryEvaluator#MISSING} when {@code row} has no such member: SET
     * replaces what is there and adds nothing. The row's own value is left as it is.
     */
    static Object replaceMember(Column column, List<String> steps, Object current, Object value) {
        return steps.size() == 1 ? value
                : replaceMember(NosqlService.columnType(column), steps, 1, current, value);
    }

    private static Object replaceMember(ColumnType type, List<String> steps, int index, Object current,
                                        Object value) {
        if (current instanceof List<?>) {
            throw new NosqlSyntaxException(String.join(".", steps.subList(0, index)) + " is an array, and SET"
                    + " into array items is not supported by floci-oci");
        }
        if (!(current instanceof Map<?, ?> members)) {
            return NosqlQueryEvaluator.MISSING;
        }
        String step = steps.get(index);
        String name = "RECORD".equals(type.base())
                ? type.fields().stream().map(RecordField::name).filter(step::equalsIgnoreCase).findFirst().orElse(step)
                : step;
        if (!members.containsKey(name)) {
            return NosqlQueryEvaluator.MISSING;
        }
        Object member = index == steps.size() - 1 ? value
                : replaceMember(memberType(type, step), steps, index + 1, members.get(name), value);
        if (member == NosqlQueryEvaluator.MISSING) {
            return member;
        }
        Map<Object, Object> replaced = new LinkedHashMap<>(members);
        replaced.put(name, member);
        return replaced;
    }

    // ── SET TTL ────────────────────────────────────────────────────────────────

    /**
     * The time to live a SET TTL clause gives a row: null for the table default, zero for a row that
     * never expires, which a negative amount also means.
     */
    static Duration timeToLive(NosqlQueryEvaluator evaluator, TtlClause ttl, Map<String, Object> row) {
        if (ttl.amount() == null) {
            return null;
        }
        Object amount = evaluator.value(ttl.amount(), row);
        if (amount == NosqlQueryEvaluator.MISSING) {
            return null;
        }
        if (!(amount instanceof Number number)
                || new BigDecimal(number.toString()).abs().compareTo(MAX_TTL) > 0) {
            throw new NosqlSyntaxException("The TTL must be a number of hours or days, not " + amount);
        }
        int units = Math.max(0, number.intValue());
        return ttl.hours() ? Duration.ofHours(units) : Duration.ofDays(units);
    }
}
