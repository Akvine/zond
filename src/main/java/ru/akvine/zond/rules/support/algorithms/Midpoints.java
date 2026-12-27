package ru.akvine.zond.rules.support.algorithms;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Set;

/** Вид формулы середины определяет и переполнение, и сторону округления при нечётной длине. */
public final class Midpoints {
    private static final Set<String> INTEGERS = Set.of("int", "Integer", "long", "Long");

    public record Bounds(Node low, Node high, boolean inclusive) {
        public boolean lower(Expression value) {
            return LocalTypes.findDeclaration(Nodes.unwrap(value)).orElse(null) == low;
        }

        public boolean upper(Expression value) {
            return LocalTypes.findDeclaration(Nodes.unwrap(value)).orElse(null) == high;
        }
    }

    public record Formula(VariableDeclarator variable, boolean upper, boolean signedSum) {
        public boolean isPosition(Expression expression) {
            return LocalTypes.findDeclaration(Nodes.unwrap(expression)).orElse(null) == variable;
        }
    }

    private Midpoints() {
    }

    public static Bounds bounds(Expression test) {
        return bounds(test, true);
    }

    public static Bounds bounds(Expression test, boolean truth) {
        if (!(Nodes.unwrap(test) instanceof BinaryExpr relation)) {
            return null;
        }
        Expression left = Nodes.unwrap(relation.getLeft());
        Expression right = Nodes.unwrap(relation.getRight());
        if (!left.isNameExpr() || !right.isNameExpr()) {
            return null;
        }
        Node first = LocalTypes.findDeclaration(left).orElse(null);
        Node second = LocalTypes.findDeclaration(right).orElse(null);
        if (first == null || second == null || first == second
                || LocalTypes.declaredType(first).filter(INTEGERS::contains).isEmpty()
                || LocalTypes.declaredType(second).filter(INTEGERS::contains).isEmpty()) {
            return null;
        }
        return switch (relation.getOperator()) {
            case LESS, LESS_EQUALS -> truth
                    ? new Bounds(first, second, relation.getOperator() == BinaryExpr.Operator.LESS_EQUALS)
                    : new Bounds(second, first, relation.getOperator() == BinaryExpr.Operator.LESS);
            case GREATER, GREATER_EQUALS -> truth
                    ? new Bounds(second, first, relation.getOperator() == BinaryExpr.Operator.GREATER_EQUALS)
                    : new Bounds(first, second, relation.getOperator() == BinaryExpr.Operator.GREATER);
            case EQUALS -> truth ? null : new Bounds(first, second, false);
            default -> null;
        };
    }

    public static Formula of(VariableDeclarator middle, Bounds bounds) {
        if (!INTEGERS.contains(LocalTypes.typeName(middle.getType())) || middle.getInitializer().isEmpty()) {
            return null;
        }
        Expression value = Nodes.unwrap(middle.getInitializer().get());
        if (value.isCastExpr()) {
            value = Nodes.unwrap(value.asCastExpr().getExpression());
        }
        if (!(value instanceof BinaryExpr formula)) {
            return null;
        }
        boolean fromLow = formula.getOperator() == BinaryExpr.Operator.PLUS && bounds.lower(formula.getLeft());
        boolean fromHigh = formula.getOperator() == BinaryExpr.Operator.MINUS && bounds.upper(formula.getLeft());
        Expression fraction = fromLow || fromHigh ? Nodes.unwrap(formula.getRight()) : formula;
        if (!(fraction instanceof BinaryExpr half) || !halves(half)) {
            return null;
        }
        Expression numerator = Nodes.unwrap(half.getLeft());
        boolean roundedUp = false;
        if (numerator instanceof BinaryExpr plus && plus.getOperator() == BinaryExpr.Operator.PLUS
                && Long.valueOf(1).equals(SearchInput.literal(plus.getRight()))) {
            roundedUp = true;
            numerator = Nodes.unwrap(plus.getLeft());
        }
        if (!(numerator instanceof BinaryExpr terms)) {
            return null;
        }
        if (fromLow || fromHigh) {
            return terms.getOperator() == BinaryExpr.Operator.MINUS && bounds.upper(terms.getLeft())
                    && bounds.lower(terms.getRight()) ? new Formula(middle, fromHigh != roundedUp, false) : null;
        }
        if (terms.getOperator() != BinaryExpr.Operator.PLUS
                || !(bounds.lower(terms.getLeft()) && bounds.upper(terms.getRight())
                || bounds.lower(terms.getRight()) && bounds.upper(terms.getLeft()))) {
            return null;
        }
        return new Formula(middle, roundedUp, half.getOperator() != BinaryExpr.Operator.UNSIGNED_RIGHT_SHIFT);
    }

    private static boolean halves(BinaryExpr half) {
        return switch (half.getOperator()) {
            case DIVIDE -> Long.valueOf(2).equals(SearchInput.literal(half.getRight()));
            case SIGNED_RIGHT_SHIFT, UNSIGNED_RIGHT_SHIFT ->
                    Long.valueOf(1).equals(SearchInput.literal(half.getRight()));
            default -> false;
        };
    }
}
