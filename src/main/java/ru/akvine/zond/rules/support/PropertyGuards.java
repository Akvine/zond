package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;

import java.util.List;

/** Проверка DTO до передачи в сервис. Изменение проверенного поля отменяет ограничение. */
public record PropertyGuards(Node receiver, List<String> path, CallGraph graph) {
    public boolean guarded() {
        if (Guards.guardedByBranch(receiver, (test, truth) -> proves(test, truth, true))) {
            return true;
        }
        Node scope = Nodes.enclosingCallable(receiver).orElse(null);
        for (Node node = receiver; node != null && node != scope; node = node.getParentNode().orElse(null)) {
            if (!(node instanceof Statement usage) || !(node.getParentNode().orElse(null) instanceof BlockStmt block)) {
                continue;
            }
            for (Statement earlier : block.getStatements()) {
                if (earlier == usage) {
                    break;
                }
                if (earlier instanceof ExpressionStmt action && action.getExpression() instanceof MethodCallExpr call
                        && validates(call, 0) && unchanged(call)) {
                    return true;
                }
                if (earlier instanceof IfStmt branch && replacement(branch) && unchanged(branch)) {
                    return true;
                }
            }
        }
        return false;
    }

    public boolean validates(MethodCallExpr call, int depth) {
        if (depth >= 3 || call.getArguments().isEmpty()) {
            return false;
        }
        List<MethodDeclaration> targets = graph.targetsOf(call);
        if (targets.size() != 1 || targets.getFirst().getBody().isEmpty()) {
            return false;
        }
        MethodDeclaration method = targets.getFirst();
        for (int i = 0; i < Math.min(call.getArguments().size(), method.getParameters().size()); i++) {
            Parameter parameter = method.getParameter(i);
            if (!matches(call.getArgument(i), 0) || ConstantValues.isReassigned(parameter)) {
                continue;
            }
            PropertyGuards nested = new PropertyGuards(parameter, path, graph);
            for (Statement statement : method.getBody().get().getStatements()) {
                if (statement instanceof IfStmt branch && branch.getElseStmt().isEmpty()
                        && PageBounds.throwsError(branch.getThenStmt())) {
                    if (Guards.implies(branch.getCondition(), false, (test, truth) -> nested.proves(test, truth, false))) {
                        return true;
                    }
                } else if (statement instanceof ExpressionStmt action && action.getExpression() instanceof MethodCallExpr next) {
                    if (nested.validates(next, depth + 1)) {
                        return true;
                    }
                } else {
                    break;
                }
            }
        }
        return false;
    }

    public boolean proves(Expression test, boolean truth, boolean stable) {
        return test instanceof BinaryExpr comparison && PageBounds.bounds(comparison, truth, this::matches)
                && (!stable || unchanged(test));
    }

    public boolean replacement(IfStmt branch) {
        if (branch.getElseStmt().isPresent() || !Guards.implies(branch.getCondition(), false,
                (test, truth) -> proves(test, truth, false))) {
            return false;
        }
        Statement action = branch.getThenStmt();
        if (action instanceof BlockStmt block && block.getStatements().size() == 1) {
            action = block.getStatement(0);
        }
        if (!(action instanceof ExpressionStmt statement)) {
            return false;
        }
        if (statement.getExpression() instanceof AssignExpr assignment) {
            return assignment.getOperator() == AssignExpr.Operator.ASSIGN && matches(assignment.getTarget())
                    && PageBounds.cap(assignment.getValue());
        }
        return statement.getExpression() instanceof MethodCallExpr call && setter(call)
                && PageBounds.cap(call.getArgument(0));
    }

    public boolean matches(Expression input) {
        return matches(input, path.size());
    }

    public boolean matches(Expression input, int count) {
        Expression current = input;
        for (int i = count - 1; i >= 0; i--) {
            current = LocalTypes.initialExpression(current);
            String name = path.get(i);
            if (current instanceof FieldAccessExpr field && field.getNameAsString().equals(name)) {
                current = field.getScope();
            } else if (current instanceof MethodCallExpr getter && getter.getArguments().isEmpty()
                    && getter.getScope().isPresent()
                    && name.equals(PropertyAccess.readProperty(getter).orElse(getter.getNameAsString()))) {
                current = getter.getScope().get();
            } else {
                return false;
            }
        }
        return receiver instanceof Expression value ? PageBounds.same(current, value)
                : LocalTypes.aliasRoot(current).orElse(null) == receiver;
    }

    public boolean setter(MethodCallExpr call) {
        if (call.getScope().isEmpty()) {
            return false;
        }
        for (int i = 0; i < path.size(); i++) {
            if (PropertyProjection.setter(call, path.get(i)) && matches(call.getScope().get(), i)) {
                return true;
            }
        }
        return false;
    }

    public boolean unchanged(Node after) {
        Node scope = Nodes.enclosingCallable(receiver).orElse(null);
        return scope != null && receiver instanceof Expression value && PageBounds.unchanged(value, after, receiver)
                && scope.findFirst(AssignExpr.class, change -> Evidence.between(after, change, receiver)
                && matches(change.getTarget())).isEmpty()
                && scope.findFirst(MethodCallExpr.class, call -> Evidence.between(after, call, receiver)
                && setter(call)).isEmpty();
    }
}
