package net.pilgrim.vxml.runtime;

import net.pilgrim.vxml.eval.VxmlExpressionEvaluator;

import java.util.Map;

/**
 * Lightweight, zero-dependency ECMAScript statement executor for VoiceXML 2.1 / 3.0
 * {@code <script>} blocks (inline or loaded via {@code src}/{@code srcexpr}).
 * <p>
 * Supports variable declarations ({@code var/let/const x = expr;}), assignments
 * ({@code x = expr;}, {@code x += expr;}, {@code x -= expr;}), increment/decrement
 * ({@code x++}, {@code x--}), and comments ({@code //}, {@code /* ... *\/}).
 */
public final class VxmlScriptExecutor {

    private VxmlScriptExecutor() {
    }

    public static void execute(String script,
                               Map<String, Object> targetScope,
                               Map<String, Object> dialogScope,
                               Map<String, Object> documentScope,
                               Map<String, Object> sessionScope) {
        if (script == null || script.isBlank()) {
            return;
        }
        String cleaned = stripComments(script);
        String[] statements = cleaned.split("[;\\r\\n]+");
        for (String rawStmt : statements) {
            String stmt = rawStmt.trim();
            if (stmt.isEmpty()) {
                continue;
            }
            executeStatement(stmt, targetScope, dialogScope, documentScope, sessionScope);
        }
    }

    private static void executeStatement(String stmt,
                                         Map<String, Object> targetScope,
                                         Map<String, Object> dialogScope,
                                         Map<String, Object> documentScope,
                                         Map<String, Object> sessionScope) {
        boolean isDeclaration = false;
        if (stmt.startsWith("var ")) {
            stmt = stmt.substring(4).trim();
            isDeclaration = true;
        } else if (stmt.startsWith("let ")) {
            stmt = stmt.substring(4).trim();
            isDeclaration = true;
        } else if (stmt.startsWith("const ")) {
            stmt = stmt.substring(6).trim();
            isDeclaration = true;
        }

        if (stmt.endsWith("++")) {
            String varName = stmt.substring(0, stmt.length() - 2).trim();
            Object val = VxmlExpressionEvaluator.evaluate(varName + " + 1", dialogScope, documentScope, sessionScope);
            assignVariable(varName, val, false, targetScope, dialogScope, documentScope);
            return;
        }
        if (stmt.endsWith("--")) {
            String varName = stmt.substring(0, stmt.length() - 2).trim();
            Object val = VxmlExpressionEvaluator.evaluate(varName + " - 1", dialogScope, documentScope, sessionScope);
            assignVariable(varName, val, false, targetScope, dialogScope, documentScope);
            return;
        }

        int plusEq = findTopLevelOperator(stmt, "+=");
        if (plusEq > 0) {
            String varName = stmt.substring(0, plusEq).trim();
            String rhs = stmt.substring(plusEq + 2).trim();
            Object val = VxmlExpressionEvaluator.evaluate(varName + " + (" + rhs + ")", dialogScope, documentScope, sessionScope);
            assignVariable(varName, val, false, targetScope, dialogScope, documentScope);
            return;
        }

        int minusEq = findTopLevelOperator(stmt, "-=");
        if (minusEq > 0) {
            String varName = stmt.substring(0, minusEq).trim();
            String rhs = stmt.substring(minusEq + 2).trim();
            Object val = VxmlExpressionEvaluator.evaluate(varName + " - (" + rhs + ")", dialogScope, documentScope, sessionScope);
            assignVariable(varName, val, false, targetScope, dialogScope, documentScope);
            return;
        }

        int eqIdx = findAssignmentEquals(stmt);
        if (eqIdx > 0) {
            String varName = stmt.substring(0, eqIdx).trim();
            String rhs = stmt.substring(eqIdx + 1).trim();
            Object val = VxmlExpressionEvaluator.evaluate(rhs, dialogScope, documentScope, sessionScope);
            assignVariable(varName, val, isDeclaration, targetScope, dialogScope, documentScope);
        } else if (isDeclaration && !stmt.isEmpty()) {
            targetScope.putIfAbsent(stmt, "");
        }
    }

    private static void assignVariable(String varName,
                                       Object val,
                                       boolean isDeclaration,
                                       Map<String, Object> targetScope,
                                       Map<String, Object> dialogScope,
                                       Map<String, Object> documentScope) {
        if (varName.isEmpty()) {
            return;
        }
        Object safeVal = val != null ? val : "";
        if (isDeclaration) {
            targetScope.put(varName, safeVal);
        } else if (dialogScope.containsKey(varName)) {
            dialogScope.put(varName, safeVal);
        } else if (documentScope.containsKey(varName)) {
            documentScope.put(varName, safeVal);
        } else {
            targetScope.put(varName, safeVal);
        }
    }

    private static int findAssignmentEquals(String stmt) {
        boolean inSingle = false;
        boolean inDouble = false;
        int depth = 0;
        for (int i = 0; i < stmt.length(); i++) {
            char c = stmt.charAt(i);
            if (c == '\'' && !inDouble) inSingle = !inSingle;
            else if (c == '"' && !inSingle) inDouble = !inDouble;
            else if (!inSingle && !inDouble) {
                if (c == '(' || c == '[') depth++;
                else if (c == ')' || c == ']') depth--;
                else if (c == '=' && depth == 0) {
                    char prev = i > 0 ? stmt.charAt(i - 1) : 0;
                    char next = i + 1 < stmt.length() ? stmt.charAt(i + 1) : 0;
                    if (prev != '!' && prev != '=' && prev != '<' && prev != '>' && next != '=') {
                        return i;
                    }
                }
            }
        }
        return -1;
    }

    private static int findTopLevelOperator(String stmt, String op) {
        boolean inSingle = false;
        boolean inDouble = false;
        int depth = 0;
        for (int i = 0; i <= stmt.length() - op.length(); i++) {
            char c = stmt.charAt(i);
            if (c == '\'' && !inDouble) inSingle = !inSingle;
            else if (c == '"' && !inSingle) inDouble = !inDouble;
            else if (!inSingle && !inDouble) {
                if (c == '(' || c == '[') depth++;
                else if (c == ')' || c == ']') depth--;
                else if (depth == 0 && stmt.startsWith(op, i)) {
                    return i;
                }
            }
        }
        return -1;
    }

    private static String stripComments(String script) {
        StringBuilder out = new StringBuilder(script.length());
        boolean inSingle = false;
        boolean inDouble = false;
        for (int i = 0; i < script.length(); i++) {
            char c = script.charAt(i);
            char next = i + 1 < script.length() ? script.charAt(i + 1) : 0;
            if (!inSingle && !inDouble && c == '/' && next == '/') {
                while (i < script.length() && script.charAt(i) != '\n') i++;
                out.append('\n');
            } else if (!inSingle && !inDouble && c == '/' && next == '*') {
                i += 2;
                while (i + 1 < script.length() && !(script.charAt(i) == '*' && script.charAt(i + 1) == '/')) i++;
                i++;
            } else {
                if (c == '\'' && !inDouble) inSingle = !inSingle;
                else if (c == '"' && !inSingle) inDouble = !inDouble;
                out.append(c);
            }
        }
        return out.toString();
    }
}
