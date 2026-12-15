package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.ForStmt;

import java.util.Optional;

/** Проверка i <= a.length разрешает ровно одно лишнее значение индекса. */
public record InclusiveArrayBound(Node array, Node index) {
    public static boolean permitsEnd(ArrayAccessExpr access) {
        Expression subscript = Nodes.unwrap(access.getIndex());
        if (!subscript.isNameExpr()) {
            return false;
        }
        Node index = LocalTypes.findDeclaration(subscript).orElse(null);
        Node array = LocalTypes.findDeclaration(access.getName()).orElse(null);
        if (!stable(array) || !local(index)) {
            return false;
        }
        InclusiveArrayBound bound = new InclusiveArrayBound(array, index);
        return Guards.isProven(access, bound::inclusive, call -> false)
                && !Guards.isProven(access, bound::excludesEnd, call -> false)
                && bound.unchangedIndex(access);
    }

    public static boolean local(Node node) {
        return node instanceof Parameter || node instanceof VariableDeclarator variable
                && variable.getParentNode().filter(FieldDeclaration.class::isInstance).isEmpty();
    }

    public static boolean stable(Node node) {
        return local(node) ? !ConstantValues.isReassigned(node)
                : node instanceof VariableDeclarator field
                && field.getParentNode().orElse(null) instanceof FieldDeclaration declaration && declaration.isFinal();
    }

    public boolean unchangedIndex(ArrayAccessExpr access) {
        if (!ConstantValues.isReassigned(index)) {
            return true;
        }
        // Инкремент счётчика в заголовке выполняется до следующей проверки условия.
        Optional<ForStmt> enclosing = access.findAncestor(ForStmt.class);
        if (enclosing.isEmpty() || !Nodes.isInside(index, enclosing.get())) {
            return false;
        }
        ForStmt loop = enclosing.get();
        return loop.getUpdate().size() == 1 && loop.getUpdate().get(0) instanceof UnaryExpr update
                && (update.getOperator() == UnaryExpr.Operator.POSTFIX_INCREMENT
                || update.getOperator() == UnaryExpr.Operator.PREFIX_INCREMENT)
                && sameIndex(update.getExpression())
                && loop.getBody().findAll(AssignExpr.class).stream().noneMatch(write -> sameIndex(write.getTarget()))
                && loop.getBody().findAll(UnaryExpr.class).stream().noneMatch(change ->
                switch (change.getOperator()) {
                    case POSTFIX_INCREMENT, PREFIX_INCREMENT, POSTFIX_DECREMENT, PREFIX_DECREMENT ->
                            sameIndex(change.getExpression());
                    default -> false;
                });
    }

    public boolean inclusive(Expression test, boolean truth) {
        if (!(test instanceof BinaryExpr comparison)) {
            return false;
        }
        return switch (comparison.getOperator()) {
            case LESS_EQUALS -> truth && operands(comparison.getLeft(), comparison.getRight());
            case GREATER_EQUALS -> truth && operands(comparison.getRight(), comparison.getLeft());
            case GREATER -> !truth && operands(comparison.getLeft(), comparison.getRight());
            case LESS -> !truth && operands(comparison.getRight(), comparison.getLeft());
            default -> false;
        };
    }

    public boolean excludesEnd(Expression test, boolean truth) {
        if (!(test instanceof BinaryExpr comparison)) {
            return false;
        }
        if (inclusiveWithOffset(comparison, truth)) {
            return true;
        }
        boolean excludes = switch (comparison.getOperator()) {
            case LESS, GREATER, NOT_EQUALS -> truth;
            case LESS_EQUALS, GREATER_EQUALS, EQUALS -> !truth;
            default -> false;
        };
        return excludes && (operands(comparison.getLeft(), comparison.getRight())
                || operands(comparison.getRight(), comparison.getLeft()));
    }

    public boolean inclusiveWithOffset(BinaryExpr comparison, boolean truth) {
        Expression left = Nodes.unwrap(comparison.getLeft());
        Expression right = Nodes.unwrap(comparison.getRight());
        return switch (comparison.getOperator()) {
            case LESS, LESS_EQUALS -> truth ? belowEnd(left, right) : belowEnd(right, left);
            case GREATER, GREATER_EQUALS -> truth ? belowEnd(right, left) : belowEnd(left, right);
            default -> false;
        };
    }

    public boolean belowEnd(Expression left, Expression right) {
        // i <= a.length - 1 или i + 1 <= a.length исключают ровно пограничное значение.
        return right instanceof BinaryExpr difference && difference.getOperator() == BinaryExpr.Operator.MINUS
                && positive(difference.getRight())
                && operands(left, difference.getLeft())
                || left instanceof BinaryExpr sum && sum.getOperator() == BinaryExpr.Operator.PLUS
                && positive(sum.getRight())
                && operands(sum.getLeft(), right);
    }

    public boolean positive(Expression value) {
        return value.isIntegerLiteralExpr() && value.asIntegerLiteralExpr().asNumber().intValue() > 0;
    }

    public boolean sameIndex(Expression value) {
        return LocalTypes.findDeclaration(value).orElse(null) == index;
    }

    public boolean operands(Expression subscript, Expression limit) {
        if (!sameIndex(subscript)) {
            return false;
        }
        Expression length = LocalTypes.stableLocal(limit).flatMap(VariableDeclarator::getInitializer)
                .map(Nodes::unwrap).orElse(Nodes.unwrap(limit));
        return length instanceof FieldAccessExpr field && field.getNameAsString().equals("length")
                && LocalTypes.findDeclaration(field.getScope()).orElse(null) == array;
    }
}
