package io.floci.oci.services.nosql.query;

import io.floci.oci.services.nosql.query.NosqlTokenizer.Kind;
import io.floci.oci.services.nosql.query.NosqlTokenizer.Token;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Parses the supported subset of the NoSQL SQL dialect, each statement after an optional
 * {@code DECLARE $v TYPE; ...}:
 * <pre>
 * SELECT * | expr [AS name], ... FROM table [[AS] alias]
 *     [WHERE cond] [ORDER BY expr [ASC|DESC] [NULLS FIRST|LAST], ...] [LIMIT n] [OFFSET n]
 * INSERT | UPSERT INTO table [[AS] alias] [(column, ...)] VALUES (expr | DEFAULT, ...)
 *     [SET TTL ttl] [RETURNING select_list]
 * UPDATE table [[AS] alias] SET path = expr, ... | SET TTL ttl, ... WHERE cond [RETURNING select_list]
 * DELETE FROM table [[AS] alias] [WHERE cond] [RETURNING select_list]
 * </pre>
 * where {@code ttl} is {@code expr HOURS|DAYS} or {@code USING TABLE DEFAULT}. Conditions take
 * comparisons, AND/OR/NOT, IS [NOT] NULL, EXISTS, [NOT] IN and [NOT] BETWEEN; expressions take
 * literals, $variables, dotted JSON paths, arithmetic and the aggregates count, min, max, sum and avg,
 * and the values an INSERT, UPSERT or SET writes also take JSON object and array constructors. GROUP BY
 * and the ADD, PUT, REMOVE and JSON MERGE clauses of UPDATE are rejected. The DML grammar follows
 * {@code KVQL.g4} of the open-source Oracle NoSQL Database.
 */
public final class NosqlQueryParser {

    private static final Set<String> AGGREGATES = Set.of("COUNT", "MIN", "MAX", "SUM", "AVG");
    private static final Set<String> COMPARISONS = Set.of("=", "!=", "<>", "<", "<=", ">", ">=");

    public sealed interface Expr permits Literal, Variable, PathExpr, Compare, And, Or, Not, IsNull, Exists,
            In, Between, Arithmetic, Negate, Aggregate, MapConstructor, ArrayConstructor {
    }

    public record Literal(Object value) implements Expr {
    }

    public record Variable(String name) implements Expr {
    }

    public record PathExpr(List<String> steps) implements Expr {
    }

    public record Compare(String op, Expr left, Expr right) implements Expr {
    }

    public record And(Expr left, Expr right) implements Expr {
    }

    public record Or(Expr left, Expr right) implements Expr {
    }

    public record Not(Expr operand) implements Expr {
    }

    public record IsNull(Expr operand, boolean negated) implements Expr {
    }

    public record Exists(Expr operand) implements Expr {
    }

    public record In(Expr operand, List<Expr> values, boolean negated) implements Expr {
    }

    public record Between(Expr operand, Expr low, Expr high, boolean negated) implements Expr {
    }

    public record Arithmetic(char op, Expr left, Expr right) implements Expr {
    }

    public record Negate(Expr operand) implements Expr {
    }

    /** An aggregate call; {@code argument} is null for {@code count(*)}. */
    public record Aggregate(String function, Expr argument) implements Expr {
    }

    public record MapEntry(Expr key, Expr value) {
    }

    /** A JSON object written in the statement: {@code {"a" : 1}}. */
    public record MapConstructor(List<MapEntry> entries) implements Expr {
    }

    /** A JSON array written in the statement: {@code [1, 2]}. */
    public record ArrayConstructor(List<Expr> items) implements Expr {
    }

    /** The expressions {@code expr} is made of, one level down. */
    public static List<Expr> operands(Expr expr) {
        return switch (expr) {
            case Literal ignored -> List.of();
            case Variable ignored -> List.of();
            case PathExpr ignored -> List.of();
            case Compare compare -> List.of(compare.left(), compare.right());
            case And and -> List.of(and.left(), and.right());
            case Or or -> List.of(or.left(), or.right());
            case Not not -> List.of(not.operand());
            case IsNull isNull -> List.of(isNull.operand());
            case Exists exists -> List.of(exists.operand());
            case In in -> {
                List<Expr> operands = new ArrayList<>(in.values());
                operands.addFirst(in.operand());
                yield operands;
            }
            case Between between -> List.of(between.operand(), between.low(), between.high());
            case Arithmetic arithmetic -> List.of(arithmetic.left(), arithmetic.right());
            case Negate negate -> List.of(negate.operand());
            case Aggregate aggregate -> aggregate.argument() == null ? List.of() : List.of(aggregate.argument());
            case MapConstructor map -> map.entries().stream().flatMap(e -> Stream.of(e.key(), e.value())).toList();
            case ArrayConstructor array -> array.items();
        };
    }

    public record SelectItem(Expr expr, String alias) {
    }

    public record OrderTerm(Expr expr, boolean descending, Boolean nullsFirst) {
    }

    /** A parsed statement. */
    public sealed interface Statement permits SelectQuery, InsertStatement, UpdateStatement, DeleteStatement {

        String tableName();

        /** What the results project: the SELECT itself or the RETURNING clause; null for a row count. */
        SelectQuery projection();
    }

    /** SET TTL: a number of hours or days, or the table's default TTL when {@code amount} is null. */
    public record TtlClause(Expr amount, boolean hours) {
    }

    /**
     * A parsed INSERT or UPSERT. {@code columns} is null when the statement lists none, and a null in
     * {@code values} is the DEFAULT keyword. {@code scope} names the table, its alias and the declared
     * variables.
     */
    public record InsertStatement(SelectQuery scope, boolean upsert, List<String> columns, List<Expr> values,
                                  TtlClause ttl, SelectQuery returning) implements Statement {

        @Override
        public String tableName() {
            return scope.tableName();
        }

        @Override
        public SelectQuery projection() {
            return returning;
        }
    }

    public record SetClause(PathExpr target, Expr value) {
    }

    /** A parsed UPDATE; {@code scope} selects the rows its WHERE clause matches. */
    public record UpdateStatement(SelectQuery scope, List<SetClause> sets, TtlClause ttl, SelectQuery returning)
            implements Statement {

        @Override
        public String tableName() {
            return scope.tableName();
        }

        @Override
        public SelectQuery projection() {
            return returning;
        }
    }

    /** A parsed DELETE; {@code scope} selects the rows its WHERE clause matches. */
    public record DeleteStatement(SelectQuery scope, SelectQuery returning) implements Statement {

        @Override
        public String tableName() {
            return scope.tableName();
        }

        @Override
        public SelectQuery projection() {
            return returning;
        }
    }

    /**
     * A parsed SELECT. {@code items} is null for {@code SELECT *}. {@code declared} maps each
     * DECLAREd variable (with its {@code $}) to its declared type.
     */
    public record SelectQuery(Map<String, String> declared, List<SelectItem> items, String tableName,
                              String alias, Expr where, List<OrderTerm> orderBy, Expr limit, Expr offset)
            implements Statement {

        @Override
        public SelectQuery projection() {
            return this;
        }

        public boolean aggregates() {
            return items != null && items.stream().anyMatch(i -> i.expr() instanceof Aggregate);
        }
    }

    private final NosqlTokens tokens;
    /** Whether the expression being parsed is a value to write, which may construct JSON. */
    private boolean writtenValue;
    /** Whether the expression being parsed belongs to an INSERT, which has no row to read columns from. */
    private boolean withoutRow;

    private NosqlQueryParser(String statement) {
        this.tokens = new NosqlTokens(statement);
    }

    /** Parses a SELECT statement. */
    public static SelectQuery parse(String statement) {
        NosqlQueryParser parser = new NosqlQueryParser(statement);
        return parser.query(parser.declarations());
    }

    /** Parses a SELECT, INSERT, UPSERT, UPDATE or DELETE statement. */
    public static Statement parseStatement(String statement) {
        NosqlQueryParser parser = new NosqlQueryParser(statement);
        Map<String, String> declared = parser.declarations();
        Token first = parser.tokens.peek();
        if (first.is("INSERT") || first.is("UPSERT")) {
            return parser.insert(declared);
        }
        if (first.is("UPDATE")) {
            return parser.update(declared);
        }
        if (first.is("DELETE")) {
            return parser.delete(declared);
        }
        return parser.query(declared);
    }

    private Map<String, String> declarations() {
        Map<String, String> declared = new LinkedHashMap<>();
        if (tokens.accept("DECLARE")) {
            do {
                Token variable = tokens.next();
                if (variable.kind() != Kind.VARIABLE) {
                    throw new NosqlSyntaxException("Expected a $variable at position " + variable.position());
                }
                declared.put(variable.text(), declaredType());
                tokens.expectSymbol(";");
            } while (tokens.peek().kind() == Kind.VARIABLE);
        }
        return declared;
    }

    private InsertStatement insert(Map<String, String> declared) {
        boolean upsert = tokens.next().is("UPSERT");
        tokens.expect("INTO");
        String table = tableName();
        String alias = optionalAlias(tokens.peek().is("VALUES"));
        List<String> columns = null;
        if (tokens.acceptSymbol("(")) {
            columns = new ArrayList<>();
            do {
                columns.add(tokens.identifier("a column name"));
            } while (tokens.acceptSymbol(","));
            tokens.expectSymbol(")");
        }
        tokens.expect("VALUES");
        tokens.expectSymbol("(");
        withoutRow = true;
        List<Expr> values = new ArrayList<>();
        do {
            values.add(tokens.accept("DEFAULT") ? null : writtenValue());
        } while (tokens.acceptSymbol(","));
        tokens.expectSymbol(")");
        TtlClause ttl = null;
        if (tokens.accept("SET")) {
            tokens.expect("TTL");
            ttl = ttl();
        }
        withoutRow = false;
        SelectQuery scope = scope(declared, table, alias, null);
        SelectQuery returning = returning(scope);
        tokens.expectEnd();
        return new InsertStatement(scope, upsert, columns, values, ttl, returning);
    }

    private UpdateStatement update(Map<String, String> declared) {
        tokens.expect("UPDATE");
        String table = tableName();
        String alias = optionalAlias(startsUpdateClause());
        List<SetClause> sets = new ArrayList<>();
        TtlClause ttl = null;
        boolean continuesSet = false;
        do {
            if (startsUpdateClause()) {
                Token clause = tokens.next();
                if (!clause.is("SET")) {
                    throw new NosqlSyntaxException((clause.is("JSON") ? "JSON MERGE" : clause.upper())
                            + " clauses of UPDATE are not supported by floci-oci; use SET");
                }
                if (tokens.peek().is("TTL") && !tokens.peek(1).isSymbol("=") && !tokens.peek(1).isSymbol(".")) {
                    tokens.next();
                    // Of several SET TTL clauses only the last takes effect.
                    ttl = ttl();
                    continuesSet = false;
                    continue;
                }
                continuesSet = true;
            } else if (!continuesSet) {
                throw tokens.error("Expected SET");
            }
            PathExpr target = target();
            tokens.expectSymbol("=");
            sets.add(new SetClause(target, writtenValue()));
        } while (tokens.acceptSymbol(","));
        tokens.expect("WHERE");
        SelectQuery scope = scope(declared, table, alias, expression());
        SelectQuery returning = returning(scope);
        tokens.expectEnd();
        return new UpdateStatement(scope, sets, ttl, returning);
    }

    private DeleteStatement delete(Map<String, String> declared) {
        tokens.expect("DELETE");
        tokens.expect("FROM");
        String table = tableName();
        String alias = optionalAlias(tokens.peek().is("WHERE") || tokens.peek().is("RETURNING"));
        Expr where = tokens.accept("WHERE") ? expression() : null;
        SelectQuery scope = scope(declared, table, alias, where);
        SelectQuery returning = returning(scope);
        tokens.expectEnd();
        return new DeleteStatement(scope, returning);
    }

    private static SelectQuery scope(Map<String, String> declared, String table, String alias, Expr where) {
        return new SelectQuery(declared, null, table, alias, where, List.of(), null, null);
    }

    private boolean startsUpdateClause() {
        Token token = tokens.peek();
        Token after = tokens.peek(1);
        if (after.isSymbol("=") || after.isSymbol(".")) {
            return false;
        }
        return token.is("SET") || token.is("ADD") || token.is("PUT") || token.is("REMOVE")
                || (token.is("JSON") && after.is("MERGE"));
    }

    private PathExpr target() {
        Token first = tokens.next();
        if (first.kind() != Kind.IDENT && first.kind() != Kind.VARIABLE) {
            throw new NosqlSyntaxException("Expected a column to update at position " + first.position());
        }
        List<String> steps = new ArrayList<>();
        steps.add(first.text());
        pathSteps(steps);
        if (tokens.peek().isSymbol("[")) {
            throw new NosqlSyntaxException("Array steps in the target of SET are not supported by floci-oci");
        }
        return new PathExpr(steps);
    }

    private Expr writtenValue() {
        writtenValue = true;
        Expr value = expression();
        writtenValue = false;
        return value;
    }

    private TtlClause ttl() {
        if (tokens.accept("USING")) {
            tokens.expect("TABLE");
            tokens.expect("DEFAULT");
            return new TtlClause(null, false);
        }
        Expr amount = additive();
        // KVQL.g4 spells the units HOURS or H and DAYS or D.
        if (tokens.accept("HOURS") || tokens.accept("H")) {
            return new TtlClause(amount, true);
        }
        if (tokens.accept("DAYS") || tokens.accept("D")) {
            return new TtlClause(amount, false);
        }
        throw tokens.error("Expected HOURS or DAYS");
    }

    /** The RETURNING clause as a SELECT over the rows the statement wrote; null when there is none. */
    private SelectQuery returning(SelectQuery scope) {
        if (!tokens.accept("RETURNING")) {
            return null;
        }
        SelectQuery returning = new SelectQuery(scope.declared(), selectList(), scope.tableName(), scope.alias(),
                null, List.of(), null, null);
        if (returning.aggregates()) {
            throw new NosqlSyntaxException("Aggregates in a RETURNING clause are not supported by floci-oci");
        }
        return returning;
    }

    /** The items of a select list, or null for {@code *}. */
    private List<SelectItem> selectList() {
        if (tokens.acceptSymbol("*")) {
            return null;
        }
        List<SelectItem> items = new ArrayList<>();
        do {
            Expr expr = expression();
            String alias = null;
            if (tokens.accept("AS")) {
                alias = tokens.identifier("a column alias");
            }
            items.add(new SelectItem(expr, alias));
        } while (tokens.acceptSymbol(","));
        return items;
    }

    private String tableName() {
        String table = tokens.identifier("a table name");
        while (tokens.acceptSymbol(".")) {
            table = table + "." + tokens.identifier("a child table name");
        }
        return table;
    }

    /** The table alias, if the next token is one rather than, as {@code atClause} says, the next clause. */
    private String optionalAlias(boolean atClause) {
        if (tokens.accept("AS")) {
            return aliasName();
        }
        if (tokens.peek().kind() == Kind.VARIABLE || (tokens.peek().kind() == Kind.IDENT && !atClause)) {
            return aliasName();
        }
        return null;
    }

    private SelectQuery query(Map<String, String> declared) {
        tokens.expect("SELECT");
        List<SelectItem> items = selectList();
        tokens.expect("FROM");
        String table = tableName();
        String alias = optionalAlias(isClauseKeyword(tokens.peek()));
        Expr where = null;
        if (tokens.accept("WHERE")) {
            where = expression();
        }
        if (tokens.peek().is("GROUP")) {
            throw new NosqlSyntaxException("GROUP BY is not supported by floci-oci");
        }
        List<OrderTerm> orderBy = new ArrayList<>();
        if (tokens.accept("ORDER")) {
            tokens.expect("BY");
            do {
                Expr expr = expression();
                boolean descending = false;
                if (tokens.accept("DESC")) {
                    descending = true;
                } else {
                    tokens.accept("ASC");
                }
                Boolean nullsFirst = null;
                if (tokens.accept("NULLS")) {
                    if (tokens.accept("FIRST")) {
                        nullsFirst = true;
                    } else {
                        tokens.expect("LAST");
                        nullsFirst = false;
                    }
                }
                orderBy.add(new OrderTerm(expr, descending, nullsFirst));
            } while (tokens.acceptSymbol(","));
        }
        Expr limit = null;
        if (tokens.accept("LIMIT")) {
            limit = additive();
        }
        Expr offset = null;
        if (tokens.accept("OFFSET")) {
            offset = additive();
        }
        tokens.expectEnd();
        SelectQuery query = new SelectQuery(declared, items, table, alias, where, orderBy, limit, offset);
        if (query.aggregates() && query.items().stream().anyMatch(i -> !(i.expr() instanceof Aggregate))) {
            throw new NosqlSyntaxException("Mixing aggregate and non-aggregate SELECT expressions needs"
                    + " GROUP BY, which floci-oci does not support");
        }
        return query;
    }

    private String declaredType() {
        StringBuilder type = new StringBuilder(tokens.identifier("a variable type").toUpperCase(Locale.ROOT));
        int depth = 0;
        while (!tokens.atEnd() && (depth > 0 || !tokens.peek().isSymbol(";"))) {
            Token token = tokens.next();
            if (token.isSymbol("(")) {
                depth++;
            } else if (token.isSymbol(")")) {
                depth--;
            }
            type.append(token.text());
        }
        return type.toString();
    }

    private String aliasName() {
        Token token = tokens.next();
        if (token.kind() != Kind.IDENT && token.kind() != Kind.VARIABLE) {
            throw new NosqlSyntaxException("Expected a table alias at position " + token.position());
        }
        return token.text();
    }

    private static boolean isClauseKeyword(Token token) {
        return token.is("WHERE") || token.is("ORDER") || token.is("LIMIT") || token.is("OFFSET")
                || token.is("GROUP");
    }

    private Expr expression() {
        return or();
    }

    private Expr or() {
        Expr left = and();
        while (tokens.accept("OR")) {
            left = new Or(left, and());
        }
        return left;
    }

    private Expr and() {
        Expr left = not();
        while (tokens.accept("AND")) {
            left = new And(left, not());
        }
        return left;
    }

    private Expr not() {
        if (tokens.accept("NOT")) {
            return new Not(not());
        }
        if (tokens.accept("EXISTS")) {
            return new Exists(additive());
        }
        return comparison();
    }

    private Expr comparison() {
        Expr left = additive();
        Token token = tokens.peek();
        if (token.kind() == Kind.SYMBOL && COMPARISONS.contains(token.text())) {
            tokens.next();
            String op = "<>".equals(token.text()) ? "!=" : token.text();
            return new Compare(op, left, additive());
        }
        if (tokens.accept("IS")) {
            boolean negated = tokens.accept("NOT");
            tokens.expect("NULL");
            return new IsNull(left, negated);
        }
        boolean negated = false;
        if (token.is("NOT") && (tokens.peek(1).is("IN") || tokens.peek(1).is("BETWEEN"))) {
            tokens.next();
            negated = true;
        }
        if (tokens.accept("IN")) {
            tokens.expectSymbol("(");
            List<Expr> values = new ArrayList<>();
            do {
                values.add(additive());
            } while (tokens.acceptSymbol(","));
            tokens.expectSymbol(")");
            return new In(left, values, negated);
        }
        if (tokens.accept("BETWEEN")) {
            Expr low = additive();
            tokens.expect("AND");
            Expr high = additive();
            return new Between(left, low, high, negated);
        }
        if (negated) {
            throw tokens.error("Expected IN or BETWEEN after NOT");
        }
        return left;
    }

    private Expr additive() {
        Expr left = multiplicative();
        while (true) {
            if (tokens.acceptSymbol("+")) {
                left = new Arithmetic('+', left, multiplicative());
            } else if (tokens.acceptSymbol("-")) {
                left = new Arithmetic('-', left, multiplicative());
            } else {
                return left;
            }
        }
    }

    private Expr multiplicative() {
        Expr left = unary();
        while (true) {
            if (tokens.acceptSymbol("*")) {
                left = new Arithmetic('*', left, unary());
            } else if (tokens.acceptSymbol("/")) {
                left = new Arithmetic('/', left, unary());
            } else {
                return left;
            }
        }
    }

    private Expr unary() {
        if (tokens.acceptSymbol("-")) {
            return new Negate(unary());
        }
        if (tokens.acceptSymbol("+")) {
            return unary();
        }
        return primary();
    }

    private Expr primary() {
        Token token = tokens.next();
        switch (token.kind()) {
            case NUMBER -> {
                return new Literal(number(token.text()));
            }
            case STRING -> {
                return new Literal(token.text());
            }
            case VARIABLE -> {
                List<String> steps = new ArrayList<>();
                steps.add(token.text());
                pathSteps(steps);
                if (steps.size() == 1) {
                    return new Variable(token.text());
                }
                if (withoutRow) {
                    throw new NosqlSyntaxException("Paths into a variable are not supported by floci-oci in"
                            + " an INSERT or UPSERT: " + String.join(".", steps));
                }
                return new PathExpr(steps);
            }
            case SYMBOL -> {
                if (token.isSymbol("(")) {
                    Expr inner = expression();
                    tokens.expectSymbol(")");
                    return inner;
                }
                if (token.isSymbol("{") || token.isSymbol("[")) {
                    if (!writtenValue) {
                        throw new NosqlSyntaxException("JSON constructors are supported by floci-oci only in the"
                                + " values of INSERT, UPSERT and UPDATE SET, at position " + token.position());
                    }
                    return token.isSymbol("{") ? mapConstructor() : arrayConstructor();
                }
                throw new NosqlSyntaxException("Unexpected '" + token.text() + "' at position " + token.position());
            }
            case IDENT -> {
                if (token.is("TRUE") || token.is("FALSE")) {
                    return new Literal(Boolean.parseBoolean(token.text().toLowerCase(Locale.ROOT)));
                }
                if (token.is("NULL")) {
                    return new Literal(null);
                }
                if (tokens.peek().isSymbol("(")) {
                    return functionCall(token);
                }
                if (withoutRow) {
                    throw new NosqlSyntaxException("An INSERT or UPSERT has no row to read " + token.text()
                            + " from, at position " + token.position());
                }
                List<String> steps = new ArrayList<>();
                steps.add(token.text());
                pathSteps(steps);
                return new PathExpr(steps);
            }
            default -> throw new NosqlSyntaxException("Unexpected end of statement");
        }
    }

    private Expr mapConstructor() {
        List<MapEntry> entries = new ArrayList<>();
        if (!tokens.acceptSymbol("}")) {
            do {
                Expr key = expression();
                tokens.expectSymbol(":");
                entries.add(new MapEntry(key, expression()));
            } while (tokens.acceptSymbol(","));
            tokens.expectSymbol("}");
        }
        return new MapConstructor(entries);
    }

    private Expr arrayConstructor() {
        List<Expr> items = new ArrayList<>();
        if (!tokens.acceptSymbol("]")) {
            do {
                items.add(expression());
            } while (tokens.acceptSymbol(","));
            tokens.expectSymbol("]");
        }
        return new ArrayConstructor(items);
    }

    private void pathSteps(List<String> steps) {
        while (tokens.acceptSymbol(".")) {
            Token step = tokens.next();
            if (step.kind() != Kind.IDENT && step.kind() != Kind.STRING) {
                throw new NosqlSyntaxException("Expected a field name at position " + step.position());
            }
            steps.add(step.text());
        }
    }

    private Expr functionCall(Token name) {
        String function = name.upper();
        if (!AGGREGATES.contains(function)) {
            throw new NosqlSyntaxException("Function " + name.text() + " is not supported by floci-oci");
        }
        tokens.expectSymbol("(");
        Expr argument = null;
        if ("COUNT".equals(function) && tokens.acceptSymbol("*")) {
            tokens.expectSymbol(")");
            return new Aggregate(function, null);
        }
        argument = expression();
        tokens.expectSymbol(")");
        return new Aggregate(function, argument);
    }

    private static Object number(String text) {
        if (text.contains(".") || text.contains("e") || text.contains("E")) {
            double value = Double.parseDouble(text);
            BigDecimal exact = decimal(text);
            // A literal no DOUBLE holds exactly as written is a NUMBER, so storing it loses no digits.
            if (Double.isInfinite(value) || exact.compareTo(BigDecimal.valueOf(value)) != 0) {
                return exact;
            }
            return value;
        }
        try {
            long value = Long.parseLong(text);
            if (value >= Integer.MIN_VALUE && value <= Integer.MAX_VALUE) {
                return (int) value;
            }
            return value;
        } catch (NumberFormatException e) {
            return new BigDecimal(text);
        }
    }

    private static BigDecimal decimal(String text) {
        try {
            return new BigDecimal(text);
        } catch (NumberFormatException e) {
            throw new NosqlSyntaxException("The number " + text + " is out of range");
        }
    }
}
