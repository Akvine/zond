package ru.akvine.zond.rules.support.concurrent;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.TryStmt;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ValueOrigins;

import java.util.Set;

public record TaskState(Expression task, ValueOrigins values) {
    public boolean proven(Node use, String target) {
        return Guards.guardedByBranch(use, (test, truth) -> proves(test, truth, target));
    }

    public boolean excludes(Node use, String target) {
        return Guards.guardedByBranch(use, (test, truth) -> proves(test, !truth, target));
    }

    public boolean checked(Node use, String method, boolean expected) {
        return Guards.guardedByBranch(use, (test, truth) -> truth == expected && test instanceof MethodCallExpr call
                && Evidence.named(call, method) && matches(call));
    }

    public boolean matches(MethodCallExpr test) {
        return test.getScope().filter(scope -> values.same(scope, task)).isPresent();
    }

    public static boolean handled(Node call) {
        return call.findAncestor(TryStmt.class, attempt -> Nodes.isInside(call, attempt.getTryBlock())
                && !Nodes.isInNestedScope(call, attempt)
                && attempt.getCatchClauses().stream().anyMatch(handler -> "IllegalStateException".equals(
                        LocalTypes.typeName(handler.getParameter().getType())))).isPresent();
    }

    private boolean proves(Expression expression, boolean truth, String target) {
        if (expression instanceof BinaryExpr test && (test.getOperator() == BinaryExpr.Operator.EQUALS
                || test.getOperator() == BinaryExpr.Operator.NOT_EQUALS)) {
            boolean equal = truth == (test.getOperator() == BinaryExpr.Operator.EQUALS);
            return isState(test.getLeft()) && matchesState(test.getRight(), target, equal)
                    || isState(test.getRight()) && matchesState(test.getLeft(), target, equal);
        }
        if (expression instanceof MethodCallExpr test && Evidence.named(test, "equals")
                && test.getScope().isPresent() && test.getArguments().size() == 1) {
            Expression receiver = test.getScope().orElseThrow();
            return isState(receiver) && matchesState(test.getArgument(0), target, truth)
                    || isState(test.getArgument(0)) && matchesState(receiver, target, truth);
        }
        return false;
    }

    private boolean isState(Expression test) {
        return values.source(test) instanceof MethodCallExpr check && Evidence.named(check, "state") && matches(check);
    }

    private boolean matchesState(Expression expression, String target, boolean equal) {
        Expression name = Nodes.unwrap(expression);
        String state = name.isFieldAccessExpr() ? name.asFieldAccessExpr().getNameAsString()
                : name.isNameExpr() ? name.asNameExpr().getNameAsString() : "";
        return equal && state.equals(target) && Set.of("SUCCESS", "FAILED", "CANCELLED", "RUNNING", "UNAVAILABLE")
                .contains(state);
    }
}
