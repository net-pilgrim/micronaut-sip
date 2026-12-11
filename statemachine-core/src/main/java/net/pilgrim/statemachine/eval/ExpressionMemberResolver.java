package net.pilgrim.statemachine.eval;

import net.pilgrim.statemachine.model.Event;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import java.lang.reflect.Array;
import java.lang.reflect.Method;
import java.util.*;
import java.util.regex.Pattern;

import static net.pilgrim.statemachine.eval.ExpressionOperations.*;

/**
 * Resolves scoped variables, array/map indexing, built-in global functions,
 * DOM/String/List methods, and object properties for {@link ExpressionEvaluator}.
 */
final class ExpressionMemberResolver {

    private static final Set<String> BLOCKED_REFLECTION_PROPS = Set.of(
            "class", "classLoader", "protectionDomain", "module", "declaringClass", "enclosingClass"
    );

    private final ExpressionEvaluator.PropertyResolver customResolver;
    private final Map<String, Object>[] scopes;

    ExpressionMemberResolver(ExpressionEvaluator.PropertyResolver customResolver, Map<String, Object>[] scopes) {
        this.customResolver = customResolver;
        this.scopes = scopes;
    }

    Object resolveVariable(String path) {
        if (scopes == null) return null;

        for (Map<String, Object> scope : scopes) {
            if (scope != null && scope.containsKey(path)) {
                return scope.get(path);
            }
        }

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
                if (nextPartIndex != -1) break;
            }
            if (current == null || nextPartIndex == -1) return null;

            for (int i = nextPartIndex; i < parts.length; i++) {
                current = resolveProperty(current, parts[i]);
                if (current == null) return null;
            }
            return current;
        }
        return null;
    }

    Object resolveIndex(Object target, Object index) {
        if (target == null || index == null) return null;
        if (target instanceof Map<?, ?> map) {
            if (map.containsKey(index)) return map.get(index);
            String keyStr = String.valueOf(index);
            if (map.containsKey(keyStr)) return map.get(keyStr);
            if (index instanceof Number n && n.intValue() == 0 && map.containsKey("0")) return map.get("0");
            return null;
        }
        int idx = (int) toLong(index);
        if (idx < 0) return null;
        if (target instanceof List<?> list) return idx < list.size() ? list.get(idx) : null;
        if (target instanceof NodeList nodeList) return idx < nodeList.getLength() ? nodeList.item(idx) : null;
        if (target.getClass().isArray()) return idx < Array.getLength(target) ? Array.get(target, idx) : null;
        if (target instanceof String s) return idx < s.length() ? String.valueOf(s.charAt(idx)) : null;
        return null;
    }

    Object invokeGlobalFunction(String name, List<Object> args) {
        if (args.isEmpty()) return null;
        return switch (name) {
            case "parseInt" -> (int) toLong(args.get(0));
            case "parseFloat", "Number" -> toDouble(args.get(0));
            case "String" -> stringify(args.get(0));
            case "Boolean" -> isTruthy(args.get(0));
            default -> null;
        };
    }

    Object invokeMethod(Object target, String methodName, List<Object> args) {
        if (target == null) return null;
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
        if (target instanceof NodeList nl && "item".equals(methodName) && !args.isEmpty()) {
            int idx = (int) toLong(args.get(0));
            return (idx >= 0 && idx < nl.getLength()) ? nl.item(idx) : null;
        }
        if (target instanceof List<?> list) {
            return invokeListMethod(list, methodName, args);
        }
        if (target instanceof String s) {
            return invokeStringMethod(s, methodName, args);
        }
        return null;
    }

    Object resolveProperty(Object obj, String propName) {
        if (obj == null || propName == null || propName.isEmpty()) return null;
        if (customResolver != null) {
            Object resolved = customResolver.resolve(obj, propName);
            if (resolved != null) return resolved;
        }
        if (obj instanceof Event event) {
            return event.getProperty(propName);
        }
        if (obj instanceof Map<?, ?> map) {
            if (map.containsKey(propName)) return map.get(propName);
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (String.valueOf(entry.getKey()).equalsIgnoreCase(propName)) return entry.getValue();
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
            Object domProp = resolveDomNodeProperty(node, propName);
            if (domProp != null) return domProp;
        }
        return resolveBeanGetterSafe(obj, propName);
    }

    private static Object invokeListMethod(List<?> list, String methodName, List<Object> args) {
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
        return null;
    }

    private static Object invokeStringMethod(String s, String methodName, List<Object> args) {
        return switch (methodName) {
            case "toLowerCase" -> s.toLowerCase();
            case "toUpperCase" -> s.toUpperCase();
            case "trim" -> s.trim();
            case "contains", "includes" -> !args.isEmpty() && s.contains(stringify(args.get(0)));
            case "startsWith" -> !args.isEmpty() && s.startsWith(stringify(args.get(0)));
            case "endsWith" -> !args.isEmpty() && s.endsWith(stringify(args.get(0)));
            case "split" -> args.isEmpty() ? List.of(s) : new ArrayList<>(List.of(s.split(Pattern.quote(stringify(args.get(0))))));
            case "substring" -> {
                if (args.isEmpty()) yield s;
                int startIdx = Math.max(0, Math.min(s.length(), (int) toLong(args.get(0))));
                int endIdx = args.size() > 1 ? Math.max(startIdx, Math.min(s.length(), (int) toLong(args.get(1)))) : s.length();
                yield s.substring(startIdx, endIdx);
            }
            default -> null;
        };
    }

    private static Object resolveDomNodeProperty(Node node, String propName) {
        return switch (propName) {
            case "tagName", "nodeName" -> node.getNodeName();
            case "localName" -> node.getLocalName();
            case "textContent" -> node.getTextContent();
            case "data", "nodeValue" -> node.getNodeValue();
            case "firstChild" -> node.getFirstChild();
            case "lastChild" -> node.getLastChild();
            case "childNodes" -> nodeListToList(node.getChildNodes());
            case "parentNode" -> node.getParentNode();
            case "attributes" -> {
                NamedNodeMap attrs = node.getAttributes();
                if (attrs == null) yield Map.of();
                Map<String, String> attrMap = new LinkedHashMap<>();
                for (int i = 0; i < attrs.getLength(); i++) {
                    Node a = attrs.item(i);
                    attrMap.put(a.getNodeName(), a.getNodeValue());
                }
                yield attrMap;
            }
            default -> (node instanceof Element el && el.hasAttribute(propName)) ? el.getAttribute(propName) : null;
        };
    }

    private static Object resolveBeanGetterSafe(Object obj, String propName) {
        if (BLOCKED_REFLECTION_PROPS.contains(propName) || obj instanceof Class<?> || obj instanceof ClassLoader) {
            return null;
        }
        String cap = Character.toUpperCase(propName.charAt(0)) + propName.substring(1);
        for (String prefix : new String[]{"get", "is"}) {
            try {
                Method method = obj.getClass().getMethod(prefix + cap);
                if (method.getDeclaringClass() == Object.class) {
                    return null;
                }
                return method.invoke(obj);
            } catch (Exception ignored) {
                // try next prefix
            }
        }
        return null;
    }

    private static List<Node> nodeListToList(NodeList nodeList) {
        List<Node> result = new ArrayList<>();
        if (nodeList != null) {
            for (int i = 0; i < nodeList.getLength(); i++) {
                result.add(nodeList.item(i));
            }
        }
        return result;
    }
}
