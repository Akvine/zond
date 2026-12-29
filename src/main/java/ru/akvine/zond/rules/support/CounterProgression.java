package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.UnaryExpr;

import java.math.BigInteger;

/** Граница монотонного счётчика. Переполнение при последнем обновлении делает прогноз ненадёжным. */
public final class CounterProgression {
    private CounterProgression() {
    }

    /** Возвращает значение при выходе, до следующего выполнения тела. Для пустого цикла оно равно начальному. */
    public static Long exit(long start, long end, long step, boolean strict, boolean wide) {
        if (step == 0 || step == Long.MIN_VALUE) {
            return null;
        }
        BigInteger a = BigInteger.valueOf(start);
        BigInteger b = BigInteger.valueOf(end);
        BigInteger distance = step > 0 ? b.subtract(a) : a.subtract(b);
        BigInteger stride = BigInteger.valueOf(Math.abs(step));
        BigInteger count = distance.add(stride)
                .subtract(strict ? BigInteger.ONE : BigInteger.ZERO)
                .max(BigInteger.ZERO)
                .divide(stride);
        BigInteger exit = a.add(count.multiply(BigInteger.valueOf(step)));
        return exit.bitLength() > (wide ? 63 : 31) ? null : exit.longValueExact();
    }

    public static boolean counter(Expression expression, String identifier) {
        return Nodes.unwrap(expression) instanceof NameExpr name && name.getNameAsString().equals(identifier);
    }

    public static Long literal(Expression expression) {
        if (expression.isIntegerLiteralExpr()) {
            return expression.asIntegerLiteralExpr().asNumber().longValue();
        }
        if (expression.isLongLiteralExpr()) {
            return expression.asLongLiteralExpr().asNumber().longValue();
        }
        return null;
    }

    public static long stride(Expression update, String name) {
        if (update instanceof UnaryExpr u && counter(u.getExpression(), name)) {
            return switch (u.getOperator()) {
                case PREFIX_INCREMENT, POSTFIX_INCREMENT -> 1;
                case PREFIX_DECREMENT, POSTFIX_DECREMENT -> -1;
                default -> 0;
            };
        }
        if (update instanceof AssignExpr a && counter(a.getTarget(), name)) {
            if (a.getOperator() == AssignExpr.Operator.ASSIGN
                    && Nodes.unwrap(a.getValue()) instanceof BinaryExpr b
                    && (b.getOperator() == BinaryExpr.Operator.PLUS || b.getOperator() == BinaryExpr.Operator.MINUS)) {
                Expression left = Nodes.unwrap(b.getLeft());
                Expression right = Nodes.unwrap(b.getRight());
                Long delta = counter(left, name)
                        ? literal(right)
                        : b.getOperator() == BinaryExpr.Operator.PLUS
                                        && counter(right, name)
                                ? literal(left)
                                : null;
                if (delta == null || delta <= 0) {
                    return 0;
                }
                return b.getOperator() == BinaryExpr.Operator.PLUS ? delta : -delta;
            }
            Long amount = literal(a.getValue());
            if (amount == null) {
                return 0;
            }
            return switch (a.getOperator()) {
                case PLUS -> amount;
                case MINUS -> -amount;
                default -> 0;
            };
        }
        return 0;
    }
}
