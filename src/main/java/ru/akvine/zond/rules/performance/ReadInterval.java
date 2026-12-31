package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import ru.akvine.zond.rules.support.ConstantValues;

import java.util.Optional;

/** Ограничение аргумента целочисленного типа на одном пути к запросу. */
public record ReadInterval(long minimum, long maximum, Long excluded) {
    public static Optional<Long> number(Expression expression) {
        return ConstantValues.evaluate(expression)
                .filter(value -> value instanceof Byte || value instanceof Short
                        || value instanceof Integer || value instanceof Long)
                .map(value -> ((Number) value).longValue());
    }

    public static ReadInterval of(BinaryExpr.Operator operator, boolean reverse, boolean expected, long value) {
        return switch (operator) {
            case EQUALS, NOT_EQUALS -> expected == (operator == BinaryExpr.Operator.EQUALS)
                    ? new ReadInterval(value, value, null) : new ReadInterval(Long.MIN_VALUE, Long.MAX_VALUE, value);
            case LESS, LESS_EQUALS, GREATER, GREATER_EQUALS -> {
                boolean smaller = (operator == BinaryExpr.Operator.LESS || operator == BinaryExpr.Operator.LESS_EQUALS)
                        ^ reverse ^ !expected;
                boolean inclusive = (operator == BinaryExpr.Operator.LESS_EQUALS
                        || operator == BinaryExpr.Operator.GREATER_EQUALS) == expected;
                if (!inclusive && (smaller && value == Long.MIN_VALUE || !smaller && value == Long.MAX_VALUE)) {
                    yield new ReadInterval(1, 0, null);
                }
                yield smaller ? new ReadInterval(Long.MIN_VALUE, inclusive ? value : value - 1, null)
                        : new ReadInterval(inclusive ? value : value + 1, Long.MAX_VALUE, null);
            }
            default -> null;
        };
    }

    /** Меняет знак ровно одного сравнения с константой. */
    public ReadInterval inverse() {
        if (excluded != null) {
            return new ReadInterval(excluded, excluded, null);
        }
        if (minimum == maximum) {
            return new ReadInterval(Long.MIN_VALUE, Long.MAX_VALUE, minimum);
        }
        if (minimum == Long.MIN_VALUE && maximum != Long.MAX_VALUE) {
            return new ReadInterval(maximum + 1, Long.MAX_VALUE, null);
        }
        if (maximum == Long.MAX_VALUE && minimum != Long.MIN_VALUE) {
            return new ReadInterval(Long.MIN_VALUE, minimum - 1, null);
        }
        return new ReadInterval(1, 0, null);
    }

    public boolean contains(long value) {
        return value >= minimum && value <= maximum && (excluded == null || value != excluded);
    }

    public boolean disjoint(ReadInterval other) {
        long left = Math.max(minimum, other.minimum);
        long right = Math.min(maximum, other.maximum);
        if (left > right) {
            return true;
        }
        if (left == right) {
            return !contains(left) || !other.contains(left);
        }
        return left + 1 == right && !(contains(left) && other.contains(left))
                && !(contains(right) && other.contains(right));
    }
}
