package io.floci.oci.services.loadbalancer;

import io.floci.oci.core.common.OciException;
import io.floci.oci.core.common.QueryText;
import io.vertx.core.MultiMap;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * OCI Load Balancer routing policy condition language V1 (routing_policy_conditions.htm): parsed once into an
 * immutable tree and evaluated against each HTTP request.
 */
final class LoadBalancerRoutingCondition {

    static final int MAX_DEPTH = 32;

    private final Node root;

    private LoadBalancerRoutingCondition(Node root) {
        this.root = root;
    }

    static LoadBalancerRoutingCondition parse(String text) {
        if (text == null || text.isBlank()) {
            throw OciException.invalidParameter("Invalid condition: empty condition at position 0");
        }
        Parser parser = new Parser(tokenize(text));
        Node node = parser.parseCondition(0);
        parser.expectEnd();
        return new LoadBalancerRoutingCondition(node);
    }

    boolean matches(Request request) {
        return root.matches(request);
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof LoadBalancerRoutingCondition condition && root.equals(condition.root);
    }

    @Override
    public int hashCode() {
        return root.hashCode();
    }

    /** Request attributes exposed to routing policy conditions. */
    record Request(String path, Map<String, List<String>> headers, Map<String, List<String>> query,
                   Map<String, List<String>> cookies) {

        static Request of(String path, String rawQuery, MultiMap headers, String authorityHost) {
            Map<String, List<String>> normalizedHeaders = new LinkedHashMap<>();
            if (headers != null) {
                for (Map.Entry<String, String> entry : headers) {
                    String key = entry.getKey().toLowerCase(Locale.ROOT);
                    normalizedHeaders.computeIfAbsent(key, ignored -> new ArrayList<>()).add(entry.getValue());
                }
            }
            if (!normalizedHeaders.containsKey("host") && authorityHost != null && !authorityHost.isBlank()) {
                normalizedHeaders.put("host", List.of(authorityHost));
            }
            List<String> cookieHeaders = normalizedHeaders.getOrDefault("cookie", List.of());
            return new Request(path == null ? "" : path, normalizedHeaders, parseQuery(rawQuery),
                    parseCookies(cookieHeaders));
        }

        static Map<String, List<String>> parseQuery(String rawQuery) {
            if (rawQuery == null || rawQuery.isEmpty()) {
                return Map.of();
            }
            Map<String, List<String>> result = new LinkedHashMap<>();
            int start = 0;
            while (start <= rawQuery.length()) {
                int amp = rawQuery.indexOf('&', start);
                int end = amp < 0 ? rawQuery.length() : amp;
                String pair = rawQuery.substring(start, end);
                int eq = pair.indexOf('=');
                if (eq > 0) {
                    String key = QueryText.decode(pair.substring(0, eq));
                    String value = QueryText.decode(pair.substring(eq + 1));
                    result.computeIfAbsent(key, ignored -> new ArrayList<>()).add(value);
                }
                if (amp < 0) {
                    break;
                }
                start = amp + 1;
            }
            return result;
        }

        static Map<String, List<String>> parseCookies(List<String> cookieHeaders) {
            if (cookieHeaders == null || cookieHeaders.isEmpty()) {
                return Map.of();
            }
            Map<String, List<String>> result = new LinkedHashMap<>();
            for (String header : cookieHeaders) {
                if (header == null) {
                    continue;
                }
                int start = 0;
                while (start <= header.length()) {
                    int semi = header.indexOf(';', start);
                    int end = semi < 0 ? header.length() : semi;
                    String pair = header.substring(start, end);
                    int eq = pair.indexOf('=');
                    if (eq > 0) {
                        String name = pair.substring(0, eq).trim();
                        if (!name.isEmpty()) {
                            String value = pair.substring(eq + 1).trim();
                            result.computeIfAbsent(name, ignored -> new ArrayList<>()).add(value);
                        }
                    }
                    if (semi < 0) {
                        break;
                    }
                    start = semi + 1;
                }
            }
            return result;
        }

        boolean hasKey(MapVariable variable, StringLiteral key) {
            if (variable == MapVariable.HEADERS) {
                return headers.containsKey(key.value().toLowerCase(Locale.ROOT));
            }
            Map<String, List<String>> map = variable == MapVariable.QUERY ? query : cookies;
            if (!key.caseInsensitive()) {
                return map.containsKey(key.value());
            }
            String expected = key.value().toLowerCase(Locale.ROOT);
            for (String candidate : map.keySet()) {
                if (candidate.toLowerCase(Locale.ROOT).equals(expected)) {
                    return true;
                }
            }
            return false;
        }

        List<String> values(MapVariable variable, StringLiteral key) {
            if (variable == MapVariable.HEADERS) {
                return headers.getOrDefault(key.value().toLowerCase(Locale.ROOT), List.of());
            }
            Map<String, List<String>> map = variable == MapVariable.QUERY ? query : cookies;
            if (!key.caseInsensitive()) {
                return map.getOrDefault(key.value(), List.of());
            }
            String expected = key.value().toLowerCase(Locale.ROOT);
            List<String> collected = new ArrayList<>();
            for (Map.Entry<String, List<String>> entry : map.entrySet()) {
                if (entry.getKey().toLowerCase(Locale.ROOT).equals(expected)) {
                    collected.addAll(entry.getValue());
                }
            }
            return collected;
        }
    }

    private enum MapVariable {
        HEADERS("http.request.headers"),
        QUERY("http.request.url.query"),
        COOKIES("http.request.cookies");

        private final String name;

        MapVariable(String name) {
            this.name = name;
        }

        static MapVariable fromName(String text) {
            for (MapVariable variable : values()) {
                if (variable.name.equals(text)) {
                    return variable;
                }
            }
            return null;
        }
    }

    private enum StringOp {
        EQ, SW, EW
    }

    private sealed interface Node permits Combinator, StringPredicate, InPredicate {
        boolean matches(Request request);
    }

    private record Combinator(boolean all, boolean negated, List<Node> children) implements Node {
        @Override
        public boolean matches(Request request) {
            boolean matched = all;
            for (Node child : children) {
                boolean value = child.matches(request);
                if (all && !value) {
                    matched = false;
                    break;
                }
                if (!all && value) {
                    matched = true;
                    break;
                }
            }
            return negated ? !matched : matched;
        }
    }

    private record StringPredicate(Value left, StringOp op, boolean negated, Value right) implements Node {
        @Override
        public boolean matches(Request request) {
            boolean ignoreCase = left.caseInsensitive() || right.caseInsensitive();
            List<String> leftValues = left.resolve(request);
            List<String> rightValues = right.resolve(request);
            boolean matched = anyMatches(leftValues, rightValues, op, ignoreCase);
            return negated ? !matched : matched;
        }

        private static boolean anyMatches(List<String> leftValues, List<String> rightValues, StringOp op,
                                          boolean ignoreCase) {
            for (String left : leftValues) {
                String l = ignoreCase ? left.toLowerCase(Locale.ROOT) : left;
                for (String right : rightValues) {
                    String r = ignoreCase ? right.toLowerCase(Locale.ROOT) : right;
                    boolean hit = switch (op) {
                        case EQ -> l.equals(r);
                        case SW -> l.startsWith(r);
                        case EW -> l.endsWith(r);
                    };
                    if (hit) {
                        return true;
                    }
                }
            }
            return false;
        }
    }

    private record InPredicate(StringLiteral key, MapVariable variable, boolean negated) implements Node {
        @Override
        public boolean matches(Request request) {
            boolean present = request.hasKey(variable, key);
            return negated ? !present : present;
        }
    }

    private sealed interface Value permits StringLiteral, PathValue, MapLookup {
        boolean caseInsensitive();

        List<String> resolve(Request request);
    }

    private record StringLiteral(String value, boolean caseInsensitive) implements Value {
        @Override
        public List<String> resolve(Request request) {
            return List.of(value);
        }
    }

    private record PathValue() implements Value {
        private static final PathValue INSTANCE = new PathValue();

        @Override
        public boolean caseInsensitive() {
            return false;
        }

        @Override
        public List<String> resolve(Request request) {
            return List.of(request.path());
        }
    }

    private record MapLookup(MapVariable variable, StringLiteral key) implements Value {
        @Override
        public boolean caseInsensitive() {
            return false;
        }

        @Override
        public List<String> resolve(Request request) {
            return request.values(variable, key);
        }
    }

    private enum TokenType {
        IDENT, STRING, LPAREN, RPAREN, LBRACKET, RBRACKET, COMMA, EQ, NEQ, EOF
    }

    private record Token(TokenType type, String text, int position) {
    }

    private static List<Token> tokenize(String input) {
        List<Token> tokens = new ArrayList<>();
        int length = input.length();
        int i = 0;
        while (i < length) {
            char c = input.charAt(i);
            if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                i++;
            } else if (c == '(') {
                tokens.add(new Token(TokenType.LPAREN, "(", i++));
            } else if (c == ')') {
                tokens.add(new Token(TokenType.RPAREN, ")", i++));
            } else if (c == '[') {
                tokens.add(new Token(TokenType.LBRACKET, "[", i++));
            } else if (c == ']') {
                tokens.add(new Token(TokenType.RBRACKET, "]", i++));
            } else if (c == ',') {
                tokens.add(new Token(TokenType.COMMA, ",", i++));
            } else if (c == '=') {
                int start = i++;
                if (i < length && input.charAt(i) == '=') {
                    i++;
                    tokens.add(new Token(TokenType.EQ, "==", start));
                } else {
                    tokens.add(new Token(TokenType.EQ, "=", start));
                }
            } else if (c == '!') {
                int start = i++;
                if (i < length && input.charAt(i) == '=') {
                    i++;
                    tokens.add(new Token(TokenType.NEQ, "!=", start));
                } else {
                    throw error("unexpected character '!'", start);
                }
            } else if (c == '\'' || c == '"') {
                int start = i;
                StringBuilder value = new StringBuilder();
                i++;
                boolean closed = false;
                while (i < length) {
                    char ch = input.charAt(i);
                    if (ch == '\\' && i + 1 < length) {
                        char next = input.charAt(i + 1);
                        if (next == c || next == '\\') {
                            value.append(next);
                            i += 2;
                            continue;
                        }
                    }
                    if (ch == c) {
                        closed = true;
                        i++;
                        break;
                    }
                    value.append(ch);
                    i++;
                }
                if (!closed) {
                    throw error("unterminated string literal", start);
                }
                tokens.add(new Token(TokenType.STRING, value.toString(), start));
            } else if (isIdentStart(c)) {
                int start = i++;
                while (i < length && isIdentPart(input.charAt(i))) {
                    i++;
                }
                tokens.add(new Token(TokenType.IDENT, input.substring(start, i), start));
            } else {
                throw error("unexpected character '" + c + "'", i);
            }
        }
        tokens.add(new Token(TokenType.EOF, "", length));
        return tokens;
    }

    private static boolean isIdentStart(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_';
    }

    private static boolean isIdentPart(char c) {
        return isIdentStart(c) || (c >= '0' && c <= '9') || c == '.';
    }

    private static OciException error(String detail, int position) {
        return OciException.invalidParameter("Invalid condition: " + detail + " at position " + position);
    }

    private static final class Parser {

        private final List<Token> tokens;
        private int index;

        private Parser(List<Token> tokens) {
            this.tokens = tokens;
        }

        private Token peek() {
            return tokens.get(index);
        }

        private Token next() {
            Token current = tokens.get(index);
            if (current.type() != TokenType.EOF) {
                index++;
            }
            return current;
        }

        private void expect(TokenType type, String label) {
            Token token = peek();
            if (token.type() != type) {
                throw error("expected " + label, token.position());
            }
            next();
        }

        private void expectEnd() {
            Token token = peek();
            if (token.type() != TokenType.EOF) {
                throw error("unexpected '" + token.text() + "'", token.position());
            }
        }

        private Node parseCondition(int depth) {
            if (depth > MAX_DEPTH) {
                throw error("nesting depth exceeds " + MAX_DEPTH, peek().position());
            }
            Token token = peek();
            if (token.type() == TokenType.IDENT) {
                if ("not".equals(token.text())) {
                    next();
                    Token combinator = peek();
                    if (combinator.type() == TokenType.IDENT
                            && ("any".equals(combinator.text()) || "all".equals(combinator.text()))) {
                        return parseCombinator(true, depth);
                    }
                    throw error("expected 'any' or 'all' after 'not'", combinator.position());
                }
                if ("any".equals(token.text()) || "all".equals(token.text())) {
                    return parseCombinator(false, depth);
                }
            }
            return parsePredicate();
        }

        private Node parseCombinator(boolean negated, int depth) {
            Token keyword = next();
            boolean all = "all".equals(keyword.text());
            expect(TokenType.LPAREN, "'('");
            List<Node> children = new ArrayList<>();
            children.add(parseCondition(depth + 1));
            while (peek().type() == TokenType.COMMA) {
                next();
                children.add(parseCondition(depth + 1));
            }
            expect(TokenType.RPAREN, "')'");
            return new Combinator(all, negated, List.copyOf(children));
        }

        private Node parsePredicate() {
            int leftPos = peek().position();
            Value left = parseValue();
            Token op = peek();
            if (op.type() == TokenType.IDENT && "in".equals(op.text())) {
                next();
                return parseInPredicate(left, leftPos, false);
            }
            if (op.type() == TokenType.IDENT && "not".equals(op.text())) {
                next();
                Token afterNot = peek();
                if (afterNot.type() == TokenType.IDENT && "in".equals(afterNot.text())) {
                    next();
                    return parseInPredicate(left, leftPos, true);
                }
                StringOp stringOp = parseStringOpWord(afterNot, true);
                next();
                Value right = parseValue();
                return new StringPredicate(left, stringOp, true, right);
            }
            if (op.type() == TokenType.EQ) {
                next();
                return new StringPredicate(left, StringOp.EQ, false, parseValue());
            }
            if (op.type() == TokenType.NEQ) {
                next();
                return new StringPredicate(left, StringOp.EQ, true, parseValue());
            }
            if (op.type() == TokenType.IDENT && "neq".equals(op.text())) {
                next();
                return new StringPredicate(left, StringOp.EQ, true, parseValue());
            }
            if (op.type() == TokenType.IDENT) {
                StringOp stringOp = parseStringOpWord(op, false);
                next();
                return new StringPredicate(left, stringOp, false, parseValue());
            }
            throw error("expected a matcher", op.position());
        }

        private Node parseInPredicate(Value left, int leftPos, boolean negated) {
            if (!(left instanceof StringLiteral key)) {
                throw error("membership key must be a string literal", leftPos);
            }
            boolean parenthesized = peek().type() == TokenType.LPAREN;
            if (parenthesized) {
                next();
            }
            Token target = peek();
            MapVariable variable = target.type() == TokenType.IDENT ? MapVariable.fromName(target.text()) : null;
            if (variable == null) {
                throw error("expected a map variable", target.position());
            }
            next();
            if (parenthesized) {
                expect(TokenType.RPAREN, "')'");
            }
            requireValidMapKey(variable, key, leftPos);
            return new InPredicate(key, variable, negated);
        }

        private static StringOp parseStringOpWord(Token token, boolean afterNot) {
            if (token.type() != TokenType.IDENT) {
                throw error("expected a matcher after 'not'", token.position());
            }
            return switch (token.text()) {
                case "eq", "equal", "equals" -> StringOp.EQ;
                case "sw" -> StringOp.SW;
                case "ew" -> StringOp.EW;
                default -> throw error(afterNot ? "expected 'eq', 'equal', 'equals', 'sw', 'ew' or 'in' after 'not'"
                        : "unknown matcher '" + token.text() + "'", token.position());
            };
        }

        private Value parseValue() {
            Token token = peek();
            if (token.type() == TokenType.STRING || token.type() == TokenType.LPAREN) {
                return parseStringLiteral();
            }
            if (token.type() == TokenType.IDENT) {
                if ("http.request.url.path".equals(token.text())) {
                    next();
                    return PathValue.INSTANCE;
                }
                MapVariable variable = MapVariable.fromName(token.text());
                if (variable != null) {
                    next();
                    expect(TokenType.LBRACKET, "'['");
                    int keyPos = peek().position();
                    StringLiteral key = parseStringLiteral();
                    requireValidMapKey(variable, key, keyPos);
                    expect(TokenType.RBRACKET, "']'");
                    return new MapLookup(variable, key);
                }
                throw error("unknown variable '" + token.text() + "'", token.position());
            }
            throw error("expected a value", token.position());
        }

        private StringLiteral parseStringLiteral() {
            Token token = peek();
            if (token.type() == TokenType.STRING) {
                next();
                return new StringLiteral(token.text(), false);
            }
            if (token.type() == TokenType.LPAREN) {
                next();
                Token flag = peek();
                if (flag.type() != TokenType.IDENT || !"i".equals(flag.text())) {
                    throw error("expected 'i' for case-insensitive string", flag.position());
                }
                next();
                Token text = peek();
                if (text.type() != TokenType.STRING) {
                    throw error("expected a string literal after 'i'", text.position());
                }
                next();
                expect(TokenType.RPAREN, "')'");
                return new StringLiteral(text.text(), true);
            }
            throw error("expected a string literal", token.position());
        }

        private static void requireValidMapKey(MapVariable variable, StringLiteral key, int position) {
            if (variable == MapVariable.HEADERS && !key.caseInsensitive()) {
                throw error("keys of " + variable.name + " must be case-insensitive (i '...')", position);
            }
        }
    }
}
