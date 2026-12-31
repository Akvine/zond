package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;

import java.util.function.Function;

/** Арифметика целочисленных перегрузок Math. Исключение при вычислении не создаёт значение для следующего вызова. */
public final class IntegralMath {
    private IntegralMath() {
    }

    public static Object result(MethodCallExpr call, Function<Expression, Object> values) {
        int arity = call.getArguments().size();
        if (arity < 1 || arity > 2 || !JavaApiTypes.isMath(call)) {
            return null;
        }
        Object first = values.apply(call.getArgument(0));
        if (!whole(first)) {
            return null;
        }
        String method = call.getNameAsString();
        Number left = (Number) first;
        try {
            if (arity == 1) {
                if (method.equals("toIntExact")) {
                    return Math.toIntExact(left.longValue());
                }
                if (left instanceof Long) {
                    return unary(method, left.longValue());
                }
                return unary(method, left.intValue());
            }
            Object second = values.apply(call.getArgument(1));
            if (!whole(second)) {
                return null;
            }
            Number right = (Number) second;
            if (left instanceof Long || right instanceof Long) {
                return binary(method, left.longValue(), right.longValue());
            }
            return binary(method, left.intValue(), right.intValue());
        } catch (ArithmeticException impossibleResult) {
            return null;
        }
    }

    public static boolean whole(Object value) {
        return value instanceof Integer || value instanceof Long || value instanceof Short || value instanceof Byte;
    }

    public static Integer unary(String method, int n) {
        return switch (method) {
            case "abs" -> Math.abs(n);
            case "absExact" -> Math.absExact(n);
            case "incrementExact" -> Math.incrementExact(n);
            case "decrementExact" -> Math.decrementExact(n);
            case "negateExact" -> Math.negateExact(n);
            default -> null;
        };
    }

    public static Long unary(String method, long n) {
        return switch (method) {
            case "abs" -> Math.abs(n);
            case "absExact" -> Math.absExact(n);
            case "incrementExact" -> Math.incrementExact(n);
            case "decrementExact" -> Math.decrementExact(n);
            case "negateExact" -> Math.negateExact(n);
            default -> null;
        };
    }

    public static Integer binary(String method, int left, int right) {
        return switch (method) {
            case "min" -> Math.min(left, right);
            case "max" -> Math.max(left, right);
            case "addExact" -> Math.addExact(left, right);
            case "subtractExact" -> Math.subtractExact(left, right);
            case "multiplyExact" -> Math.multiplyExact(left, right);
            case "floorDiv" -> Math.floorDiv(left, right);
            case "floorMod" -> Math.floorMod(left, right);
            case "ceilDiv" -> Math.ceilDiv(left, right);
            case "ceilMod" -> Math.ceilMod(left, right);
            default -> null;
        };
    }

    public static Long binary(String method, long left, long right) {
        return switch (method) {
            case "min" -> Math.min(left, right);
            case "max" -> Math.max(left, right);
            case "addExact" -> Math.addExact(left, right);
            case "subtractExact" -> Math.subtractExact(left, right);
            case "multiplyExact" -> Math.multiplyExact(left, right);
            case "floorDiv" -> Math.floorDiv(left, right);
            case "floorMod" -> Math.floorMod(left, right);
            case "ceilDiv" -> Math.ceilDiv(left, right);
            case "ceilMod" -> Math.ceilMod(left, right);
            default -> null;
        };
    }
}
