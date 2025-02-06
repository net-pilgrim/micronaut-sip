package net.pilgrim.statemachine.eval;

import io.micronaut.core.beans.BeanIntrospection;
import io.micronaut.core.beans.BeanIntrospector;
import net.pilgrim.statemachine.model.Event;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import java.util.*;
import java.util.regex.Pattern;

import static net.pilgrim.statemachine.eval.ExpressionOperations.*;

/**
 * Resolves scoped variables, array/map indexing, built-in global functions,
 * DOM/String/List methods, and compile-time {@code @Introspected} bean properties
 * via Micronaut {@link BeanIntrospector} (zero runtime reflection).
 */
final class ExpressionMemberResolver {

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
        return switch (target) {
            case List<?> list -> idx < list.size() ? list.get(idx) : null;
            case NodeList nodeList -> idx < nodeList.getLength() ? nodeList.item(idx) : null;
            case String s -> idx < s.length() ? String.valueOf(s.charAt(idx)) : null;
            case Object[] arr -> idx < arr.length ? arr[idx] : null;
            case int[] arr -> idx < arr.length ? arr[idx] : null;
            case long[] arr -> idx < arr.length ? arr[idx] : null;
            case double[] arr -> idx < arr.length ? arr[idx] : null;
            case float[] arr -> idx < arr.length ? arr[idx] : null;
            case short[] arr -> idx < arr.length ? arr[idx] : null;
            case byte[] arr -> idx < arr.length ? arr[idx] : null;
            case boolean[] arr -> idx < arr.length ? arr[idx] : null;
            case char[] arr -> idx < arr.length ? arr[idx] : null;
            default -> null;
        };
    }

    Object invokeGlobalFunction(String name, List<Object> args) {
        if (args.isEmpty()) return null;
        return switch (name) {
            case "parseInt" -> (int) toLong(args.get(0));
            case "parseFloat", "Number" -> toDouble(args.get(0));
            case "String" -> stringify(args.get(0));
            case "Boolean" -> isTruthy(args.get(0));
            case "In" -> isInState(stringify(args.get(0)));
            default -> null;
        };
    }

    private boolean isInState(String stateId) {
        if (stateId == null || stateId.isEmpty() || scopes == null) {
            return false;
        }
        Object active = resolveVariable(ExpressionEvaluator.ACTIVE_STATE_KEY);
        if (active == null) {
            active = resolveVariable("current_state");
        }
        if (active instanceof String s) {
            return stateId.equals(s);
        }
        if (active instanceof Collection<?> states) {
            return states.contains(stateId);
        }
        return active != null && stateId.equals(active.toString());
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
            Integer len = resolveLength(obj);
            if (len != null) return len;
        }
        if (obj instanceof Document doc && "documentElement".equals(propName)) {
            return doc.getDocumentElement();
        }
        if (obj instanceof Node node) {
            Object domProp = resolveDomNodeProperty(node, propName);
            if (domProp != null) return domProp;
        }
        return resolveIntrospectedProperty(obj, propName);
    }

    @SuppressWarnings("unchecked")
    private static <T> Object resolveIntrospectedProperty(T obj, String propName) {
        Optional<BeanIntrospection<T>> introspectionOpt =
                BeanIntrospector.SHARED.findIntrospection((Class<T>) obj.getClass());
        if (introspectionOpt.isEmpty()) {
            return null;
        }
        return introspectionOpt.get()
                .getProperty(propName)
                .map(prop -> prop.get(obj))
                .orElse(null);
    }

    private static Integer resolveLength(Object obj) {
        return switch (obj) {
            case Collection<?> c -> c.size();
            case String s -> s.length();
            case NodeList nl -> nl.getLength();
            case Object[] arr -> arr.length;
            case int[] arr -> arr.length;
            case long[] arr -> arr.length;
            case double[] arr -> arr.length;
            case float[] arr -> arr.length;
            case short[] arr -> arr.length;
            case byte[] arr -> arr.length;
            case boolean[] arr -> arr.length;
            case char[] arr -> arr.length;
            default -> null;
        };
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
