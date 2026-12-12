package net.pilgrim.statemachine.eval;

import java.util.Objects;

/**
 * Type coercion, truthiness, arithmetic, and comparison primitives for {@link ExpressionEvaluator}.
 */
final class ExpressionOperations {

    private ExpressionOperations() {}

    static boolean isTruthy(Object val) {
        if (val == null) return false;
        if (val instanceof Boolean b) return b;
        if (val instanceof Number n) return n.doubleValue() != 0.0 && !Double.isNaN(n.doubleValue());
        if (val instanceof String s) return !s.isEmpty();
        return true;
    }

    static Object add(Object left, Object right) {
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

    static Object subtract(Object left, Object right) {
        if (left instanceof Double || right instanceof Double) {
            return toDouble(left) - toDouble(right);
        }
        long diff = toLong(left) - toLong(right);
        if (diff >= Integer.MIN_VALUE && diff <= Integer.MAX_VALUE) {
            return (int) diff;
        }
        return diff;
    }

    static boolean strictEquals(Object left, Object right) {
        if (left == null || right == null) return left == right;
        if (left instanceof Number ln && right instanceof Number rn) {
            double ld = ln.doubleValue();
            double rd = rn.doubleValue();
            return !Double.isNaN(ld) && !Double.isNaN(rd) && ld == rd;
        }
        if (left instanceof Boolean && right instanceof Boolean) {
            return left.equals(right);
        }
        if (left instanceof String && right instanceof String) {
            return left.equals(right);
        }
        if (left.getClass() != right.getClass()) {
            return false;
        }
        return Objects.equals(left, right);
    }

    static boolean looseEquals(Object left, Object right) {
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

    static int compare(Object left, Object right) {
        if (left instanceof Number && right instanceof Number) {
            return Double.compare(toDouble(left), toDouble(right));
        }
        return stringify(left).compareTo(stringify(right));
    }

    static double toDouble(Object val) {
        if (val == null) return 0.0;
        if (val instanceof Number n) return n.doubleValue();
        try {
            return Double.parseDouble(val.toString().trim());
        } catch (NumberFormatException e) {
            return 0.0;
        }
    }

    static long toLong(Object val) {
        if (val == null) return 0L;
        if (val instanceof Number n) return n.longValue();
        try {
            return Long.parseLong(val.toString().trim());
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    static String stringify(Object val) {
        return val == null ? "" : val.toString();
    }
}
