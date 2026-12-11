package net.pilgrim.statemachine.eval;

import net.pilgrim.statemachine.model.Event;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import java.lang.reflect.Array;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Lightweight, zero-dependency expression evaluator for conditions ({@code cond="..."})
 * and expressions ({@code expr="..."}).
 *
 * Supports arithmetic, string concatenation, comparisons (==, !=, &lt;, &lt;=, &gt;, &gt;=),
 * logical operators (&amp;&amp;, ||, !), ternary (?:), literals, and dotted variable lookups
 * such as {@code event$.values.orderId} or {@code event$.status}.
 */
public class ExpressionEvaluator {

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
        Object result = evaluate(cond, customResolver, scopes);
        return isTruthy(result);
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
        Parser parser = new Parser(expr.trim(), customResolver, scopes);
        return parser.parseExpression();
    }

    public static boolean isTruthy(Object val) {
        if (val == null) return false;
        if (val instanceof Boolean b) return b;
        if (val instanceof Number n) return n.doubleValue() != 0.0 && !Double.isNaN(n.doubleValue());
        if (val instanceof String s) return !s.isEmpty() && !"false".equalsIgnoreCase(s) && !"0".equals(s);
        return true;
    }

    private static class Parser {
        private final String input;
        private final PropertyResolver customResolver;
        private final Map<String, Object>[] scopes;
        private int pos = 0;

        Parser(String input, PropertyResolver customResolver, Map<String, Object>[] scopes) {
            this.input = input;
            this.customResolver = customResolver;
            this.scopes = scopes;
        }

        Object parseExpression() {
            Object result = parseTernary();
            skipWhitespace();
            return result;
        }

        private Object parseTernary() {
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
                    Object right = parseAdditive();
                    left = compare(left, right) <= 0;
                } else if (match(">=")) {
                    Object right = parseAdditive();
                    left = compare(left, right) >= 0;
                } else if (match('<')) {
                    Object right = parseAdditive();
                    left = compare(left, right) < 0;
                } else if (match('>')) {
                    Object right = parseAdditive();
                    left = compare(left, right) > 0;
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
                    Object right = parseMultiplicative();
                    left = add(left, right);
                } else if (match('-')) {
                    Object right = parseMultiplicative();
                    left = subtract(left, right);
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
                    Object right = parseUnary();
                    left = toDouble(left) * toDouble(right);
                } else if (match('/')) {
                    Object right = parseUnary();
                    double divisor = toDouble(right);
                    left = divisor == 0 ? Double.POSITIVE_INFINITY : toDouble(left) / divisor;
                } else if (match('%')) {
                    Object right = parseUnary();
                    left = toDouble(left) % toDouble(right);
                } else {
                    break;
                }
            }
            return left;
        }

        private Object parseUnary() {
            skipWhitespace();
            if (match('!')) {
                return !isTruthy(parseUnary());
            }
            if (match('-')) {
                return -toDouble(parseUnary());
            }
            if (match('+')) {
                return toDouble(parseUnary());
            }
            return parsePostfix(parsePrimary());
        }

        private Object parsePostfix(Object current) {
            while (true) {
                skipWhitespace();
                if (pos >= input.length()) {
                    break;
                }
                char c = input.charAt(pos);
                if (c == '[') {
                    pos++;
                    Object index = parseTernary();
                    skipWhitespace();
                    match(']');
                    current = resolveIndex(current, index);
                } else if (c == '.') {
                    pos++;
                    skipWhitespace();
                    String prop = readSimpleIdentifier();
                    if (prop.isEmpty()) {
                        break;
                    }
                    skipWhitespace();
                    if (pos < input.length() && input.charAt(pos) == '(') {
                        List<Object> args = parseArgumentList();
                        current = invokeMethod(current, prop, args);
                    } else {
                        current = resolveProperty(current, prop);
                    }
                } else {
                    break;
                }
            }
            return current;
        }

        private Object parsePrimary() {
            skipWhitespace();
            if (pos >= input.length()) {
                return null;
            }

            char c = input.charAt(pos);

            // Parentheses
            if (c == '(') {
                pos++;
                Object result = parseTernary();
                skipWhitespace();
                match(')');
                return result;
            }

            // Array literals: [expr1, expr2, ...]
            if (c == '[') {
                return parseArrayLiteral();
            }

            // String literals: '...' or "..."
            if (c == '\'' || c == '"') {
                return parseStringLiteral(c);
            }

            // Number literals
            if (Character.isDigit(c) || (c == '.' && pos + 1 < input.length() && Character.isDigit(input.charAt(pos + 1)))) {
                return parseNumberLiteral();
            }

            // Identifiers / keywords: true, false, null, undefined, new Array(...), or variable names
            if (Character.isJavaIdentifierStart(c)) {
                return parseIdentifier();
            }

            pos++;
            return null;
        }

        private List<Object> parseArrayLiteral() {
            pos++; // consume '['
            List<Object> list = new ArrayList<>();
            skipWhitespace();
            if (match(']')) {
                return list;
            }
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
            pos++; // consume '('
            List<Object> args = new ArrayList<>();
            skipWhitespace();
            if (match(')')) {
                return args;
            }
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
            while (pos < input.length() && Character.isJavaIdentifierPart(input.charAt(pos))) {
                pos++;
            }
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
                if (Character.isDigit(ch)) {
                    pos++;
                } else if (ch == '.' && !hasDot) {
                    hasDot = true;
                    pos++;
                } else {
                    break;
                }
            }
            String numStr = input.substring(start, pos);
            try {
                if (hasDot) {
                    return Double.parseDouble(numStr);
                } else {
                    return Integer.parseInt(numStr);
                }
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
                if (Character.isJavaIdentifierPart(ch) || ch == '.') {
                    pos++;
                } else {
                    break;
                }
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
                    String targetPath = ident.substring(0, lastDot);
                    String methodName = ident.substring(lastDot + 1);
                    Object target = resolveVariable(targetPath);
                    return invokeMethod(target, methodName, args);
                }
                return invokeGlobalFunction(ident, args);
            }

            return resolveVariable(ident);
        }

        private Object resolveVariable(String path) {
            if (scopes == null) return null;

            // Direct match first
            for (Map<String, Object> scope : scopes) {
                if (scope != null && scope.containsKey(path)) {
                    return scope.get(path);
                }
            }

            // Dotted resolution with longest prefix lookup (supports keys like "application.lastresult$")
            if (path.contains(".")) {
                String[] parts = path.split("\\.");
                Object current = null;
                int nextPartIndex = -1;

                for (int prefixLen = parts.length - 1; prefixLen >= 1; prefixLen--) {
                    StringBuilder prefix = new StringBuilder(parts[0]);
                    for (int j = 1; j < prefixLen; j++) {
                        prefix.append('.').append(parts[j]);
                    }
                    String candidateKey = prefix.toString();
                    for (Map<String, Object> scope : scopes) {
                        if (scope != null && scope.containsKey(candidateKey)) {
                            current = scope.get(candidateKey);
                            nextPartIndex = prefixLen;
                            break;
                        }
                    }
                    if (nextPartIndex != -1) {
                        break;
                    }
                }
                if (current == null || nextPartIndex == -1) return null;

                for (int i = nextPartIndex; i < parts.length; i++) {
                    current = resolveProperty(current, parts[i]);
                    if (current == null) {
                        return null;
                    }
                }
                return current;
            }

            return null;
        }

        private Object resolveIndex(Object target, Object index) {
            if (target == null || index == null) {
                return null;
            }
            if (target instanceof Map<?, ?> map) {
                if (map.containsKey(index)) {
                    return map.get(index);
                }
                String keyStr = String.valueOf(index);
                if (map.containsKey(keyStr)) {
                    return map.get(keyStr);
                }
                if (index instanceof Number n && n.intValue() == 0 && map.containsKey("0")) {
                    return map.get("0");
                }
                return null;
            }
            int idx = (int) toLong(index);
            if (idx < 0) {
                return null;
            }
            if (target instanceof List<?> list) {
                return idx < list.size() ? list.get(idx) : null;
            }
            if (target instanceof NodeList nodeList) {
                return idx < nodeList.getLength() ? nodeList.item(idx) : null;
            }
            if (target.getClass().isArray()) {
                return idx < Array.getLength(target) ? Array.get(target, idx) : null;
            }
            if (target instanceof String s) {
                return idx < s.length() ? String.valueOf(s.charAt(idx)) : null;
            }
            return null;
        }

        private Object invokeGlobalFunction(String name, List<Object> args) {
            if ("parseInt".equals(name) && !args.isEmpty()) {
                return (int) toLong(args.get(0));
            }
            if ("parseFloat".equals(name) && !args.isEmpty()) {
                return toDouble(args.get(0));
            }
            if ("String".equals(name) && !args.isEmpty()) {
                return stringify(args.get(0));
            }
            if ("Number".equals(name) && !args.isEmpty()) {
                return toDouble(args.get(0));
            }
            if ("Boolean".equals(name) && !args.isEmpty()) {
                return isTruthy(args.get(0));
            }
            return null;
        }

        private Object invokeMethod(Object target, String methodName, List<Object> args) {
            if (target == null) {
                return null;
            }
            if (target instanceof Document doc) {
                if ("getElementsByTagName".equals(methodName) && !args.isEmpty()) {
                    return nodeListToList(doc.getElementsByTagName(stringify(args.get(0))));
                }
                if ("getElementById".equals(methodName) && !args.isEmpty()) {
                    return doc.getElementById(stringify(args.get(0)));
                }
            }
            if (target instanceof Element el) {
                if ("getElementsByTagName".equals(methodName) && !args.isEmpty()) {
                    return nodeListToList(el.getElementsByTagName(stringify(args.get(0))));
                }
                if ("getAttribute".equals(methodName) && !args.isEmpty()) {
                    return el.getAttribute(stringify(args.get(0)));
                }
                if ("hasAttribute".equals(methodName) && !args.isEmpty()) {
                    return el.hasAttribute(stringify(args.get(0)));
                }
            }
            if (target instanceof NodeList nl) {
                if ("item".equals(methodName) && !args.isEmpty()) {
                    int idx = (int) toLong(args.get(0));
                    return (idx >= 0 && idx < nl.getLength()) ? nl.item(idx) : null;
                }
            }
            if (target instanceof List<?> list) {
                if ("item".equals(methodName) && !args.isEmpty()) {
                    int idx = (int) toLong(args.get(0));
                    return (idx >= 0 && idx < list.size()) ? list.get(idx) : null;
                }
                if ("join".equals(methodName)) {
                    String sep = args.isEmpty() ? "," : stringify(args.get(0));
                    StringBuilder sb = new StringBuilder();
                    for (int i = 0; i < list.size(); i++) {
                        if (i > 0) sb.append(sep);
                        sb.append(stringify(list.get(i)));
                    }
                    return sb.toString();
                }
                if ("includes".equals(methodName) || "contains".equals(methodName)) {
                    return !args.isEmpty() && list.contains(args.get(0));
                }
            }
            if (target instanceof String s) {
                return switch (methodName) {
                    case "toLowerCase" -> s.toLowerCase();
                    case "toUpperCase" -> s.toUpperCase();
                    case "trim" -> s.trim();
                    case "contains", "includes" -> !args.isEmpty() && s.contains(stringify(args.get(0)));
                    case "startsWith" -> !args.isEmpty() && s.startsWith(stringify(args.get(0)));
                    case "endsWith" -> !args.isEmpty() && s.endsWith(stringify(args.get(0)));
                    case "split" -> args.isEmpty() ? List.of(s) : new ArrayList<>(List.of(s.split(java.util.regex.Pattern.quote(stringify(args.get(0))))));
                    case "substring" -> {
                        if (args.isEmpty()) yield s;
                        int startIdx = Math.max(0, Math.min(s.length(), (int) toLong(args.get(0))));
                        int endIdx = args.size() > 1 ? Math.max(startIdx, Math.min(s.length(), (int) toLong(args.get(1)))) : s.length();
                        yield s.substring(startIdx, endIdx);
                    }
                    default -> null;
                };
            }
            return null;
        }

        private List<Node> nodeListToList(NodeList nodeList) {
            List<Node> result = new ArrayList<>();
            if (nodeList != null) {
                for (int i = 0; i < nodeList.getLength(); i++) {
                    result.add(nodeList.item(i));
                }
            }
            return result;
        }

        private Object resolveProperty(Object obj, String propName) {
            if (obj == null) return null;
            if (customResolver != null) {
                Object resolved = customResolver.resolve(obj, propName);
                if (resolved != null) return resolved;
            }
            if (obj instanceof Event event) {
                return event.getProperty(propName);
            }
            if (obj instanceof Map<?, ?> map) {
                if (map.containsKey(propName)) {
                    return map.get(propName);
                }
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    if (String.valueOf(entry.getKey()).equalsIgnoreCase(propName)) {
                        return entry.getValue();
                    }
                }
                return null;
            }
            if ("length".equals(propName)) {
                if (obj instanceof Collection<?> c) return c.size();
                if (obj instanceof String s) return s.length();
                if (obj instanceof NodeList nl) return nl.getLength();
                if (obj.getClass().isArray()) return Array.getLength(obj);
            }
            if (obj instanceof Document doc && "documentElement".equals(propName)) {
                return doc.getDocumentElement();
            }
            if (obj instanceof Node node) {
                switch (propName) {
                    case "tagName", "nodeName" -> { return node.getNodeName(); }
                    case "localName" -> { return node.getLocalName(); }
                    case "textContent" -> { return node.getTextContent(); }
                    case "data", "nodeValue" -> { return node.getNodeValue(); }
                    case "firstChild" -> { return node.getFirstChild(); }
                    case "lastChild" -> { return node.getLastChild(); }
                    case "childNodes" -> { return nodeListToList(node.getChildNodes()); }
                    case "parentNode" -> { return node.getParentNode(); }
                    case "attributes" -> {
                        NamedNodeMap attrs = node.getAttributes();
                        if (attrs == null) return Map.of();
                        java.util.LinkedHashMap<String, String> attrMap = new java.util.LinkedHashMap<>();
                        for (int i = 0; i < attrs.getLength(); i++) {
                            Node a = attrs.item(i);
                            attrMap.put(a.getNodeName(), a.getNodeValue());
                        }
                        return attrMap;
                    }
                    default -> {
                        if (node instanceof Element el && el.hasAttribute(propName)) {
                            return el.getAttribute(propName);
                        }
                    }
                }
            }
            try {
                String getter = "get" + Character.toUpperCase(propName.charAt(0)) + propName.substring(1);
                Method method = obj.getClass().getMethod(getter);
                return method.invoke(obj);
            } catch (Exception ignored) {
                try {
                    String isGetter = "is" + Character.toUpperCase(propName.charAt(0)) + propName.substring(1);
                    Method method = obj.getClass().getMethod(isGetter);
                    return method.invoke(obj);
                } catch (Exception ignored2) {
                    return null;
                }
            }
        }

        private void skipWhitespace() {
            while (pos < input.length() && Character.isWhitespace(input.charAt(pos))) {
                pos++;
            }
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

        private Object add(Object left, Object right) {
            if (left instanceof String || right instanceof String) {
                return stringify(left) + stringify(right);
            }
            if (left instanceof Double || right instanceof Double) {
                return toDouble(left) + toDouble(right);
            }
            long sum = toLong(left) + toLong(right);
            if (sum >= Integer.MIN_VALUE && sum <= Integer.MAX_VALUE) {
                return (int) sum;
            }
            return sum;
        }

        private Object subtract(Object left, Object right) {
            if (left instanceof Double || right instanceof Double) {
                return toDouble(left) - toDouble(right);
            }
            long diff = toLong(left) - toLong(right);
            if (diff >= Integer.MIN_VALUE && diff <= Integer.MAX_VALUE) {
                return (int) diff;
            }
            return diff;
        }

        private boolean looseEquals(Object left, Object right) {
            if (left == right) return true;
            if (left == null || right == null) return false;
            if (left instanceof Number && right instanceof Number) {
                return Double.compare(toDouble(left), toDouble(right)) == 0;
            }
            if (left instanceof Boolean || right instanceof Boolean) {
                return isTruthy(left) == isTruthy(right);
            }
            return Objects.equals(stringify(left), stringify(right));
        }

        private int compare(Object left, Object right) {
            if (left instanceof Number && right instanceof Number) {
                return Double.compare(toDouble(left), toDouble(right));
            }
            return stringify(left).compareTo(stringify(right));
        }

        private double toDouble(Object val) {
            if (val == null) return 0.0;
            if (val instanceof Number n) return n.doubleValue();
            try {
                return Double.parseDouble(val.toString().trim());
            } catch (NumberFormatException e) {
                return 0.0;
            }
        }

        private long toLong(Object val) {
            if (val == null) return 0L;
            if (val instanceof Number n) return n.longValue();
            try {
                return Long.parseLong(val.toString().trim());
            } catch (NumberFormatException e) {
                return 0L;
            }
        }

        private String stringify(Object val) {
            return val == null ? "" : val.toString();
        }
    }
}
