package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.ConfiguredLimit;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.PageBounds;
import ru.akvine.zond.rules.support.PropertyGuards;

import java.util.List;
import java.util.Set;

/** Проверка длины бывает в отдельном валидаторе, который получает весь DTO либо одно из его полей. */
public final class InListValidation {
    private static final Set<String> INSERTS = Set.of("add", "addAll", "offer", "addFirst", "addLast", "push");
    private static final int MAX_DEPTH = 6;
    private int remaining = 96;

    public boolean guarded(Expression value, List<String> path, CallGraph graph) {
        PropertyGuards property = new PropertyGuards(value, path, graph);
        Node scope = Nodes.enclosingCallable(value).orElse(null);
        if (scope == null) {
            return false;
        }
        if (Guards.guardedByBranch(value, (test, truth) ->
                proves(property, test, truth) && stable(property, scope, test, value))) {
            return true;
        }
        for (Node node = value; node != null && node != scope; node = node.getParentNode().orElse(null)) {
            if (!(node instanceof Statement usage) || !(node.getParentNode().orElse(null) instanceof BlockStmt block)) {
                continue;
            }
            int position = block.getStatements().size() - 1;
            while (position >= 0 && block.getStatement(position) != usage) {
                position--;
            }
            for (int i = position - 1; i >= 0 && remaining > 0; i--) {
                Statement earlier = block.getStatement(i);
                if (earlier instanceof ExpressionStmt action && action.getExpression() instanceof MethodCallExpr call
                        && validates(property, call, 0) && stable(property, scope, call, value)) {
                    return true;
                }
            }
        }
        return false;
    }

    public boolean validates(PropertyGuards property, MethodCallExpr call, int depth) {
        if (depth >= MAX_DEPTH || call.getArguments().isEmpty() || --remaining < 0) {
            return false;
        }
        for (int i = 0; i < call.getArguments().size(); i++) {
            for (int count = property.path().size(); count >= 0; count--) {
                if (!property.matches(call.getArgument(i), count)) {
                    continue;
                }
                List<MethodDeclaration> targets = property.graph().targetsOf(call);
                if (targets.size() != 1 || targets.getFirst().getBody().isEmpty()) {
                    return false;
                }
                MethodDeclaration method = targets.getFirst();
                if (i >= method.getParameters().size()) {
                    return false;
                }
                Parameter parameter = method.getParameter(i);
                if (ConstantValues.isReassigned(parameter)) {
                    continue;
                }
                List<String> path = property.path().subList(count, property.path().size());
                PropertyGuards nested = new PropertyGuards(parameter, path, property.graph());
                if (enforces(nested, method.getBody().get(), depth + 1)) {
                    return true;
                }
                break;
            }
        }
        return false;
    }

    public boolean enforces(PropertyGuards property, Statement body, int depth) {
        if (depth >= MAX_DEPTH) {
            return false;
        }
        boolean checked = false;
        List<Statement> statements = body instanceof BlockStmt block ? block.getStatements() : List.of(body);
        for (Statement statement : statements) {
            if (--remaining < 0) {
                return false;
            }
            if (statement.isReturnStmt()) {
                return checked;
            }
            if (checked && changed(property, statement, null, null)) {
                checked = false;
            }
            if (statement instanceof IfStmt branch && branch.getElseStmt().isEmpty()) {
                boolean upper = Guards.implies(branch.getCondition(), false,
                        (test, truth) -> proves(property, test, truth));
                if (PageBounds.throwsError(branch.getThenStmt())) {
                    checked |= upper;
                } else if (upper && enforces(property, branch.getThenStmt(), depth + 1)) {
                    checked = true;
                } else if (branch.getThenStmt().findFirst(ReturnStmt.class).isPresent()) {
                    return false;
                }
            } else if (statement instanceof ExpressionStmt action) {
                if (action.getExpression() instanceof MethodCallExpr call
                        && (clears(property, call) || validates(property, call, depth))) {
                    checked = true;
                }
            } else {
                return false;
            }
        }
        return checked;
    }

    public static boolean clears(PropertyGuards property, MethodCallExpr call) {
        return call.getArguments().isEmpty() && call.getNameAsString().equals("clear")
                && call.getScope().filter(property::matches).isPresent();
    }

    public static boolean proves(PropertyGuards property, Expression test, boolean truth) {
        if (test instanceof MethodCallExpr call) {
            if (call.getArguments().isEmpty()) {
                return truth && call.getNameAsString().equals("isEmpty") && call.getScope().filter(property::matches).isPresent();
            }
            return call.getArguments().size() == 1 && call.getNameAsString().equals(truth ? "isEmpty" : "isNotEmpty")
                    && property.matches(call.getArgument(0)) && (LibrarySymbols.on(call, "org.springframework.util.CollectionUtils")
                    || LibrarySymbols.on(call, "org.apache.commons.collections4.CollectionUtils")
                    || LibrarySymbols.on(call, "org.apache.commons.collections.CollectionUtils"));
        }
        if (!(test instanceof BinaryExpr comparison)) {
            return false;
        }
        if (comparison.getOperator() == (truth ? BinaryExpr.Operator.EQUALS : BinaryExpr.Operator.NOT_EQUALS)
                && (comparison.getLeft().isNullLiteralExpr() && property.matches(comparison.getRight())
                || comparison.getRight().isNullLiteralExpr() && property.matches(comparison.getLeft()))) {
            return true;
        }
        return PageBounds.bounds(comparison, truth, part -> {
            Expression value = LocalTypes.initialExpression(part);
            if (value instanceof MethodCallExpr size && size.getArguments().isEmpty()
                    && size.getNameAsString().equals("size")) {
                return size.getScope().filter(property::matches).isPresent();
            }
            return value.isFieldAccessExpr() && value.asFieldAccessExpr().getNameAsString().equals("length")
                    && property.matches(value.asFieldAccessExpr().getScope());
        }, limit -> ConfiguredLimit.cap(limit, property.graph()));
    }

    public static boolean stable(PropertyGuards property, Node scope, Node after, Expression use) {
        return property.unchanged(after) && !changed(property, scope, after, use);
    }

    public static boolean changed(PropertyGuards property, Node scope, Node after, Node use) {
        if (scope.findFirst(AssignExpr.class, write -> (after == null || Evidence.between(after, write, use))
                && property.matches(write.getTarget())).isPresent()) {
            return true;
        }
        return scope.findFirst(MethodCallExpr.class, call -> (after == null || Evidence.between(after, call, use))
                && (property.setter(call) || INSERTS.contains(call.getNameAsString())
                && call.getScope().filter(property::matches).isPresent())).isPresent();
    }
}
