package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.LocalTypes;

/** Индекс вида base + offset. Для сдвига важна ширина правки и расстояние её конца от хвоста. */
public record BufferPosition(Expression base, long offset) {
    private static final int MAX_STEPS = 8;

    public static BufferPosition of(Expression index) {
        Expression current = LocalTypes.initialExpression(index);
        long delta = 0;
        for (int step = 0; step < MAX_STEPS; step++) {
            long constant = IterationBounds.nonNegative(current);
            if (constant >= 0) {
                return new BufferPosition(null, constant + delta);
            }
            if (!(current instanceof BinaryExpr change)) {
                break;
            }
            long right = IterationBounds.nonNegative(change.getRight());
            if (change.getOperator() == BinaryExpr.Operator.PLUS && right >= 0) {
                delta += right;
                current = LocalTypes.initialExpression(change.getLeft());
            } else if (change.getOperator() == BinaryExpr.Operator.MINUS && right >= 0) {
                delta -= right;
                current = LocalTypes.initialExpression(change.getLeft());
            } else if (change.getOperator() == BinaryExpr.Operator.PLUS
                    && IterationBounds.nonNegative(change.getLeft()) >= 0) {
                delta += IterationBounds.nonNegative(change.getLeft());
                current = LocalTypes.initialExpression(change.getRight());
            } else {
                break;
            }
        }
        return new BufferPosition(current, delta);
    }

    /** Две независимые оценки одинаково написанных вызовов могут вернуть разные позиции. */
    public boolean sameBase(BufferPosition other) {
        return base == other.base || base != null && other.base != null
                && base.isNameExpr() && other.base.isNameExpr()
                && LocalTypes.findDeclaration(base).filter(binding ->
                binding == LocalTypes.findDeclaration(other.base).orElse(null)).isPresent();
    }

    public long widthFrom(Expression first) {
        BufferPosition start = of(first);
        return sameBase(start) ? offset - start.offset : -1;
    }

    public boolean atTail(Expression buffer) {
        return base != null && offset <= 0 && BufferEdit.length(base, buffer);
    }
}
