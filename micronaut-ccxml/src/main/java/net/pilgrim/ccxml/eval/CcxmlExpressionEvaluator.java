package net.pilgrim.ccxml.eval;

import net.pilgrim.ccxml.runtime.CcxmlEvent;
import net.pilgrim.statemachine.eval.ExpressionEvaluator;

import java.util.Map;

/**
 * Expression evaluator for CCXML 1.0 conditions ({@code cond="..."}) and variable expressions ({@code expr="..."}).
 */
public class CcxmlExpressionEvaluator {

    @SafeVarargs
    public static boolean evaluateCondition(String cond, Map<String, Object>... scopes) {
        return ExpressionEvaluator.evaluateCondition(
            cond,
            (obj, prop) -> obj instanceof CcxmlEvent event ? event.getProperty(prop) : null,
            scopes
        );
    }

    @SafeVarargs
    public static Object evaluate(String expr, Map<String, Object>... scopes) {
        return ExpressionEvaluator.evaluate(
            expr,
            (obj, prop) -> obj instanceof CcxmlEvent event ? event.getProperty(prop) : null,
            scopes
        );
    }

    public static boolean isTruthy(Object val) {
        return ExpressionEvaluator.isTruthy(val);
    }
}
