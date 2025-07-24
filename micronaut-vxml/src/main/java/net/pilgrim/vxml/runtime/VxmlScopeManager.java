package net.pilgrim.vxml.runtime;

import net.pilgrim.statemachine.runtime.StateMachineSession;
import net.pilgrim.vxml.ast.VxmlDocument;
import net.pilgrim.vxml.ast.VxmlField;
import net.pilgrim.vxml.ast.VxmlForm;
import net.pilgrim.vxml.ast.VxmlFormItem;
import net.pilgrim.vxml.ast.VxmlProperty;
import net.pilgrim.vxml.ast.VxmlVar;
import net.pilgrim.vxml.eval.VxmlExpressionEvaluator;
import org.w3c.dom.NodeList;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Manages VoiceXML variable scopes (session, document, dialog), properties,
 * event counters, {@code application.lastresult$} shadow variables, and expression evaluation.
 */
final class VxmlScopeManager {

    private final Map<String, Object> sessionScope = new ConcurrentHashMap<>();
    private final Map<String, Object> documentScope = new ConcurrentHashMap<>();
    private final Map<String, Object> dialogScope = new ConcurrentHashMap<>();
    private final Map<String, String> documentProperties = new ConcurrentHashMap<>();
    private final Map<String, String> formProperties = new ConcurrentHashMap<>();
    private final Map<String, Object> exitVariables = new ConcurrentHashMap<>();
    private final Map<String, Integer> eventCounts = new ConcurrentHashMap<>();
    private final Set<String> executedBlocks = ConcurrentHashMap.newKeySet();
    private final LastResultMap lastResult = new LastResultMap();

    VxmlScopeManager() {
        this.sessionScope.put("application.lastresult$", this.lastResult);
    }

    Map<String, Object> sessionScope() {
        return sessionScope;
    }

    Map<String, Object> documentScope() {
        return documentScope;
    }

    Map<String, Object> dialogScope() {
        return dialogScope;
    }

    Map<String, Object> exitVariables() {
        return exitVariables;
    }

    Set<String> executedBlocks() {
        return executedBlocks;
    }

    LastResultMap lastResult() {
        return lastResult;
    }

    void initDocumentPropertiesAndVars(VxmlDocument doc) {
        documentScope.clear();
        documentProperties.clear();

        for (VxmlProperty prop : doc.getProperties()) {
            documentProperties.put(prop.getName().toLowerCase(), prop.getValue());
        }
        for (VxmlVar var : doc.getVars()) {
            if (sessionScope.containsKey(var.getName())) {
                documentScope.put(var.getName(), sessionScope.get(var.getName()));
                continue;
            }
            Object val = eval(var.getExpr());
            if (val != null) {
                documentScope.put(var.getName(), val);
            }
        }
    }

    void resetForForm(VxmlForm form) {
        dialogScope.clear();
        formProperties.clear();
        executedBlocks.clear();
        eventCounts.clear();

        for (VxmlProperty prop : form.getProperties()) {
            formProperties.put(prop.getName().toLowerCase(), prop.getValue());
        }

        for (VxmlFormItem item : form.getItems()) {
            if (item instanceof VxmlVar var) {
                if (!dialogScope.containsKey(var.getName()) && !sessionScope.containsKey(var.getName())) {
                    Object val = eval(var.getExpr());
                    if (val != null) {
                        dialogScope.put(var.getName(), val);
                    }
                } else if (sessionScope.containsKey(var.getName()) && !dialogScope.containsKey(var.getName())) {
                    dialogScope.put(var.getName(), sessionScope.get(var.getName()));
                }
            }
        }
    }

    int incrementEventCount(String cleanEvent) {
        return eventCounts.merge(cleanEvent, 1, Integer::sum);
    }

    String getProperty(String name, VxmlField activeField) {
        if (name == null) return null;
        String key = name.trim().toLowerCase();
        if (activeField != null) {
            for (VxmlProperty prop : activeField.getProperties()) {
                if (prop.getName().equalsIgnoreCase(key)) {
                    return prop.getValue();
                }
            }
        }
        if (formProperties.containsKey(key)) {
            return formProperties.get(key);
        }
        return documentProperties.get(key);
    }

    boolean isRecordUtteranceEnabled(VxmlField activeField) {
        return "true".equalsIgnoreCase(getProperty("recordutterance", activeField));
    }

    Object eval(String expr) {
        return VxmlExpressionEvaluator.evaluate(expr, dialogScope, documentScope, sessionScope);
    }

    boolean evalCondition(String cond) {
        return VxmlExpressionEvaluator.evaluateCondition(cond, dialogScope, documentScope, sessionScope);
    }

    String resolveSrcOrExpr(String staticVal, String exprVal) {
        if (exprVal != null && !exprVal.isBlank()) {
            Object evaluated = eval(exprVal);
            if (evaluated != null) {
                return evaluated.toString();
            }
        }
        return staticVal;
    }

    Object lookupVariable(String name) {
        if (dialogScope.containsKey(name)) return dialogScope.get(name);
        if (documentScope.containsKey(name)) return documentScope.get(name);
        return sessionScope.get(name);
    }

    void assignVariable(String name, Object value) {
        Object safeVal = value != null ? value : "";
        if (dialogScope.containsKey(name) || !documentScope.containsKey(name)) {
            dialogScope.put(name, safeVal);
        } else {
            documentScope.put(name, safeVal);
        }
    }

    void captureNamelistVariables(List<String> namelist) {
        if (namelist == null) return;
        for (String name : namelist) {
            Object val = lookupVariable(name);
            if (val != null) {
                exitVariables.put(name, val);
            }
        }
    }

    void setSessionVariable(String name, Object value) {
        if (value != null) {
            sessionScope.put(name, value);
        } else {
            sessionScope.remove(name);
        }
    }

    void syncToStateMachine(StateMachineSession sm) {
        if (sm == null) return;
        Map<String, Object> target = sm.getVariables();
        target.putAll(sessionScope);
        target.putAll(documentScope);
        target.putAll(dialogScope);
    }

    List<Object> resolveIterable(Object value) {
        if (value == null) return List.of();
        return switch (value) {
            case List<?> list -> new ArrayList<>(list);
            case Collection<?> col -> new ArrayList<>(col);
            case NodeList nl -> {
                List<Object> result = new ArrayList<>(nl.getLength());
                for (int i = 0; i < nl.getLength(); i++) {
                    result.add(nl.item(i));
                }
                yield result;
            }
            case Object[] arr -> new ArrayList<>(Arrays.asList(arr));
            case int[] arr -> { List<Object> r = new ArrayList<>(arr.length); for (int v : arr) r.add(v); yield r; }
            case long[] arr -> { List<Object> r = new ArrayList<>(arr.length); for (long v : arr) r.add(v); yield r; }
            case double[] arr -> { List<Object> r = new ArrayList<>(arr.length); for (double v : arr) r.add(v); yield r; }
            case float[] arr -> { List<Object> r = new ArrayList<>(arr.length); for (float v : arr) r.add(v); yield r; }
            case short[] arr -> { List<Object> r = new ArrayList<>(arr.length); for (short v : arr) r.add(v); yield r; }
            case byte[] arr -> { List<Object> r = new ArrayList<>(arr.length); for (byte v : arr) r.add(v); yield r; }
            case boolean[] arr -> { List<Object> r = new ArrayList<>(arr.length); for (boolean v : arr) r.add(v); yield r; }
            case char[] arr -> { List<Object> r = new ArrayList<>(arr.length); for (char v : arr) r.add(v); yield r; }
            case String s when !s.isBlank() -> Arrays.stream(s.split(",")).map(String::trim).map(v -> (Object) v).toList();
            default -> List.of(value);
        };
    }

    /**
     * W3C VoiceXML 2.1 {@code application.lastresult$} shadow variable container supporting
     * both {@code application.lastresult$.utterance} and {@code application.lastresult$[0].utterance}.
     */
    static final class LastResultMap extends ConcurrentHashMap<String, Object> {
        @Override
        public boolean containsKey(Object key) {
            if (Integer.valueOf(0).equals(key) || "0".equals(key)) {
                return true;
            }
            return super.containsKey(key);
        }

        @Override
        public Object get(Object key) {
            if (Integer.valueOf(0).equals(key) || "0".equals(key)) {
                return this;
            }
            return super.get(key);
        }
    }
}
