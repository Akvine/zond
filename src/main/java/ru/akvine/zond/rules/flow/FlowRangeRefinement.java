package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.BinaryExpr.Operator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import static ru.akvine.zond.rules.flow.FlowAccessPaths.LENGTH;
import static ru.akvine.zond.rules.flow.FlowAccessPaths.key;
import static ru.akvine.zond.rules.flow.FlowAccessPaths.symbol;
import static ru.akvine.zond.rules.flow.FlowAccessPaths.receiverOf;
import static ru.akvine.zond.rules.flow.FlowObservations.learnSize;

/** Уточняет диапазоны по сравнению, ограничениям пути и цепочке присваиваний SSA. */
public final class FlowRangeRefinement {
    private SparseSsa ssa;
    private final Set<String> computed = new HashSet<>();
    private final BlockStmt methodBody;
    private final Map<String, String> primitiveTypes;

    public FlowRangeRefinement(BlockStmt methodBody, Map<String, String> primitiveTypes) {
        this.methodBody = methodBody;
        this.primitiveTypes = primitiveTypes;
    }

    public void computed(String name) {
        computed.add(name);
    }

    public FlowState restrict(
            FlowState state, Expression a, FlowValue left, BinaryExpr.Operator op, Expression b, FlowValue right) {
        String x = symbol(a, state);
        String y = symbol(b, state);
        if (!state.paths.allows(x, op, y)) {
            return null;
        }
        IntegralRange first = left.range().restrict(op, right.range());
        IntegralRange second = right.range().restrict(reverse(op), left.range());
        if (first == null || second == null) {
            return null;
        }
        if (!solve(a, first, state) || !solve(b, second, state)) {
            return null;
        }
        narrow(state, a, left.withRange(first));
        narrow(state, b, right.withRange(second));
        state.paths.assume(x, op, y);
        return state.propagateBounds() ? state : null;
    }

    private boolean solve(Expression expression, IntegralRange result, FlowState state) {
        if (expression instanceof NameExpr name && computed.contains(name.getNameAsString())) {
            if (ssa == null) {
                ssa = new SparseSsa(methodBody);
            }
            return ssa.refine(name, result, state, primitiveTypes);
        }
        if (!(expression instanceof BinaryExpr binary)) {
            return true;
        }
        if (binary.getOperator() == BinaryExpr.Operator.MULTIPLY && !ProductBounds.refine(binary, result, state)) {
            return false;
        }
        AffineConstraint constraint = AffineConstraint.parse(expression, state);
        return constraint == null || constraint.refine(result, state);
    }

    public static void narrow(FlowState state, Expression expression, FlowValue value) {
        if (expression == null) {
            return;
        }
        String name = key(expression, state);
        if (name != null) {
            FlowValue current = state.get(name);
            if (current.numeric()) {
                IntegralRange intersection = current.range().intersect(value.range());
                if (intersection != null) {
                    state.refine(name, current.withRange(intersection));
                }
            }
        }
        narrowSize(state, expression, value);
    }

    // if (list.size() > 0), if (list.size() == 0): запоминаем, что стало известно о размере
    private static void narrowSize(FlowState state, Expression expression, FlowValue size) {
        if (expression instanceof FieldAccessExpr access
                && LENGTH.equals(access.getNameAsString())
                && key(access.getScope(), state) != null) {
            String array = key(access.getScope(), state);
            state.learn(array + ".length", size, Set.of(array));
        } else if (expression instanceof MethodCallExpr call
                && call.getArguments().isEmpty()
                && "size".equals(call.getNameAsString())) {
            receiverOf(call)
                    .ifPresent(receiver -> learnSize(
                            receiver,
                            size.withReason("размер проверен", call),
                            FlowAccesses.namesIn(call.getScope().get()),
                            state));
        }
    }

    public static BinaryExpr.Operator negate(BinaryExpr.Operator operator) {
        return switch (operator) {
            case EQUALS -> BinaryExpr.Operator.NOT_EQUALS;
            case NOT_EQUALS -> BinaryExpr.Operator.EQUALS;
            case LESS -> BinaryExpr.Operator.GREATER_EQUALS;
            case LESS_EQUALS -> BinaryExpr.Operator.GREATER;
            case GREATER -> BinaryExpr.Operator.LESS_EQUALS;
            default -> BinaryExpr.Operator.LESS;
        };
    }

    private BinaryExpr.Operator reverse(BinaryExpr.Operator operator) {
        return switch (operator) {
            case LESS -> BinaryExpr.Operator.GREATER;
            case LESS_EQUALS -> BinaryExpr.Operator.GREATER_EQUALS;
            case GREATER -> BinaryExpr.Operator.LESS;
            case GREATER_EQUALS -> BinaryExpr.Operator.LESS_EQUALS;
            default -> operator;
        };
    }
}
