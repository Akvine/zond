package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.IntegerLiteralExpr;
import com.github.javaparser.ast.expr.LongLiteralExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import ru.akvine.zond.rules.support.Nodes;

/** Обратное уточнение для a*x + b. Для порядка нужен монотонный участок без переполнения. */
record AffineConstraint(String variable, long factor, long offset, boolean wide) {
    public static AffineConstraint parse(Expression expr, FlowState state) {
        return parse(Nodes.unwrap(expr), state, 0);
    }

    private static AffineConstraint parse(Expression expr, FlowState state, int depth) {
        if (depth > 6) {
            return null;
        }
        String name = FlowInterpreter.key(expr, state);
        if (name != null && state.get(name).numeric()) {
            return new AffineConstraint(name, 1, 0, state.get(name).range().wide());
        }
        if (!(expr instanceof BinaryExpr binary)) {
            return null;
        }
        Expression left = Nodes.unwrap(binary.getLeft());
        Expression right = Nodes.unwrap(binary.getRight());
        IntegralRange constant = literal(right);
        boolean reversed = constant == null;
        if (reversed) {
            constant = literal(left);
        }
        if (constant == null) {
            return null;
        }
        AffineConstraint term = parse(reversed ? right : left, state, depth + 1);
        if (term == null) {
            return null;
        }
        long k = constant.min();
        boolean width = term.wide || constant.wide();
        try {
            long a = term.factor;
            long b = term.offset;
            switch (binary.getOperator()) {
                case PLUS -> b = Math.addExact(b, k);
                case MINUS -> {
                    if (reversed) {
                        a = Math.negateExact(a);
                    }
                    b = reversed ? Math.subtractExact(k, b) : Math.subtractExact(b, k);
                }
                case MULTIPLY -> {
                    a = Math.multiplyExact(a, k);
                    b = Math.multiplyExact(b, k);
                }
                default -> {
                    return null;
                }
            }
            if (a == 0) {
                return null;
            }
            IntegralRange input = state.get(term.variable).range();
            IntegralRange limits = IntegralRange.full(width);
            long first = Math.addExact(Math.multiplyExact(a, input.min()), b);
            long last = Math.addExact(Math.multiplyExact(a, input.max()), b);
            if (!limits.contains(first) || !limits.contains(last)) {
                return null;
            }
            return new AffineConstraint(term.variable, a, b, width);
        } catch (ArithmeticException overflow) {
            return null;
        }
    }

    private static IntegralRange literal(Expression expr) {
        boolean negate = expr instanceof UnaryExpr unary && unary.getOperator() == UnaryExpr.Operator.MINUS;
        if (negate) {
            expr = expr.asUnaryExpr().getExpression();
        }
        try {
            if (expr instanceof IntegerLiteralExpr i) {
                return IntegralRange.constant((negate ? -1 : 1) * i.asNumber().longValue(), false);
            }
            if (expr instanceof LongLiteralExpr l) {
                return IntegralRange.constant((negate ? -1 : 1) * l.asNumber().longValue(), true);
            }
        } catch (NumberFormatException ignored) {
            return null;
        }
        return null;
    }

    public boolean refine(IntegralRange result, FlowState state) {
        FlowValue value = state.get(variable);
        if (value == null || !value.numeric()) {
            return true;
        }
        try {
            long low = Math.subtractExact(factor > 0 ? result.min() : result.max(), offset);
            long high = Math.subtractExact(factor > 0 ? result.max() : result.min(), offset);
            if (factor == -1 && (low == Long.MIN_VALUE || high == Long.MIN_VALUE)) {
                return true;
            }
            long lo = Math.ceilDiv(low, factor);
            long hi = Math.floorDiv(high, factor);
            if (lo > hi) {
                return false;
            }
            IntegralRange input = value.range().intersect(IntegralRange.of(lo, hi, true));
            if (input == null) {
                return false;
            }
            state.refine(variable, value.withRange(input));
            return true;
        } catch (ArithmeticException overflow) {
            return true;
        }
    }
}
