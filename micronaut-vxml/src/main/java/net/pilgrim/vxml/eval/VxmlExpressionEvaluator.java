package net.pilgrim.vxml.eval;

import net.pilgrim.statemachine.eval.ExpressionEvaluator;

import java.util.Map;

/**
 * Lightweight, zero-dependency ECMAScript expression evaluator for VoiceXML 2.1
 * conditions ({@code cond="..."}) and variable expressions ({@code expr="..."}).
 */
public class VxmlExpressionEvaluator {

    @SafeVarargs
    public static boolean evaluateCondition(String cond, Map<String, Object>... scopes) {
        return ExpressionEvaluator.evaluateCondition(cond, scopes);
    }

    @SafeVarargs
    public static Object evaluate(String expr, Map<String, Object>... scopes) {
        return ExpressionEvaluator.evaluate(expr, scopes);
    }

    public static boolean isTruthy(Object val) {
        return ExpressionEvaluator.isTruthy(val);
    }
}
