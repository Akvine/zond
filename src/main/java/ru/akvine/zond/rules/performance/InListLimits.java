package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.InvocationFrame;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.JavaApiTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.PageBounds;

/** Верхний предел количества переданных элементов. Для среза важна разность конца и начала. */
public final class InListLimits {
    private static final int MAX_STEPS = 12;

    private InListLimits() {
    }

    public static boolean capped(InvocationFrame.Value value) {
        if (!(value.input() instanceof MethodCallExpr call)) {
            return false;
        }
        if (call.getNameAsString().equals("limit") && call.getArguments().size() == 1) {
            return finite(value.nested(call.getArgument(0)), null, 0);
        }
        return call.getNameAsString().equals("subList") && call.getArguments().size() == 2
                && finite(value.nested(call.getArgument(1)), Nodes.unwrap(call.getArgument(0)), 0);
    }

    public static boolean finite(InvocationFrame.Value value, Expression start, int depth) {
        if (depth >= MAX_STEPS) {
            return false;
        }
        Expression end = value.input();
        if (end.isNameExpr()) {
            Expression source = value.frame().numbers().definitions(end).source(end);
            if (source != end) {
                return finite(value.nested(source), start, depth + 1);
            }
        }
        if (end instanceof MethodCallExpr call && call.getArguments().size() == 2 && JavaApiTypes.isMath(call)
                && call.getNameAsString().equals("min")) {
            return finite(value.nested(call.getArgument(0)), start, depth + 1)
                    || finite(value.nested(call.getArgument(1)), start, depth + 1);
        }
        if (PageBounds.cap(end)) {
            return true;
        }
        if (start != null && end instanceof BinaryExpr plus && plus.getOperator() == BinaryExpr.Operator.PLUS) {
            return same(start, plus.getLeft()) && finite(value.nested(plus.getRight()), null, depth + 1)
                    || same(start, plus.getRight()) && finite(value.nested(plus.getLeft()), null, depth + 1);
        }
        Object result = value.frame().numbers().value(end);
        return result instanceof Number number && number.longValue() >= 0 && number.longValue() < Integer.MAX_VALUE;
    }

    public static boolean same(Expression left, Expression right) {
        Expression other = Nodes.unwrap(right);
        if (left.isFieldAccessExpr() && other.isFieldAccessExpr()) {
            return left.asFieldAccessExpr().getNameAsString().equals(other.asFieldAccessExpr().getNameAsString())
                    && PageBounds.same(left.asFieldAccessExpr().getScope(), other.asFieldAccessExpr().getScope());
        }
        return left == other || left.isNameExpr() && other.isNameExpr()
                && LocalTypes.findDeclaration(left).filter(declared -> LocalTypes.findDeclaration(other)
                .orElse(null) == declared).isPresent();
    }

    public static boolean guarded(InvocationFrame.Value input) {
        Expression value = input.input();
        if (Guards.guardedByBranch(value, (test, truth) -> proves(value, test, truth, value))) {
            return true;
        }
        // if (keys.size() > max) { keys = keys.subList(0, max); }
        Node scope = Nodes.enclosingCallable(value).orElse(null);
        for (Node node = value; node != null && node != scope; node = node.getParentNode().orElse(null)) {
            if (!(node instanceof Statement usage) || !(node.getParentNode().orElse(null) instanceof BlockStmt block)) {
                continue;
            }
            for (Statement earlier : block.getStatements()) {
                if (earlier == usage) {
                    break;
                }
                if (earlier instanceof IfStmt branch && replacement(input, branch)) {
                    return true;
                }
            }
        }
        return false;
    }

    public static boolean replacement(InvocationFrame.Value input, IfStmt branch) {
        Statement then = branch.getThenStmt();
        if (then instanceof BlockStmt block && block.getStatements().size() == 1) {
            then = block.getStatement(0);
        }
        if (!then.isExpressionStmt() || !then.asExpressionStmt().getExpression().isAssignExpr()) {
            return false;
        }
        AssignExpr write = then.asExpressionStmt().getExpression().asAssignExpr();
        if (write.getOperator() != AssignExpr.Operator.ASSIGN || !same(input.input(), write.getTarget())
                || branch.getElseStmt().isPresent() || !InListWrites.unchanged(input.input(), branch, input.input())) {
            return false;
        }
        InvocationFrame.Value assigned = input.nested(write.getValue());
        return (capped(assigned) || IterationBounds.upperBound(assigned.input(), 6) >= 0)
                && Guards.implies(branch.getCondition(), false,
                (test, truth) -> proves(write.getTarget(), test, truth, write.getTarget()));
    }

    public static boolean proves(Expression input, Expression test, boolean truth, Node site) {
        if (test instanceof MethodCallExpr call && truth && call.getNameAsString().equals("isEmpty")
                && call.getArguments().isEmpty()) {
            return call.getScope().filter(receiver -> matches(receiver, input, test, site)).isPresent();
        }
        if (!(test instanceof BinaryExpr comparison)) {
            return false;
        }
        return PageBounds.bounds(comparison, truth, part -> {
            Expression target = LocalTypes.initialExpression(part);
            if (target instanceof MethodCallExpr size && size.getArguments().isEmpty()
                    && size.getNameAsString().equals("size") && size.getScope().isPresent()) {
                return matches(size.getScope().get(), input, size, site);
            }
            return target.isFieldAccessExpr() && target.asFieldAccessExpr().getNameAsString().equals("length")
                    && matches(target.asFieldAccessExpr().getScope(), input, target, site);
        });
    }

    public static boolean matches(Expression receiver, Expression input, Node proof, Node site) {
        boolean assignment = input.getParentNode().orElse(null) instanceof AssignExpr write && write.getTarget() == input;
        return (assignment && same(receiver, input) || InListWrites.same(receiver, input)
                || (!input.isNameExpr() || !receiver.isNameExpr())
                && PageBounds.same(receiver, input))
                && InListWrites.unchanged(input, proof, site);
    }
}
