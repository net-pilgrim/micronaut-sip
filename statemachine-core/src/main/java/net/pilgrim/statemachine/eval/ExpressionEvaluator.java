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

    public static final String ACTIVE_STATE_KEY = "__scxml_active_state__";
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
            Object result = parseTernary(true);
            skipWhitespace();
            if (pos < input.length()) {
                throw new IllegalArgumentException(
                        "Unexpected token at position " + pos + " in expression: " + input);
            }
            return result;
        }

        private Object parseTernary(boolean eval) {
            if (++depth > MAX_RECURSION_DEPTH) {
                throw new IllegalArgumentException("Expression exceeds maximum nesting depth of " + MAX_RECURSION_DEPTH);
            }
            try {
                Object cond = parseLogicalOr(eval);
                skipWhitespace();
                if (match('?')) {
                    boolean condTruthy = eval && isTruthy(cond);
                    Object trueVal = parseTernary(condTruthy);
                    skipWhitespace();
                    if (match(':')) {
                        boolean takeFalse = eval && !condTruthy;
                        Object falseVal = parseTernary(takeFalse);
                        if (!eval) return null;
                        return condTruthy ? trueVal : falseVal;
                    }
                    return condTruthy ? trueVal : null;
                }
                return eval ? cond : null;
            } finally {
                depth--;
            }
        }

        private Object parseLogicalOr(boolean eval) {
            Object left = parseLogicalAnd(eval);
            while (true) {
                skipWhitespace();
                if (match("||")) {
                    boolean evalRight = eval && !isTruthy(left);
                    Object right = parseLogicalAnd(evalRight);
                    if (evalRight) {
                        left = right;
                    }
                } else {
                    break;
                }
            }
            return eval ? left : null;
        }

        private Object parseLogicalAnd(boolean eval) {
            Object left = parseEquality(eval);
            while (true) {
                skipWhitespace();
                if (match("&&")) {
                    boolean evalRight = eval && isTruthy(left);
                    Object right = parseEquality(evalRight);
                    if (evalRight) {
                        left = right;
                    }
                } else {
                    break;
                }
            }
            return eval ? left : null;
        }

        private Object parseEquality(boolean eval) {
            Object left = parseRelational(eval);
            while (true) {
                skipWhitespace();
                if (match("===")) {
                    Object right = parseRelational(eval);
                    if (eval) left = strictEquals(left, right);
                } else if (match("==")) {
                    Object right = parseRelational(eval);
                    if (eval) left = looseEquals(left, right);
                } else if (match("!==")) {
                    Object right = parseRelational(eval);
                    if (eval) left = !strictEquals(left, right);
                } else if (match("!=")) {
                    Object right = parseRelational(eval);
                    if (eval) left = !looseEquals(left, right);
                } else {
                    break;
                }
            }
            return eval ? left : null;
        }

        private Object parseRelational(boolean eval) {
            Object left = parseAdditive(eval);
            while (true) {
                skipWhitespace();
                if (match("<=")) {
                    Object right = parseAdditive(eval);
                    if (eval) left = compare(left, right) <= 0;
                } else if (match(">=")) {
                    Object right = parseAdditive(eval);
                    if (eval) left = compare(left, right) >= 0;
                } else if (match('<')) {
                    Object right = parseAdditive(eval);
                    if (eval) left = compare(left, right) < 0;
                } else if (match('>')) {
                    Object right = parseAdditive(eval);
                    if (eval) left = compare(left, right) > 0;
                } else {
                    break;
                }
            }
            return eval ? left : null;
        }

        private Object parseAdditive(boolean eval) {
            Object left = parseMultiplicative(eval);
            while (true) {
                skipWhitespace();
                if (match('+')) {
                    Object right = parseMultiplicative(eval);
                    if (eval) left = add(left, right);
                } else if (match('-')) {
                    Object right = parseMultiplicative(eval);
                    if (eval) left = subtract(left, right);
                } else {
                    break;
                }
            }
            return eval ? left : null;
        }

        private Object parseMultiplicative(boolean eval) {
            Object left = parseUnary(eval);
            while (true) {
                skipWhitespace();
                if (match('*')) {
                    Object right = parseUnary(eval);
                    if (eval) left = toDouble(left) * toDouble(right);
                } else if (match('/')) {
                    Object right = parseUnary(eval);
                    if (eval) {
                        double divisor = toDouble(right);
                        left = divisor == 0 ? Double.POSITIVE_INFINITY : toDouble(left) / divisor;
                    }
                } else if (match('%')) {
                    Object right = parseUnary(eval);
                    if (eval) left = toDouble(left) % toDouble(right);
                } else {
                    break;
                }
            }
            return eval ? left : null;
        }

        private Object parseUnary(boolean eval) {
            if (++depth > MAX_RECURSION_DEPTH) {
                throw new IllegalArgumentException("Expression exceeds maximum nesting depth of " + MAX_RECURSION_DEPTH);
            }
            try {
                skipWhitespace();
                if (match('!')) {
                    Object val = parseUnary(eval);
                    return eval ? !isTruthy(val) : null;
                }
                if (match('-')) {
                    Object val = parseUnary(eval);
                    return eval ? -toDouble(val) : null;
                }
                if (match('+')) {
                    Object val = parseUnary(eval);
                    return eval ? toDouble(val) : null;
                }
                return parsePostfix(parsePrimary(eval), eval);
            } finally {
                depth--;
            }
        }

        private Object parsePostfix(Object current, boolean eval) {
            while (true) {
                skipWhitespace();
                if (pos >= input.length()) break;
                char c = input.charAt(pos);
                if (c == '[') {
                    pos++;
                    Object index = parseTernary(eval);
                    skipWhitespace();
                    if (!match(']')) {
                        throw new IllegalArgumentException("Expected ']' at position " + pos + " in expression: " + input);
                    }
                    if (eval) current = resolver.resolveIndex(current, index);
                } else if (c == '.') {
                    pos++;
                    skipWhitespace();
                    String prop = readSimpleIdentifier();
                    if (prop.isEmpty()) break;
                    skipWhitespace();
                    if (pos < input.length() && input.charAt(pos) == '(') {
                        List<Object> args = parseArgumentList(eval);
                        if (eval) current = resolver.invokeMethod(current, prop, args);
                    } else {
                        if (eval) current = resolver.resolveProperty(current, prop);
                    }
                } else {
                    break;
                }
            }
            return eval ? current : null;
        }

        private Object parsePrimary(boolean eval) {
            skipWhitespace();
            if (pos >= input.length()) {
                throw new IllegalArgumentException("Unexpected end of expression: " + input);
            }
            char c = input.charAt(pos);

            if (c == '(') {
                pos++;
                Object result = parseTernary(eval);
                skipWhitespace();
                if (!match(')')) {
                    throw new IllegalArgumentException("Expected ')' at position " + pos + " in expression: " + input);
                }
                return result;
            }
            if (c == '[') return parseArrayLiteral(eval);
            if (c == '\'' || c == '"') return parseStringLiteral(c);
            if (Character.isDigit(c) || (c == '.' && pos + 1 < input.length() && Character.isDigit(input.charAt(pos + 1)))) {
                return parseNumberLiteral();
            }
            if (Character.isJavaIdentifierStart(c)) return parseIdentifier(eval);

            throw new IllegalArgumentException("Unexpected token '" + c + "' at position " + pos + " in expression: " + input);
        }

        private List<Object> parseArrayLiteral(boolean eval) {
            pos++;
            List<Object> list = new ArrayList<>();
            skipWhitespace();
            if (match(']')) return list;
            while (pos < input.length()) {
                Object elem = parseTernary(eval);
                if (eval) list.add(elem);
                skipWhitespace();
                if (match(',')) {
                    skipWhitespace();
                    if (pos < input.length() && input.charAt(pos) == ']') {
                        pos++;
                        break;
                    }
                } else {
                    if (!match(']')) {
                        throw new IllegalArgumentException("Expected ']' at position " + pos + " in expression: " + input);
                    }
                    break;
                }
            }
            return list;
        }

        private List<Object> parseArgumentList(boolean eval) {
            pos++;
            List<Object> args = new ArrayList<>();
            skipWhitespace();
            if (match(')')) return args;
            while (pos < input.length()) {
                Object arg = parseTernary(eval);
                if (eval) args.add(arg);
                skipWhitespace();
                if (match(',')) {
                    skipWhitespace();
                } else {
                    if (!match(')')) {
                        throw new IllegalArgumentException("Expected ')' at position " + pos + " in expression: " + input);
                    }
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

        private Object parseIdentifier(boolean eval) {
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
                    return parseArgumentList(eval);
                }
                return null;
            }
            if ("true".equalsIgnoreCase(ident)) return eval ? true : null;
            if ("false".equalsIgnoreCase(ident)) return eval ? false : null;
            if ("null".equalsIgnoreCase(ident) || "undefined".equalsIgnoreCase(ident)) return null;

            skipWhitespace();
            if (pos < input.length() && input.charAt(pos) == '(') {
                List<Object> args = parseArgumentList(eval);
                if (!eval) return null;
                int lastDot = ident.lastIndexOf('.');
                if (lastDot > 0) {
                    Object target = resolver.resolveVariable(ident.substring(0, lastDot));
                    return resolver.invokeMethod(target, ident.substring(lastDot + 1), args);
                }
                return resolver.invokeGlobalFunction(ident, args);
            }
            return eval ? resolver.resolveVariable(ident) : null;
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
