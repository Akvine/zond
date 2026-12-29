package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.UnaryExpr;

import java.util.Optional;

/** Вычисляет операции над константами в разрядности операндов после числового продвижения Java. */
public final class ConstantArithmetic {
    private ConstantArithmetic() {
    }

    /** Внешний контракт правил использует Long и Double. Сужаем или расширяем только готовый результат. */
    public static Object result(Object value) {
        if (value instanceof Character character) {
            return (long) character;
        }
        if (value instanceof Float decimal) {
            return decimal.doubleValue();
        }
        if (value instanceof Integer || value instanceof Short || value instanceof Byte) {
            return ((Number) value).longValue();
        }
        return value;
    }

    public static boolean numeric(Object value) {
        return value instanceof Character || value instanceof Byte || value instanceof Short
                || value instanceof Integer || value instanceof Long
                || value instanceof Float || value instanceof Double;
    }

    public static Object convert(String target, Object value) {
        if (!numeric(value)) {
            return value;
        }
        Number number = number(value);
        return switch (target) {
            case "byte" -> number.byteValue();
            case "short" -> number.shortValue();
            case "char" -> (char) number.intValue();
            case "int" -> number.intValue();
            case "long" -> number.longValue();
            case "float" -> number.floatValue();
            case "double" -> number.doubleValue();
            default -> value;
        };
    }

    public static Optional<Object> unary(UnaryExpr.Operator operator, Object value) {
        if (!numeric(value)) {
            return Optional.empty();
        }
        Number operand = number(value);
        return switch (operator) {
            case PLUS -> Optional.of(operand);
            case MINUS -> Optional.of(negate(operand));
            case BITWISE_COMPLEMENT -> operand instanceof Integer || operand instanceof Long
                    ? Optional.of(integral(~operand.longValue(), operand instanceof Long)) : Optional.empty();
            default -> Optional.empty();
        };
    }

    public static Optional<Object> binary(BinaryExpr.Operator operator, Object left, Object right) {
        if (!numeric(left) || !numeric(right)) {
            return Optional.empty();
        }
        Number a = number(left);
        Number b = number(right);
        if (a instanceof Double || b instanceof Double) {
            return decimal(operator, a.doubleValue(), b.doubleValue());
        }
        if (a instanceof Float || b instanceof Float) {
            return decimal(operator, a.floatValue(), b.floatValue());
        }
        if (isShift(operator)) {
            return shift(operator, a, b.intValue());
        }
        return whole(operator, a.longValue(), b.longValue(), a instanceof Long || b instanceof Long);
    }

    public static boolean isShift(BinaryExpr.Operator operator) {
        return switch (operator) {
            case LEFT_SHIFT, SIGNED_RIGHT_SHIFT, UNSIGNED_RIGHT_SHIFT -> true;
            default -> false;
        };
    }

    private static Number number(Object value) {
        if (value instanceof Character character) {
            return (int) character;
        }
        if (value instanceof Byte || value instanceof Short) {
            return ((Number) value).intValue();
        }
        return (Number) value;
    }

    private static Number negate(Number operand) {
        if (operand instanceof Double) {
            return -operand.doubleValue();
        }
        if (operand instanceof Float) {
            return -operand.floatValue();
        }
        return integral(-operand.longValue(), operand instanceof Long);
    }

    private static Number integral(long value, boolean wide) {
        if (wide) {
            return value;
        }
        return (int) value;
    }

    // Тип правого операнда не увеличивает ширину левого. Маску расстояния применяет сама JVM.
    private static Optional<Object> shift(BinaryExpr.Operator operator, Number value, int distance) {
        if (value instanceof Long) {
            return switch (operator) {
                case LEFT_SHIFT -> Optional.of(value.longValue() << distance);
                case SIGNED_RIGHT_SHIFT -> Optional.of(value.longValue() >> distance);
                case UNSIGNED_RIGHT_SHIFT -> Optional.of(value.longValue() >>> distance);
                default -> Optional.empty();
            };
        }
        return switch (operator) {
            case LEFT_SHIFT -> Optional.of(value.intValue() << distance);
            case SIGNED_RIGHT_SHIFT -> Optional.of(value.intValue() >> distance);
            case UNSIGNED_RIGHT_SHIFT -> Optional.of(value.intValue() >>> distance);
            default -> Optional.empty();
        };
    }

    private static Optional<Object> whole(BinaryExpr.Operator operator, long a, long b, boolean wide) {
        return switch (operator) {
            case PLUS -> Optional.of(integral(a + b, wide));
            case MINUS -> Optional.of(integral(a - b, wide));
            case MULTIPLY -> Optional.of(integral(a * b, wide));
            case DIVIDE -> b == 0 ? Optional.empty() : Optional.of(integral(a / b, wide));
            case REMAINDER -> b == 0 ? Optional.empty() : Optional.of(integral(a % b, wide));
            case BINARY_AND -> Optional.of(integral(a & b, wide));
            case BINARY_OR -> Optional.of(integral(a | b, wide));
            case XOR -> Optional.of(integral(a ^ b, wide));
            case LESS -> Optional.of(a < b);
            case LESS_EQUALS -> Optional.of(a <= b);
            case GREATER -> Optional.of(a > b);
            case GREATER_EQUALS -> Optional.of(a >= b);
            case EQUALS -> Optional.of(a == b);
            case NOT_EQUALS -> Optional.of(a != b);
            default -> Optional.empty();
        };
    }

    private static Optional<Object> decimal(BinaryExpr.Operator operator, float a, float b) {
        return switch (operator) {
            case PLUS -> Optional.of(a + b);
            case MINUS -> Optional.of(a - b);
            case MULTIPLY -> Optional.of(a * b);
            case DIVIDE -> Optional.of(a / b);
            case REMAINDER -> Optional.of(a % b);
            default -> decimal(operator, (double) a, (double) b);
        };
    }

    private static Optional<Object> decimal(BinaryExpr.Operator operator, double a, double b) {
        return switch (operator) {
            case PLUS -> Optional.of(a + b);
            case MINUS -> Optional.of(a - b);
            case MULTIPLY -> Optional.of(a * b);
            case DIVIDE -> Optional.of(a / b);
            case REMAINDER -> Optional.of(a % b);
            case LESS -> Optional.of(a < b);
            case LESS_EQUALS -> Optional.of(a <= b);
            case GREATER -> Optional.of(a > b);
            case GREATER_EQUALS -> Optional.of(a >= b);
            case EQUALS -> Optional.of(a == b);
            case NOT_EQUALS -> Optional.of(a != b);
            default -> Optional.empty();
        };
    }
}
