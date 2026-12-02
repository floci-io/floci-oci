package io.floci.oci.services.identity.policy;

import io.floci.oci.core.common.OciException;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * Parses the OCI policy language:
 *
 * <pre>
 *   statement := (allow | deny) subject [to] (verb resource-type | "{" permission ("," permission)* "}")
 *                in location [where condition]
 *   subject   := any-user | any-group | (group | dynamic-group | service) name ("," name)*
 *   name      := [id] word | 'quoted' | domain/name, each a word or 'quoted'
 *   verb      := inspect | read | use | manage
 *   location  := tenancy | compartment [id] name
 *   condition := (any | all) "{" condition ("," condition)* "}" | variable [operator value]
 *   operator  := = | != | before | after | in "(" value ("," value)* ")" | not in "(" ... ")"
 *   value     := 'quoted' | /pattern/ | word
 * </pre>
 *
 * <p>Keywords are case-insensitive, and {@code to} is optional, as on real OCI. Permissions and
 * condition variables are not checked against a vocabulary: real OCI accepts a permission, a variable
 * or an operation that does not exist. Resource-types are not checked either, because Oracle
 * publishes no machine-readable list; real OCI refuses an unknown one.
 *
 * <p>The messages follow the ones real OCI returns for the same mistake where one was observed.
 *
 * <p>Cross-tenancy statements ({@code define}, {@code admit}, {@code endorse}, and {@code deny admit}
 * or {@code deny endorse}) are accepted without being parsed.
 */
public final class PolicyStatementParser {

    private static final Set<String> VERBS = Set.of("inspect", "read", "use", "manage");
    private static final Set<String> CROSS_TENANCY = Set.of("define", "admit", "endorse");
    private static final String PUNCTUATION = "{}(),";
    /** Keeps a statement of nothing but nested blocks from exhausting the stack; real OCI accepts 3,000 levels. */
    private static final int MAX_CONDITION_DEPTH = 100;

    /**
     * One parsed {@code Allow} or {@code Deny} statement of the OCI policy language:
     * {@code <effect> <subject> to <verb> <resource-type> in <location> [where <condition>]}.
     *
     * @param permissions  the permission set of a {@code to {PERMISSION, ...}} statement; empty when the
     *                     statement names a {@code verb} and a {@code resourceType} instead
     * @param condition    null when the statement has no {@code where} clause
     */
    public record Statement(Effect effect, Subject subject, String verb, List<String> permissions,
                            String resourceType, Location location, Condition condition) {
    }

    public enum Effect {
        ALLOW, DENY
    }

    public enum SubjectKind {
        ANY_USER, ANY_GROUP, GROUP, DYNAMIC_GROUP, SERVICE
    }

    /** Who a statement applies to. {@code names} is empty for {@code any-user} and {@code any-group}. */
    public record Subject(SubjectKind kind, List<Principal> names) {
    }

    /**
     * A group, dynamic group or service named in a subject.
     *
     * @param domain the identity domain of a {@code 'domain'/'name'} reference, or null
     * @param byId   true for an {@code id <ocid>} reference, where {@code name} is the OCID
     */
    public record Principal(String domain, String name, boolean byId) {
    }

    /**
     * Where a statement applies.
     *
     * @param compartment null for {@code in tenancy}; otherwise a compartment name, a
     *                    colon-separated compartment path, or the OCID of an {@code id} reference
     */
    public record Location(String compartment, boolean byId) {
    }

    public sealed interface Condition permits Match, Group {
    }

    /**
     * One comparison of a {@code where} clause.
     *
     * @param operator {@code =}, {@code !=}, {@code in}, {@code not in}, {@code before} or {@code after};
     *                 null, with no values, for a condition that names a variable and nothing else
     */
    public record Match(String variable, String operator, List<Value> values) implements Condition {
    }

    /** An {@code any {...}} or {@code all {...}} block. */
    public record Group(boolean all, List<Condition> conditions) implements Condition {
    }

    /** A condition value: a literal, or a {@code /pattern/} whose {@code *} matches any run of characters. */
    public record Value(String text, boolean pattern) {
    }

    private final String statement;
    private final List<Token> tokens;
    private int next;
    private int conditionDepth;

    private PolicyStatementParser(String statement) {
        this.statement = statement;
        this.tokens = tokenize(statement);
    }

    /** Checks every statement, failing with 400 InvalidParameter on the first one that does not parse. */
    public static void validate(List<String> statements) {
        for (String statement : statements) {
            parse(statement);
        }
    }

    /**
     * The parsed statement, or empty for a cross-tenancy statement.
     *
     * @throws OciException 400 InvalidParameter when the statement is not valid policy syntax
     */
    public static Optional<Statement> parse(String statement) {
        if (statement == null || statement.isBlank()) {
            throw OciException.invalidParameter("Invalid Parameter");
        }
        return new PolicyStatementParser(statement).statement();
    }

    private Optional<Statement> statement() {
        Token first = take(TokenKind.WORD);
        String keyword = first.text().toLowerCase(Locale.ROOT);
        if (CROSS_TENANCY.contains(keyword)
                || ("deny".equals(keyword) && peekIs(TokenKind.WORD) && CROSS_TENANCY.contains(peekWord()))) {
            return Optional.empty();
        }
        Effect effect = switch (keyword) {
            case "allow" -> Effect.ALLOW;
            case "deny" -> Effect.DENY;
            default -> throw unexpected(first);
        };
        Subject subject = subject();
        if (peekIs(TokenKind.WORD) && "to".equals(peekWord())) {
            next++;
        }
        String verb = null;
        String resourceType = null;
        List<String> permissions = List.of();
        if (peekIs("{")) {
            permissions = permissions();
        } else {
            Token verbToken = take(TokenKind.WORD);
            Token resourceToken = take(TokenKind.WORD);
            verb = verbToken.text().toLowerCase(Locale.ROOT);
            resourceType = resourceToken.text().toLowerCase(Locale.ROOT);
            if (!VERBS.contains(verb)) {
                throw OciException.invalidParameter("no permissions found for metaverb: " + verbToken.text()
                        + " and resource-kind: " + resourceToken.text());
            }
        }
        expectWord("in");
        Location location = location();
        Condition condition = null;
        if (peekIs(TokenKind.WORD) && "where".equals(peekWord())) {
            next++;
            condition = condition();
        }
        if (next < tokens.size()) {
            throw OciException.invalidParameter("Invalid parameter");
        }
        return Optional.of(new Statement(effect, subject, verb, permissions, resourceType, location, condition));
    }

    private Subject subject() {
        Token subject = take(TokenKind.WORD);
        return switch (subject.text().toLowerCase(Locale.ROOT)) {
            case "any-user" -> new Subject(SubjectKind.ANY_USER, List.of());
            case "any-group" -> new Subject(SubjectKind.ANY_GROUP, List.of());
            case "group" -> new Subject(SubjectKind.GROUP, principals());
            case "dynamic-group" -> new Subject(SubjectKind.DYNAMIC_GROUP, principals());
            case "service" -> new Subject(SubjectKind.SERVICE, principals());
            default -> throw unexpected(subject);
        };
    }

    private List<Principal> principals() {
        List<Principal> principals = new ArrayList<>();
        do {
            boolean byId = peekIs(TokenKind.WORD) && "id".equals(peekWord());
            if (byId) {
                next++;
            }
            String name = name();
            String domain = null;
            if (peekIs("/")) {
                next++;
                domain = name;
                name = name();
            }
            principals.add(new Principal(domain, name, byId));
        } while (skip(","));
        return principals;
    }

    private List<String> permissions() {
        List<String> permissions = new ArrayList<>();
        expect("{");
        do {
            permissions.add(take(TokenKind.WORD).text());
        } while (skip(","));
        expect("}");
        return permissions;
    }

    private Location location() {
        Token scope = take(TokenKind.WORD);
        String keyword = scope.text().toLowerCase(Locale.ROOT);
        if ("tenancy".equals(keyword)) {
            return new Location(null, false);
        }
        if (!"compartment".equals(keyword)) {
            throw unexpected(scope);
        }
        boolean byId = peekIs(TokenKind.WORD) && "id".equals(peekWord());
        if (byId) {
            next++;
        }
        return new Location(name(), byId);
    }

    private Condition condition() {
        if (peekIs(TokenKind.WORD) && Set.of("any", "all").contains(peekWord()) && nextIs(1, "{")) {
            if (++conditionDepth > MAX_CONDITION_DEPTH) {
                throw OciException.invalidParameter("Invalid parameter");
            }
            boolean all = "all".equals(word());
            List<Condition> conditions = new ArrayList<>();
            next++;
            do {
                conditions.add(condition());
            } while (skip(","));
            if (!skip("}")) {
                throw OciException.invalidParameter("Invalid parameter");
            }
            conditionDepth--;
            return new Group(all, conditions);
        }
        String variable = take(TokenKind.WORD).text();
        if (next >= tokens.size() || peekIs(",") || peekIs("}")) {
            // Real OCI stores a condition that names a variable and nothing else.
            return new Match(variable, null, List.of());
        }
        Token operator = take(null);
        if (operator.kind() == TokenKind.OPERATOR) {
            return new Match(variable, operator.text(), List.of(value()));
        }
        String keyword = operator.kind() == TokenKind.WORD ? operator.text().toLowerCase(Locale.ROOT) : "";
        return switch (keyword) {
            case "before", "after" -> new Match(variable, keyword, List.of(value()));
            case "in" -> new Match(variable, "in", values());
            case "not" -> {
                expectWord("in");
                yield new Match(variable, "not in", values());
            }
            default -> throw unexpected(operator);
        };
    }

    private List<Value> values() {
        List<Value> values = new ArrayList<>();
        expect("(");
        do {
            values.add(value());
        } while (skip(","));
        expect(")");
        return values;
    }

    private Value value() {
        Token token = take(null);
        return switch (token.kind()) {
            case QUOTED, WORD -> new Value(token.text(), false);
            case PATTERN -> new Value(token.text(), true);
            default -> throw unexpected(token);
        };
    }

    /** A bare or quoted name. */
    private String name() {
        Token token = take(null);
        if (token.kind() != TokenKind.WORD && token.kind() != TokenKind.QUOTED) {
            throw unexpected(token);
        }
        return token.text();
    }

    /** The next token as a lower-cased keyword. */
    private String word() {
        return take(TokenKind.WORD).text().toLowerCase(Locale.ROOT);
    }

    private void expectWord(String keyword) {
        Token token = take(TokenKind.WORD);
        if (!keyword.equalsIgnoreCase(token.text())) {
            throw unexpected(token);
        }
    }

    private void expect(String punctuation) {
        Token token = take(TokenKind.PUNCTUATION);
        if (!punctuation.equals(token.text())) {
            throw unexpected(token);
        }
    }

    private boolean skip(String punctuation) {
        if (peekIs(punctuation)) {
            next++;
            return true;
        }
        return false;
    }

    /** The next token, which must be of {@code kind} unless that is null. */
    private Token take(TokenKind kind) {
        if (next >= tokens.size()) {
            throw unexpected("<EOF>", statement.length());
        }
        Token token = tokens.get(next++);
        if (kind != null && token.kind() != kind) {
            throw unexpected(token);
        }
        return token;
    }

    private boolean peekIs(TokenKind kind) {
        return next < tokens.size() && tokens.get(next).kind() == kind;
    }

    private boolean peekIs(String punctuation) {
        return nextIs(0, punctuation);
    }

    private boolean nextIs(int offset, String punctuation) {
        return next + offset < tokens.size() && tokens.get(next + offset).kind() == TokenKind.PUNCTUATION
                && tokens.get(next + offset).text().equals(punctuation);
    }

    private String peekWord() {
        return tokens.get(next).text().toLowerCase(Locale.ROOT);
    }

    private static OciException unexpected(Token token) {
        String text = switch (token.kind()) {
            case QUOTED -> "'" + token.text() + "'";
            case PATTERN -> "/" + token.text() + "/";
            default -> token.text();
        };
        return unexpected(text, token.position());
    }

    /** The message real OCI returns for a token its policy parser does not expect. */
    private static OciException unexpected(String token, int position) {
        return OciException.invalidParameter(
                "Failed to parse policy due to an issue with token: " + token + " at character: " + position);
    }

    /** The lexer error real OCI returns for a quote or a pattern that is never closed. */
    private static OciException unterminated(String statement, int position) {
        return OciException.invalidParameter("1:" + position + "LexerNoViableAltException('"
                + statement.charAt(position) + "'): token recognition error at: '" + statement.substring(position)
                + "'");
    }

    private enum TokenKind {
        WORD, QUOTED, PATTERN, OPERATOR, PUNCTUATION
    }

    private record Token(TokenKind kind, String text, int position) {
    }

    private static List<Token> tokenize(String statement) {
        List<Token> tokens = new ArrayList<>();
        int i = 0;
        while (i < statement.length()) {
            char c = statement.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
            } else if (c == '\'') {
                int end = statement.indexOf('\'', i + 1);
                if (end < 0) {
                    throw unterminated(statement, i);
                }
                tokens.add(new Token(TokenKind.QUOTED, statement.substring(i + 1, end), i));
                i = end + 1;
            } else if (c == '/' && !startsValue(tokens)) {
                // domain/name: outside a condition value, a slash separates an identity domain from a group.
                tokens.add(new Token(TokenKind.PUNCTUATION, "/", i));
                i++;
            } else if (c == '/') {
                int end = statement.indexOf('/', i + 1);
                if (end < 0) {
                    throw unterminated(statement, i);
                }
                tokens.add(new Token(TokenKind.PATTERN, statement.substring(i + 1, end), i));
                i = end + 1;
            } else if (PUNCTUATION.indexOf(c) >= 0) {
                tokens.add(new Token(TokenKind.PUNCTUATION, String.valueOf(c), i));
                i++;
            } else if (c == '=') {
                tokens.add(new Token(TokenKind.OPERATOR, "=", i));
                i++;
            } else if (c == '!' && i + 1 < statement.length() && statement.charAt(i + 1) == '=') {
                tokens.add(new Token(TokenKind.OPERATOR, "!=", i));
                i += 2;
            } else {
                int end = i;
                while (end < statement.length() && !endsWord(statement, end)) {
                    end++;
                }
                if (end == i) {
                    throw unexpected(String.valueOf(c), i);
                }
                tokens.add(new Token(TokenKind.WORD, statement.substring(i, end), i));
                i = end;
            }
        }
        return tokens;
    }

    /** Whether the next token is a condition value: only there does a slash open a /pattern/. */
    private static boolean startsValue(List<Token> tokens) {
        if (tokens.isEmpty()) {
            return false;
        }
        Token previous = tokens.get(tokens.size() - 1);
        return previous.kind() == TokenKind.OPERATOR
                || (previous.kind() == TokenKind.PUNCTUATION && "(,".contains(previous.text()));
    }

    private static boolean endsWord(String statement, int index) {
        char c = statement.charAt(index);
        return Character.isWhitespace(c) || c == '\'' || c == '/' || c == '=' || c == '!'
                || PUNCTUATION.indexOf(c) >= 0;
    }
}
