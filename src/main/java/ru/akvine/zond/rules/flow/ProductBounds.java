package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.NameExpr;
import java.math.BigInteger;
import ru.akvine.zond.rules.support.Nodes;

/** Обратное уточнение произведения на участке, где исключено переполнение. */
final class ProductBounds {
    private ProductBounds() {}

    public static boolean refine(BinaryExpr b, IntegralRange product, FlowState state) {
        if (!(Nodes.unwrap(b.getLeft()) instanceof NameExpr x) || !(Nodes.unwrap(b.getRight()) instanceof NameExpr y)) {
            return true;
        }
        String a = x.getNameAsString(), c = y.getNameAsString();
        FlowValue left = state.get(a), right = state.get(c);
        if (left == null || right == null || !left.numeric() || !right.numeric()) {
            return true;
        }
        boolean wide = left.range().wide() || right.range().wide();
        if (magnitude(left).multiply(magnitude(right)).bitLength() > (wide ? 63 : 31)) {
            return true;
        }
        if (a.equals(c)) {
            if (product.max() < 0) {
                return false;
            }
            long bound = BigInteger.valueOf(product.max()).sqrt().longValueExact();
            IntegralRange allowed = IntegralRange.of(-bound, bound, wide);
            if (product.min() > 0) {
                long minimum = BigInteger.valueOf(product.min() - 1).sqrt().longValueExact() + 1;
                if (minimum > bound) {
                    return false;
                }
                if (left.min() >= 0) {
                    allowed = IntegralRange.of(minimum, bound, wide);
                } else if (left.max() <= 0) {
                    allowed = IntegralRange.of(-bound, -minimum, wide);
                } else {
                    allowed = allowed.excluding(0);
                }
            }
            IntegralRange intersection = left.range().intersect(allowed);
            if (intersection == null) {
                return false;
            }
            state.refine(a, left.withRange(intersection));
        } else if (product.single() && product.min() == 0) {
            if (!left.range().contains(0) && !right.range().contains(0)) {
                return false;
            }
            if (!left.range().contains(0)) {
                state.refine(c, right.withRange(0, 0));
            }
            if (!right.range().contains(0)) {
                state.refine(a, left.withRange(0, 0));
            }
        }
        return true;
    }

    private static BigInteger magnitude(FlowValue value) {
        return BigInteger.valueOf(value.min())
                .abs()
                .max(BigInteger.valueOf(value.max()).abs());
    }
}
