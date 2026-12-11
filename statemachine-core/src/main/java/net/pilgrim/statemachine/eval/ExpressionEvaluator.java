package net.pilgrim.statemachine.eval;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static net.pilgrim.statemachine.eval.ExpressionOperations.*;

/**
 * Lightweight, zero-dependency recursive-descent expression evaluator for conditions
 * ({@code cond="..."}) and expressions ({@code expr="..."}).
 * <p>
 * Delegates type coercion/arithmetic to {@link ExpressionOperations} and variable/member/DOM
 * resolution to {@link ExpressionMemberResolver}.
 */
public class ExpressionEvaluator {

    private static final int MAX_RECURSION_DEPTH = 128;

    @FunctionalInterface
    public interface PropertyResolver {
        Object resolve(Object target, String propName);
    }

    @SafeVarargs
    public static boolean evaluateCondition(String cond, Map<String, Object>... scopes) {
        return evaluateCondition(cond, null, scopes);
    }

    @SafeVarargs
    public static boolean evaluateCondition(String cond, PropertyResolver customResolver, Map<String, Object>... scopes) {
        if (cond == null || cond.isBlank()) {
            return true;
        }
        return isTruthy(evaluate(cond, customResolver, scopes));
    }

    @SafeVarargs
    public static Object evaluate(String expr, Map<String, Object>... scopes) {
        return evaluate(expr, null, scopes);
    }

    @SafeVarargs
    public static Object evaluate(String expr, PropertyResolver customResolver, Map<String, Object>... scopes) {
        if (expr == null || expr.isBlank()) {
            return null;
        }
        ExpressionMemberResolver resolver = new ExpressionMemberResolver(customResolver, scopes);
        return new Parser(expr.trim(), resolver).parseExpression();
    }

    public static boolean isTruthy(Object val) {
        return ExpressionOperations.isTruthy(val);
    }

    private static final class Parser {
        private final String input;
        private final ExpressionMemberResolver resolver;
        private int pos = 0;
        private int depth = 0;

        Parser(String input, ExpressionMemberResolver resolver) {
            this.input = input;
            this.resolver = resolver;
        }

        Object parseExpression() {
            Object result = parseTernary();
            skipWhitespace();
            return result;
        }

        private Object parseTernary() {
            if (++depth > MAX_RECURSION_DEPTH) {
                throw new IllegalArgumentException("Expression exceeds maximum nesting depth of " + MAX_RECURSION_DEPTH);
            }
            try {
                Object cond = parseLogicalOr();
                skipWhitespace();
                if (match('?')) {
                    Object trueVal = parseTernary();
                    skipWhitespace();
                    if (match(':')) {
                        Object falseVal = parseTernary();
                        return isTruthy(cond) ? trueVal : falseVal;
                    }
                    return isTruthy(cond) ? trueVal : null;
                }
                return cond;
            } finally {
                depth--;
            }
        }

        private Object parseLogicalOr() {
            Object left = parseLogicalAnd();
            while (true) {
                skipWhitespace();
                if (match("||")) {
                    Object right = parseLogicalAnd();
                    left = isTruthy(left) || isTruthy(right);
                } else {
                    break;
                }
            }
            return left;
        }

        private Object parseLogicalAnd() {
            Object left = parseEquality();
            while (true) {
                skipWhitespace();
                if (match("&&")) {
                    Object right = parseEquality();
                    left = isTruthy(left) && isTruthy(right);
                } else {
                    break;
                }
            }
            return left;
        }

        private Object parseEquality() {
            Object left = parseRelational();
            while (true) {
                skipWhitespace();
                if (match("===") || match("==")) {
                    Object right = parseRelational();
                    left = looseEquals(left, right);
                } else if (match("!==") || match("!=")) {
                    Object right = parseRelational();
                    left = !looseEquals(left, right);
                } else {
                    break;
                }
            }
            return left;
        }

        private Object parseRelational() {
            Object left = parseAdditive();
            while (true) {
                skipWhitespace();
                if (match("<=")) {
                    left = compare(left, parseAdditive()) <= 0;
                } else if (match(">=")) {
                    left = compare(left, parseAdditive()) >= 0;
                } else if (match('<')) {
                    left = compare(left, parseAdditive()) < 0;
                } else if (match('>')) {
                    left = compare(left, parseAdditive()) > 0;
                } else {
                    break;
                }
            }
            return left;
        }

        private Object parseAdditive() {
            Object left = parseMultiplicative();
            while (true) {
                skipWhitespace();
                if (match('+')) {
                    left = add(left, parseMultiplicative());
                } else if (match('-')) {
                    left = subtract(left, parseMultiplicative());
                } else {
                    break;
                }
            }
            return left;
        }

        private Object parseMultiplicative() {
            Object left = parseUnary();
            while (true) {
                skipWhitespace();
                if (match('*')) {
                    left = toDouble(left) * toDouble(parseUnary());
                } else if (match('/')) {
                    double divisor = toDouble(parseUnary());
                    left = divisor == 0 ? Double.POSITIVE_INFINITY : toDouble(left) / divisor;
                } else if (match('%')) {
                    left = toDouble(left) % toDouble(parseUnary());
                } else {
                    break;
                }
            }
            return left;
        }

        private Object parseUnary() {
            skipWhitespace();
            if (match('!')) return !isTruthy(parseUnary());
            if (match('-')) return -toDouble(parseUnary());
            if (match('+')) return toDouble(parseUnary());
            return parsePostfix(parsePrimary());
        }

        private Object parsePostfix(Object current) {
            while (true) {
                skipWhitespace();
                if (pos >= input.length()) break;
                char c = input.charAt(pos);
                if (c == '[') {
                    pos++;
                    Object index = parseTernary();
                    skipWhitespace();
                    match(']');
                    current = resolver.resolveIndex(current, index);
                } else if (c == '.') {
                    pos++;
                    skipWhitespace();
                    String prop = readSimpleIdentifier();
                    if (prop.isEmpty()) break;
                    skipWhitespace();
                    if (pos < input.length() && input.charAt(pos) == '(') {
                        current = resolver.invokeMethod(current, prop, parseArgumentList());
                    } else {
                        current = resolver.resolveProperty(current, prop);
                    }
                } else {
                    break;
                }
            }
            return current;
        }

        private Object parsePrimary() {
            skipWhitespace();
            if (pos >= input.length()) return null;
            char c = input.charAt(pos);

            if (c == '(') {
                pos++;
                Object result = parseTernary();
                skipWhitespace();
                match(')');
                return result;
            }
            if (c == '[') return parseArrayLiteral();
            if (c == '\'' || c == '"') return parseStringLiteral(c);
            if (Character.isDigit(c) || (c == '.' && pos + 1 < input.length() && Character.isDigit(input.charAt(pos + 1)))) {
                return parseNumberLiteral();
            }
            if (Character.isJavaIdentifierStart(c)) return parseIdentifier();

            pos++;
            return null;
        }

        private List<Object> parseArrayLiteral() {
            pos++;
            List<Object> list = new ArrayList<>();
            skipWhitespace();
            if (match(']')) return list;
            while (pos < input.length()) {
                list.add(parseTernary());
                skipWhitespace();
                if (match(',')) {
                    skipWhitespace();
                    if (pos < input.length() && input.charAt(pos) == ']') {
                        pos++;
                        break;
                    }
                } else {
                    match(']');
                    break;
                }
            }
            return list;
        }

        private List<Object> parseArgumentList() {
            pos++;
            List<Object> args = new ArrayList<>();
            skipWhitespace();
            if (match(')')) return args;
            while (pos < input.length()) {
                args.add(parseTernary());
                skipWhitespace();
                if (match(',')) {
                    skipWhitespace();
                } else {
                    match(')');
                    break;
                }
            }
            return args;
        }

        private String readSimpleIdentifier() {
            int start = pos;
            while (pos < input.length() && Character.isJavaIdentifierPart(input.charAt(pos))) pos++;
            return input.substring(start, pos);
        }

        private String parseStringLiteral(char quote) {
            pos++;
            StringBuilder sb = new StringBuilder();
            while (pos < input.length()) {
                char ch = input.charAt(pos++);
                if (ch == '\\' && pos < input.length()) {
                    char escaped = input.charAt(pos++);
                    if (escaped == 'n') sb.append('\n');
                    else if (escaped == 't') sb.append('\t');
                    else sb.append(escaped);
                } else if (ch == quote) {
                    break;
                } else {
                    sb.append(ch);
                }
            }
            return sb.toString();
        }

        private Object parseNumberLiteral() {
            int start = pos;
            boolean hasDot = false;
            while (pos < input.length()) {
                char ch = input.charAt(pos);
                if (Character.isDigit(ch)) pos++;
                else if (ch == '.' && !hasDot) { hasDot = true; pos++; }
                else break;
            }
            String numStr = input.substring(start, pos);
            try {
                if (hasDot) {
                    return Double.parseDouble(numStr);
                }
                return Integer.parseInt(numStr);
            } catch (NumberFormatException e) {
                try {
                    return Long.parseLong(numStr);
                } catch (NumberFormatException e2) {
                    return 0.0;
                }
            }
        }

        private Object parseIdentifier() {
            int start = pos;
            while (pos < input.length()) {
                char ch = input.charAt(pos);
                if (Character.isJavaIdentifierPart(ch) || ch == '.') pos++;
                else break;
            }
            String ident = input.substring(start, pos);

            if ("new".equals(ident)) {
                skipWhitespace();
                String ctor = readSimpleIdentifier();
                skipWhitespace();
                if ("Array".equals(ctor) && pos < input.length() && input.charAt(pos) == '(') {
                    return parseArgumentList();
                }
                return null;
            }
            if ("true".equalsIgnoreCase(ident)) return true;
            if ("false".equalsIgnoreCase(ident)) return false;
            if ("null".equalsIgnoreCase(ident) || "undefined".equalsIgnoreCase(ident)) return null;

            skipWhitespace();
            if (pos < input.length() && input.charAt(pos) == '(') {
                List<Object> args = parseArgumentList();
                int lastDot = ident.lastIndexOf('.');
                if (lastDot > 0) {
                    Object target = resolver.resolveVariable(ident.substring(0, lastDot));
                    return resolver.invokeMethod(target, ident.substring(lastDot + 1), args);
                }
                return resolver.invokeGlobalFunction(ident, args);
            }
            return resolver.resolveVariable(ident);
        }

        private void skipWhitespace() {
            while (pos < input.length() && Character.isWhitespace(input.charAt(pos))) pos++;
        }

        private boolean match(char c) {
            skipWhitespace();
            if (pos < input.length() && input.charAt(pos) == c) {
                pos++;
                return true;
            }
            return false;
        }

        private boolean match(String s) {
            skipWhitespace();
            if (input.startsWith(s, pos)) {
                pos += s.length();
                return true;
            }
            return false;
        }
    }
}
