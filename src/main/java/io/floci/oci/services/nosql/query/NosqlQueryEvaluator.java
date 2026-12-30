package io.floci.oci.services.nosql.query;

import io.floci.oci.services.nosql.query.NosqlQueryParser.Aggregate;
import io.floci.oci.services.nosql.query.NosqlQueryParser.And;
import io.floci.oci.services.nosql.query.NosqlQueryParser.Arithmetic;
import io.floci.oci.services.nosql.query.NosqlQueryParser.ArrayConstructor;
import io.floci.oci.services.nosql.query.NosqlQueryParser.Between;
import io.floci.oci.services.nosql.query.NosqlQueryParser.Compare;
import io.floci.oci.services.nosql.query.NosqlQueryParser.Exists;
import io.floci.oci.services.nosql.query.NosqlQueryParser.Expr;
import io.floci.oci.services.nosql.query.NosqlQueryParser.In;
import io.floci.oci.services.nosql.query.NosqlQueryParser.IsNull;
import io.floci.oci.services.nosql.query.NosqlQueryParser.Literal;
import io.floci.oci.services.nosql.query.NosqlQueryParser.MapConstructor;
import io.floci.oci.services.nosql.query.NosqlQueryParser.MapEntry;
import io.floci.oci.services.nosql.query.NosqlQueryParser.Negate;
import io.floci.oci.services.nosql.query.NosqlQueryParser.Not;
import io.floci.oci.services.nosql.query.NosqlQueryParser.Or;
import io.floci.oci.services.nosql.query.NosqlQueryParser.OrderTerm;
import io.floci.oci.services.nosql.query.NosqlQueryParser.PathExpr;
import io.floci.oci.services.nosql.query.NosqlQueryParser.SelectItem;
import io.floci.oci.services.nosql.query.NosqlQueryParser.SelectQuery;
import io.floci.oci.services.nosql.query.NosqlQueryParser.Variable;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.MathContext;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalInt;

/**
 * Runs a parsed {@link SelectQuery} over a table's rows. SQL NULL (and JSON null) is a Java
 * {@code null}; a path that leads nowhere is {@link #MISSING}, which compares as unknown, is
 * false for EXISTS and IS NULL, and projects as null. Comparisons are three-valued: unknown
 * filters a row out, like false. Numbers compare by value across INTEGER, LONG, DOUBLE and
 * NUMBER. ORDER BY sorts numbers before strings before booleans before other values, with
 * nulls last ascending and first descending unless NULLS FIRST/LAST says otherwise.
 */
public final class NosqlQueryEvaluator {

    /** The value of a path that does not exist in the row. */
    public static final Object MISSING = new Object() {
        @Override
        public String toString() {
            return "MISSING";
        }
    };

    private static final BigDecimal LONG_MIN = BigDecimal.valueOf(Long.MIN_VALUE);
    private static final BigDecimal LONG_MAX = BigDecimal.valueOf(Long.MAX_VALUE);

    private final SelectQuery query;
    private final Map<String, Object> variables;
    private final List<String> columns;
    private final PathTypes pathTypes;
    private final boolean writes;

    /** What the table declares about a path, given from its column on. */
    @FunctionalInterface
    public interface PathTypes {

        /**
         * The precision of the TIMESTAMP {@code path} names; empty when it names anything else. Such a value
         * compares with another by instant, and with a string that names one by that string's instant at the
         * same precision.
         */
        OptionalInt timestampPrecision(List<String> path);

        /**
         * {@code path} with every RECORD field spelled as it is declared. The case of a RECORD field name does
         * not matter, as with a column; the case of a MAP or JSON key does.
         */
        default List<String> declared(List<String> path) {
            return path;
        }
    }

    /**
     * A stored TIMESTAMP while it is evaluated: compared by its instant at its column's precision, returned
     * as its text.
     */
    private record Timestamp(String text, Instant instant, int precision) {
    }

    /**
     * @param variables bound values keyed with or without the leading {@code $}
     * @param columns   the table's column names in schema order, used to project {@code SELECT *}
     */
    public NosqlQueryEvaluator(SelectQuery query, Map<String, Object> variables, List<String> columns) {
        this(query, variables, columns, path -> OptionalInt.empty());
    }

    public NosqlQueryEvaluator(SelectQuery query, Map<String, Object> variables, List<String> columns,
                               PathTypes pathTypes) {
        this(query, variables, columns, pathTypes, false);
    }

    private NosqlQueryEvaluator(SelectQuery query, Map<String, Object> variables, List<String> columns,
                                PathTypes pathTypes, boolean writes) {
        this.query = query;
        this.writes = writes;
        this.pathTypes = pathTypes;
        this.variables = new LinkedHashMap<>();
        if (variables != null) {
            variables.forEach((k, v) -> this.variables.put(k.startsWith("$") ? k : "$" + k, v));
        }
        for (String declared : query.declared().keySet()) {
            if (!this.variables.containsKey(declared)) {
                throw new NosqlSyntaxException("No value bound for the declared variable " + declared);
            }
        }
        this.columns = columns;
    }

    /**
     * An evaluator for a statement that writes rows. A SELECT reads arithmetic that cannot be done as
     * null; stored, that null would destroy a value. So here an operand of a wrong type and a division
     * by zero are errors, and arithmetic over a missing field is {@link #MISSING} itself.
     */
    public static NosqlQueryEvaluator forWrite(SelectQuery scope, Map<String, Object> variables,
                                               List<String> columns, PathTypes pathTypes) {
        return new NosqlQueryEvaluator(scope, variables, columns, pathTypes, true);
    }

    /** Refuses a statement one of whose variables has no value, whether or not a row would need it. */
    public void requireBound(Expr expr) {
        if (expr instanceof Variable variable) {
            eval(variable, Map.of());
        }
        NosqlQueryParser.operands(expr).forEach(this::requireBound);
    }

    /** Whether {@code row} satisfies the WHERE clause. */
    public boolean matches(Map<String, Object> row) {
        return query.where() == null || Boolean.TRUE.equals(truth(eval(query.where(), row)));
    }

    /** The value of {@code expr} over {@code row} as a row stores it, or {@link #MISSING}. */
    public Object value(Expr expr, Map<String, Object> row) {
        return stored(eval(expr, row));
    }

    public List<Map<String, Object>> execute(List<Map<String, Object>> rows) {
        List<Map<String, Object>> matched = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            if (matches(row)) {
                matched.add(row);
            }
        }
        List<Map<String, Object>> results = new ArrayList<>();
        if (query.aggregates()) {
            Map<String, Object> result = new LinkedHashMap<>();
            for (int i = 0; i < query.items().size(); i++) {
                SelectItem item = query.items().get(i);
                result.put(itemName(item, i), aggregate((Aggregate) item.expr(), matched));
            }
            results.add(result);
        } else {
            if (!query.orderBy().isEmpty()) {
                matched.sort(rowComparator());
            }
            for (Map<String, Object> row : matched) {
                results.add(project(row));
            }
        }
        int offset = intOf(query.offset(), "OFFSET", 0);
        int limit = intOf(query.limit(), "LIMIT", Integer.MAX_VALUE);
        if (offset >= results.size()) {
            return List.of();
        }
        int end = (int) Math.min((long) offset + limit, results.size());
        return new ArrayList<>(results.subList(offset, end));
    }

    private Map<String, Object> project(Map<String, Object> row) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (query.items() == null) {
            for (String column : columns) {
                out.put(column, row.get(column));
            }
            return out;
        }
        for (int i = 0; i < query.items().size(); i++) {
            SelectItem item = query.items().get(i);
            Object value = eval(item.expr(), row);
            out.put(itemName(item, i), value == MISSING ? null : stored(value));
        }
        return out;
    }

    private static Object stored(Object value) {
        return value instanceof Timestamp timestamp ? timestamp.text() : value;
    }

    /** A named item keeps its alias; a path keeps its last field name; anything else is Column_N. */
    public static String itemName(SelectItem item, int index) {
        if (item.alias() != null) {
            return item.alias();
        }
        if (item.expr() instanceof PathExpr path && !path.steps().getLast().startsWith("$")) {
            return path.steps().getLast();
        }
        return "Column_" + (index + 1);
    }

    private int intOf(Expr expr, String clause, int fallback) {
        if (expr == null) {
            return fallback;
        }
        Object value = eval(expr, Map.of());
        if (!(value instanceof Number n) || n.longValue() < 0 || n.doubleValue() != n.longValue()) {
            throw new NosqlSyntaxException(clause + " must be a non-negative integer");
        }
        return (int) Math.min(n.longValue(), Integer.MAX_VALUE);
    }

    private Comparator<Map<String, Object>> rowComparator() {
        Comparator<Map<String, Object>> comparator = null;
        for (OrderTerm term : query.orderBy()) {
            boolean nullsFirst = term.nullsFirst() != null ? term.nullsFirst() : term.descending();
            Comparator<Map<String, Object>> single = (a, b) -> compareForSort(
                    eval(term.expr(), a), eval(term.expr(), b), term.descending(), nullsFirst);
            comparator = comparator == null ? single : comparator.thenComparing(single);
        }
        return comparator;
    }

    static int compareForSort(Object a, Object b, boolean descending, boolean nullsFirst) {
        boolean aNull = a == null || a == MISSING;
        boolean bNull = b == null || b == MISSING;
        if (aNull || bNull) {
            if (aNull && bNull) {
                return 0;
            }
            return aNull == nullsFirst ? -1 : 1;
        }
        int cmp = compareValues(a, b);
        return descending ? -cmp : cmp;
    }

    /** Total order over non-null values: numbers, then strings, then booleans, then the rest, then timestamps. */
    public static int compareValues(Object a, Object b) {
        int rankA = rank(a);
        int rankB = rank(b);
        if (rankA != rankB) {
            return Integer.compare(rankA, rankB);
        }
        return switch (rankA) {
            case 0 -> decimal((Number) a).compareTo(decimal((Number) b));
            case 1 -> ((String) a).compareTo((String) b);
            case 2 -> Boolean.compare((Boolean) a, (Boolean) b);
            case 4 -> ((Timestamp) a).instant().compareTo(((Timestamp) b).instant());
            default -> String.valueOf(a).compareTo(String.valueOf(b));
        };
    }

    private static int rank(Object value) {
        if (value instanceof Number) {
            return 0;
        }
        if (value instanceof String) {
            return 1;
        }
        if (value instanceof Boolean) {
            return 2;
        }
        if (value instanceof Timestamp) {
            return 4;
        }
        return 3;
    }

    static BigDecimal decimal(Number n) {
        if (n instanceof BigDecimal d) {
            return d;
        }
        if (n instanceof Double || n instanceof Float) {
            return BigDecimal.valueOf(n.doubleValue());
        }
        return new BigDecimal(n.toString());
    }

    private Object eval(Expr expr, Map<String, Object> row) {
        return switch (expr) {
            case Literal literal -> literal.value();
            case Variable variable -> {
                if (!variables.containsKey(variable.name())) {
                    throw new NosqlSyntaxException("No value bound for the variable " + variable.name());
                }
                yield variables.get(variable.name());
            }
            case PathExpr path -> resolve(path.steps(), row);
            case Compare compare -> compare(compare.op(), eval(compare.left(), row), eval(compare.right(), row));
            case And and -> {
                Boolean left = truth(eval(and.left(), row));
                if (Boolean.FALSE.equals(left)) {
                    yield false;
                }
                Boolean right = truth(eval(and.right(), row));
                if (Boolean.FALSE.equals(right)) {
                    yield false;
                }
                yield left == null || right == null ? null : true;
            }
            case Or or -> {
                Boolean left = truth(eval(or.left(), row));
                if (Boolean.TRUE.equals(left)) {
                    yield true;
                }
                Boolean right = truth(eval(or.right(), row));
                if (Boolean.TRUE.equals(right)) {
                    yield true;
                }
                yield left == null || right == null ? null : false;
            }
            case Not not -> {
                Boolean value = truth(eval(not.operand(), row));
                yield value == null ? null : !value;
            }
            case IsNull isNull -> {
                Object value = eval(isNull.operand(), row);
                boolean nullValue = value == null;
                yield value == MISSING ? false : nullValue != isNull.negated();
            }
            case Exists exists -> eval(exists.operand(), row) != MISSING;
            case In in -> {
                Object value = eval(in.operand(), row);
                Boolean found = false;
                for (Expr candidate : in.values()) {
                    Boolean equal = truth(compare("=", value, eval(candidate, row)));
                    if (Boolean.TRUE.equals(equal)) {
                        found = true;
                        break;
                    }
                    if (equal == null) {
                        found = null;
                    }
                }
                yield found == null ? null : found != in.negated();
            }
            case Between between -> {
                Object value = eval(between.operand(), row);
                Boolean low = truth(compare(">=", value, eval(between.low(), row)));
                Boolean high = truth(compare("<=", value, eval(between.high(), row)));
                Boolean inside = Boolean.FALSE.equals(low) || Boolean.FALSE.equals(high) ? Boolean.FALSE
                        : low == null || high == null ? null : Boolean.TRUE;
                yield inside == null ? null : inside != between.negated();
            }
            case Arithmetic arithmetic -> arithmetic(arithmetic.op(), eval(arithmetic.left(), row),
                    eval(arithmetic.right(), row));
            case Negate negate -> {
                Object value = eval(negate.operand(), row);
                if (writes && value == MISSING) {
                    yield MISSING;
                }
                requireNumber(value);
                yield value instanceof Number n ? numeric(decimal(n).negate(), isIntegral(n), isFloating(n)) : null;
            }
            case Aggregate aggregate -> throw new NosqlSyntaxException(
                    aggregate.function().toLowerCase(Locale.ROOT) + "() is only allowed in the SELECT list");
            case MapConstructor constructor -> {
                Map<String, Object> map = new LinkedHashMap<>();
                for (MapEntry entry : constructor.entries()) {
                    if (!(eval(entry.key(), row) instanceof String key)) {
                        throw new NosqlSyntaxException("The field names of a JSON object must be strings");
                    }
                    Object value = value(entry.value(), row);
                    if (!isEmpty(entry.value(), value)) {
                        map.put(key, value);
                    }
                }
                yield map;
            }
            case ArrayConstructor constructor -> {
                List<Object> array = new ArrayList<>();
                for (Expr item : constructor.items()) {
                    Object value = value(item, row);
                    if (!isEmpty(item, value)) {
                        array.add(value);
                    }
                }
                yield array;
            }
        };
    }

    /**
     * Whether a constructor leaves the value of {@code expr} out: one that is missing or SQL NULL, unlike
     * a JSON null, which a literal, a variable or a field inside a column can be.
     */
    private boolean isEmpty(Expr expr, Object value) {
        if (value != null) {
            return value == MISSING;
        }
        boolean field = expr instanceof PathExpr path
                && path.steps().size() > (matchesTable(path.steps().getFirst()) ? 2 : 1);
        return !(field || expr instanceof Literal || expr instanceof Variable);
    }

    private void requireNumber(Object operand) {
        if (writes && operand != null && !(operand instanceof Number)) {
            throw new NosqlSyntaxException("Arithmetic needs numbers, not " + stored(operand));
        }
    }

    private Object resolve(List<String> path, Map<String, Object> row) {
        List<String> steps = pathTypes.declared(path.size() > 1 && matchesTable(path.getFirst())
                ? path.subList(1, path.size()) : path);
        Object current = row;
        for (int i = 0; i < steps.size(); i++) {
            if (!(current instanceof Map<?, ?> map)) {
                return MISSING;
            }
            String step = steps.get(i);
            if (map.containsKey(step)) {
                current = map.get(step);
            } else if (i == 0) {
                Object found = MISSING;
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    if (entry.getKey() instanceof String key && key.equalsIgnoreCase(step)) {
                        found = entry.getValue();
                        break;
                    }
                }
                if (found == MISSING) {
                    return MISSING;
                }
                current = found;
            } else {
                return MISSING;
            }
        }
        if (!(current instanceof String text)) {
            return current;
        }
        OptionalInt precision = pathTypes.timestampPrecision(steps);
        return precision.isPresent() ? timestamp(text, precision.getAsInt()) : text;
    }

    /** {@code text} as a TIMESTAMP(precision), or as it is when it does not name one. */
    private static Object timestamp(String text, int precision) {
        return NosqlTimestamps.parse(text).<Object>map(instant ->
                new Timestamp(text, NosqlTimestamps.round(instant, precision), precision)).orElse(text);
    }

    private boolean matchesTable(String step) {
        return namesTable(query, step);
    }

    /** Whether a leading path step is the query's table name or alias, which a path read skips. */
    public static boolean namesTable(SelectQuery query, String step) {
        if (query.alias() != null && step.equalsIgnoreCase(query.alias())) {
            return true;
        }
        return step.equalsIgnoreCase(query.tableName()) || step.equalsIgnoreCase("$" + query.tableName());
    }

    private static Boolean truth(Object value) {
        if (value instanceof Boolean b) {
            return b;
        }
        return null;
    }

    static Object compare(String op, Object left, Object right) {
        if (left == null || right == null || left == MISSING || right == MISSING) {
            return null;
        }
        if (left instanceof Timestamp timestamp && right instanceof String text) {
            return compareTyped(op, left, timestamp(text, timestamp.precision()));
        }
        if (right instanceof Timestamp timestamp && left instanceof String text) {
            return compareTyped(op, timestamp(text, timestamp.precision()), right);
        }
        return compareTyped(op, left, right);
    }

    private static Object compareTyped(String op, Object left, Object right) {
        if (rank(left) != rank(right) || rank(left) == 3) {
            if (rank(left) == 3 && rank(right) == 3 && ("=".equals(op) || "!=".equals(op))) {
                return left.equals(right) == "=".equals(op);
            }
            return "!=".equals(op);
        }
        int cmp = compareValues(left, right);
        return switch (op) {
            case "=" -> cmp == 0;
            case "!=" -> cmp != 0;
            case "<" -> cmp < 0;
            case "<=" -> cmp <= 0;
            case ">" -> cmp > 0;
            case ">=" -> cmp >= 0;
            default -> throw new NosqlSyntaxException("Unknown operator " + op);
        };
    }

    private Object arithmetic(char op, Object left, Object right) {
        if (writes && (left == MISSING || right == MISSING)) {
            return MISSING;
        }
        requireNumber(left);
        requireNumber(right);
        if (!(left instanceof Number l) || !(right instanceof Number r)) {
            return null;
        }
        boolean integral = isIntegral(l) && isIntegral(r);
        boolean floating = isFloating(l) || isFloating(r);
        BigDecimal a = decimal(l);
        BigDecimal b = decimal(r);
        if (op == '/' && b.signum() == 0) {
            if (writes) {
                throw new NosqlSyntaxException("Division by zero");
            }
            return null;
        }
        try {
            return switch (op) {
                case '+' -> numeric(a.add(b), integral, floating);
                case '-' -> numeric(a.subtract(b), integral, floating);
                case '*' -> numeric(a.multiply(b), integral, floating);
                case '/' -> a.divide(b, MathContext.DECIMAL64).doubleValue();
                default -> null;
            };
        } catch (ArithmeticException e) {
            throw new NosqlSyntaxException("The result of " + op + " is out of range");
        }
    }

    private static boolean isIntegral(Number n) {
        return n instanceof Integer || n instanceof Long || n instanceof Short || n instanceof Byte
                || n instanceof BigInteger;
    }

    private static boolean isFloating(Number n) {
        return n instanceof Double || n instanceof Float;
    }

    /**
     * An exact arithmetic result in the type the operands call for: DOUBLE when one of them is a
     * FLOAT or DOUBLE; for integer operands the narrowest of INTEGER and LONG that holds it, or a
     * NUMBER ({@link BigDecimal}) outside the LONG range, so an overflow never wraps; otherwise
     * a NUMBER.
     */
    private static Object numeric(BigDecimal value, boolean integral, boolean floating) {
        if (floating) {
            return value.doubleValue();
        }
        if (!integral || !fitsLong(value)) {
            return value;
        }
        long asLong = value.longValueExact();
        if (asLong >= Integer.MIN_VALUE && asLong <= Integer.MAX_VALUE) {
            return (int) asLong;
        }
        return asLong;
    }

    private static boolean fitsLong(BigDecimal value) {
        return value.compareTo(LONG_MIN) >= 0 && value.compareTo(LONG_MAX) <= 0;
    }

    private Object aggregate(Aggregate aggregate, List<Map<String, Object>> rows) {
        if (aggregate.argument() == null) {
            return rows.size();
        }
        List<Object> values = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            Object value = eval(aggregate.argument(), row);
            if (value != null && value != MISSING) {
                values.add(value);
            }
        }
        return switch (aggregate.function()) {
            case "COUNT" -> values.size();
            case "MIN" -> values.stream().min(NosqlQueryEvaluator::compareValues)
                    .map(NosqlQueryEvaluator::stored).orElse(null);
            case "MAX" -> values.stream().max(NosqlQueryEvaluator::compareValues)
                    .map(NosqlQueryEvaluator::stored).orElse(null);
            case "SUM", "AVG" -> {
                List<Number> numbers = values.stream().filter(Number.class::isInstance).map(Number.class::cast)
                        .toList();
                if (numbers.isEmpty()) {
                    yield null;
                }
                BigDecimal sum = BigDecimal.ZERO;
                boolean integral = true;
                boolean floating = false;
                for (Number n : numbers) {
                    sum = sum.add(decimal(n));
                    integral &= isIntegral(n);
                    floating |= isFloating(n);
                }
                if ("AVG".equals(aggregate.function())) {
                    yield sum.divide(BigDecimal.valueOf(numbers.size()), MathContext.DECIMAL64).doubleValue();
                }
                if (floating) {
                    yield Double.valueOf(sum.doubleValue());
                }
                if (integral && fitsLong(sum)) {
                    yield Long.valueOf(sum.longValueExact());
                }
                yield sum;
            }
            default -> throw new NosqlSyntaxException("Unknown aggregate " + aggregate.function());
        };
    }
}
