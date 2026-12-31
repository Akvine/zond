package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.ThrowStmt;

import java.util.List;
import java.util.function.Predicate;

/** Только верхняя граница, которая действует в точке создания страницы. */
public final class PageBounds {
    private PageBounds() {
    }

    public static boolean cap(Expression input) {
        long value = IterationBounds.nonNegative(input);
        if (value >= 0) {
            return value < Integer.MAX_VALUE;
        }
        return LocalTypes.findDeclaration(input).flatMap(Node::getParentNode)
                .filter(FieldDeclaration.class::isInstance).map(FieldDeclaration.class::cast)
                .flatMap(field -> Annotations.find(field, "Value"))
                .filter(annotation -> AnnotationOrigin.matches(annotation, "org.springframework.beans.factory.annotation"))
                .isPresent();
    }

    public static boolean limited(Expression value) {
        if (value instanceof MethodCallExpr call && JavaApiTypes.isMath(call)) {
            if (call.getNameAsString().equals("min") && call.getArguments().size() == 2) {
                return cap(call.getArgument(0)) || cap(call.getArgument(1));
            }
            if (call.getNameAsString().equals("clamp") && call.getArguments().size() == 3) {
                return cap(call.getArgument(2));
            }
        }
        if (value instanceof BinaryExpr operation) {
            return switch (operation.getOperator()) {
                case MULTIPLY -> ValueOrigins.number(operation.getLeft()) == 0 || ValueOrigins.number(operation.getRight()) == 0;
                case REMAINDER, BINARY_AND -> cap(operation.getRight());
                default -> false;
            };
        }
        return false;
    }

    public static boolean protectedAt(Expression value, Node site, CallGraph graph) {
        if (limited(value) || Guards.guardedByBranch(site, (test, truth) -> proves(test, truth, value, site))) {
            return true;
        }
        if (!value.isNameExpr() && !value.isMethodCallExpr() && !value.isFieldAccessExpr()) {
            return false;
        }
        Node scope = Nodes.enclosingCallable(site).orElse(null);
        for (Node node = site; node != null && node != scope; node = node.getParentNode().orElse(null)) {
            if (!(node instanceof Statement usage) || !(node.getParentNode().orElse(null) instanceof BlockStmt block)) {
                continue;
            }
            for (Statement earlier : block.getStatements()) {
                if (earlier == usage) {
                    break;
                }
                if (earlier instanceof IfStmt branch && replacement(branch, value, site)) {
                    return true;
                }
                if (earlier instanceof ExpressionStmt action && action.getExpression() instanceof MethodCallExpr check
                        && !ConstantValues.isUnreachable(check, null) && validates(check, value, site, graph)) {
                    return true;
                }
            }
        }
        return false;
    }

    public static boolean validates(MethodCallExpr check, Expression value, Node site, CallGraph graph) {
        if (check.getArguments().isEmpty()) {
            return false;
        }
        if ((Evidence.named(check, "isTrue", "state") && LibrarySymbols.on(check, "org.springframework.util.Assert")
                || Evidence.named(check, "checkArgument", "checkState")
                && LibrarySymbols.on(check, "com.google.common.base.Preconditions"))
                && Guards.implies(check.getArgument(0), true, (test, truth) -> proves(test, truth, value, site))) {
            return true;
        }
        List<MethodDeclaration> targets = graph.targetsOf(check);
        if (targets.size() != 1 || targets.getFirst().getBody().isEmpty()) {
            return false;
        }
        MethodDeclaration method = targets.getFirst();
        for (int i = 0; i < Math.min(check.getArguments().size(), method.getParameters().size()); i++) {
            Expression argument = check.getArgument(i);
            Parameter parameter = method.getParameter(i);
            if (!same(argument, value) || !unchanged(argument, check, site) || ConstantValues.isReassigned(parameter)) {
                continue;
            }
            for (Statement statement : method.getBody().get().getStatements()) {
                if (!(statement instanceof IfStmt branch) || branch.getElseStmt().isPresent()
                        || !throwsError(branch.getThenStmt())) {
                    break;
                }
                if (Guards.implies(branch.getCondition(), false, (test, truth) -> test instanceof BinaryExpr binary
                        && bounds(binary, truth, part -> LocalTypes.findDeclaration(part).orElse(null) == parameter))) {
                    return true;
                }
            }
        }
        return false;
    }

    public static boolean throwsError(Statement statement) {
        if (statement instanceof ThrowStmt) {
            return true;
        }
        if (!(statement instanceof BlockStmt block) || block.getStatements().isEmpty()
                || !block.getStatement(block.getStatements().size() - 1).isThrowStmt()) {
            return false;
        }
        return block.getStatements().stream().allMatch(item -> item.isExpressionStmt() || item.isThrowStmt());
    }

    public static boolean replacement(IfStmt branch, Expression value, Node site) {
        if (branch.getElseStmt().isPresent() || !Guards.implies(branch.getCondition(), false,
                (test, truth) -> test instanceof BinaryExpr comparison
                        && bounds(comparison, truth, part -> sameOnEntry(part, value, branch)))) {
            return false;
        }
        Statement action = branch.getThenStmt();
        if (action instanceof BlockStmt block && block.getStatements().size() == 1) {
            action = block.getStatement(0);
        }
        return action instanceof ExpressionStmt statement && statement.getExpression() instanceof AssignExpr assignment
                && assignment.getOperator() == AssignExpr.Operator.ASSIGN && same(assignment.getTarget(), value)
                && cap(assignment.getValue()) && unchanged(value, branch, site);
    }

    public static boolean sameOnEntry(Expression part, Expression value, IfStmt branch) {
        if (same(part, value)) {
            return true;
        }
        if (!(LocalTypes.findDeclaration(value).orElse(null) instanceof VariableDeclarator local)
                || local.getInitializer().isEmpty()) {
            return false;
        }
        Expression initial = local.getInitializer().get();
        return same(part, initial) && unchanged(value, local, branch) && unchanged(initial, local, branch);
    }

    public static boolean proves(Expression test, boolean truth, Expression value, Node site) {
        return test instanceof BinaryExpr comparison
                && bounds(comparison, truth, part -> same(part, value) && unchanged(part, comparison, site));
    }

    public static boolean bounds(BinaryExpr comparison, boolean truth, Predicate<Expression> matches) {
        return bounds(comparison, truth, matches, PageBounds::cap);
    }

    public static boolean bounds(BinaryExpr comparison, boolean truth, Predicate<Expression> matches,
                                 Predicate<Expression> upperLimit) {
        Expression left = Nodes.unwrap(comparison.getLeft());
        Expression right = Nodes.unwrap(comparison.getRight());
        boolean smaller = matches.test(left) && upperLimit.test(right);
        boolean bigger = matches.test(right) && upperLimit.test(left);
        return switch (comparison.getOperator()) {
            case LESS, LESS_EQUALS -> truth ? smaller : bigger;
            case GREATER, GREATER_EQUALS -> truth ? bigger : smaller;
            case EQUALS -> truth && (smaller || bigger);
            case NOT_EQUALS -> !truth && (smaller || bigger);
            default -> false;
        };
    }

    public static boolean same(Expression left, Expression right) {
        Node source = LocalTypes.aliasRoot(left).orElse(null);
        if (source != null && source == LocalTypes.aliasRoot(right).orElse(null)) {
            return true;
        }
        Expression originalLeft = LocalTypes.initialExpression(left);
        Expression originalRight = LocalTypes.initialExpression(right);
        return originalLeft instanceof MethodCallExpr first && originalRight instanceof MethodCallExpr second
                && first.getArguments().isEmpty() && second.getArguments().isEmpty()
                && first.getNameAsString().equals(second.getNameAsString())
                && first.getScope().isPresent() && second.getScope().isPresent()
                && same(first.getScope().get(), second.getScope().get());
    }

    public static boolean unchanged(Expression value, Node after, Node site) {
        Expression base = value instanceof MethodCallExpr call && call.getScope().isPresent() ? call.getScope().get() : value;
        Node variable = LocalTypes.aliasRoot(base).orElse(null);
        if (variable == null) {
            return false;
        }
        if (base == value && !ConstantValues.isReassigned(variable)) {
            return true;
        }
        Node scope = Nodes.enclosingCallable(site).orElse(null);
        if (scope == null || scope.findFirst(AssignExpr.class, change -> Evidence.between(after, change, site)
                && LocalTypes.findDeclaration(change.getTarget()).orElse(null) == variable).isPresent()) {
            return false;
        }
        return base == value || scope.findFirst(MethodCallExpr.class, call -> Evidence.between(after, call, site)
                && call.getNameAsString().startsWith("set")
                && call.getScope().flatMap(LocalTypes::aliasRoot).orElse(null) == variable).isEmpty();
    }
}
