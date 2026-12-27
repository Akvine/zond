package ru.akvine.zond.rules.support.algorithms;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Set;
import java.util.function.Function;

/** Позиция вставки допустима для add(size, value), но может не быть индексом существующего элемента. */
public final class SearchInsertions {
    private final Function<Expression, MethodCallExpr> search;
    private final Function<NameExpr, Set<Node>> definitions;

    public SearchInsertions(Function<Expression, MethodCallExpr> search, Function<NameExpr, Set<Node>> definitions) {
        this.search = search;
        this.definitions = definitions;
    }

    public boolean unchecked(Expression access, Expression index, Expression container) {
        Expression value = LocalTypes.initialExpression(index);
        MethodCallExpr origin = insertion(value);
        if (origin == null || !SearchInput.same(container, origin.getArgument(0)) || origin.getArguments().size() >= 4
                && !length(origin.getArgument(2), container)) {
            return false;
        }
        SearchInput.Order order = SearchInput.order(origin);
        return !order.found() && !order.inversion()
                && !Guards.guardedByBranch(access, (test, truth) -> belowEnd(test, truth, index, container));
    }

    private MethodCallExpr insertion(Expression value) {
        if (value instanceof ConditionalExpr choice) {
            MethodCallExpr positive = search.apply(choice.getThenExpr());
            if (positive != null && decoded(choice.getElseExpr()) == positive) {
                return positive;
            }
            MethodCallExpr negative = decoded(choice.getThenExpr());
            return negative != null && negative == search.apply(choice.getElseExpr()) ? negative : null;
        }
        if (value instanceof NameExpr name && LocalTypes.findDeclaration(name).isPresent()) {
            Set<Node> sites = definitions.apply(name);
            if (sites.size() != 2) {
                return null;
            }
            MethodCallExpr direct = null;
            MethodCallExpr converted = null;
            for (Node node : sites) {
                if (node instanceof VariableDeclarator initial && initial.getInitializer().isPresent()) {
                    direct = search.apply(initial.getInitializer().get());
                } else if (node instanceof AssignExpr set && set.getOperator() == AssignExpr.Operator.ASSIGN) {
                    MethodCallExpr found = decoded(set.getValue());
                    if (found != null) {
                        converted = found;
                    } else {
                        direct = search.apply(set.getValue());
                    }
                }
            }
            return direct != null && direct == converted ? direct : null;
        }
        return decoded(value);
    }

    private MethodCallExpr decoded(Expression expression) {
        Expression value = Nodes.unwrap(expression);
        if (value instanceof UnaryExpr unary) {
            if (unary.getOperator() == UnaryExpr.Operator.BITWISE_COMPLEMENT) {
                return search.apply(unary.getExpression());
            }
            if (unary.getOperator() == UnaryExpr.Operator.MINUS
                    && Nodes.unwrap(unary.getExpression()) instanceof BinaryExpr plus
                    && plus.getOperator() == BinaryExpr.Operator.PLUS && Long.valueOf(1).equals(SearchInput.literal(plus.getRight()))) {
                return search.apply(plus.getLeft());
            }
        }
        if (value instanceof BinaryExpr difference && difference.getOperator() == BinaryExpr.Operator.MINUS) {
            if (Long.valueOf(-1).equals(SearchInput.literal(difference.getLeft()))) {
                return search.apply(difference.getRight());
            }
            if (Nodes.unwrap(difference.getLeft()) instanceof UnaryExpr minus
                    && minus.getOperator() == UnaryExpr.Operator.MINUS
                    && Long.valueOf(1).equals(SearchInput.literal(difference.getRight()))) {
                return search.apply(minus.getExpression());
            }
        }
        return null;
    }

    private boolean belowEnd(Expression test, boolean truth, Expression index, Expression data) {
        if (!(test instanceof BinaryExpr binary)) {
            return false;
        }
        boolean left = SearchInput.same(binary.getLeft(), index);
        if (!left && !SearchInput.same(binary.getRight(), index)) {
            return false;
        }
        if (!length(left ? binary.getRight() : binary.getLeft(), data)) {
            return false;
        }
        return switch (binary.getOperator()) {
            case NOT_EQUALS -> truth;
            case EQUALS -> !truth;
            case LESS -> left && truth;
            case GREATER -> !left && truth;
            case GREATER_EQUALS -> left && !truth;
            case LESS_EQUALS -> !left && !truth;
            default -> false;
        };
    }

    private boolean length(Expression expression, Expression data) {
        Expression bound = LocalTypes.initialExpression(expression);
        if (bound instanceof FieldAccessExpr field && field.getNameAsString().equals("length")) {
            return SearchInput.same(field.getScope(), data);
        }
        return bound instanceof MethodCallExpr call && call.getNameAsString().equals("size")
                && call.getArguments().isEmpty() && call.getScope().filter(scope -> SearchInput.same(scope, data)).isPresent();
    }
}
