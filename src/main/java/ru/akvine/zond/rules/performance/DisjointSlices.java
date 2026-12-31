package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.ForStmt;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LinearSources;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.Nodes;

/** Страницы [i, min(i + width, size)) при шаге width за один проход читают каждый элемент лишь однажды. */
public final class DisjointSlices {
    private DisjointSlices() {
    }

    public static boolean once(MethodCallExpr slice, Node use, Node source) {
        int position = slice.getNameAsString().equals("subList") ? 0 : 1;
        if (slice.getArguments().size() != position + 2
                || !(Loops.enclosingIteration(use).orElse(null) instanceof ForStmt loop)
                || !Nodes.isInside(slice, loop.getBody()) || loop.getUpdate().size() != 1
                || loop.getInitialization().size() != 1
                || !(loop.getInitialization().get(0) instanceof VariableDeclarationExpr declaration)
                || declaration.getVariables().size() != 1) {
            return false;
        }
        VariableDeclarator counter = declaration.getVariable(0);
        if (!counter(counter, slice.getArgument(position)) || changed(counter, loop.getBody())) {
            return false;
        }
        Expression stride = advance(loop.getUpdate().get(0), counter);
        return stride != null && noOverlap(counter, stride, slice.getArgument(position + 1))
                && LinearSources.repeatedDeclaration(loop, source).isEmpty();
    }

    public static boolean counter(VariableDeclarator counter, Expression value) {
        return LocalTypes.aliasRoot(value).orElse(null) == counter;
    }

    public static boolean changed(VariableDeclarator counter, Node body) {
        return body.findFirst(AssignExpr.class, assignment -> counter(counter, assignment.getTarget())).isPresent()
                || body.findFirst(UnaryExpr.class, unary -> switch (unary.getOperator()) {
                    case POSTFIX_INCREMENT, POSTFIX_DECREMENT, PREFIX_INCREMENT, PREFIX_DECREMENT ->
                            counter(counter, unary.getExpression());
                    default -> false;
                }).isPresent();
    }

    public static Expression advance(Expression update, VariableDeclarator counter) {
        if (!(Nodes.unwrap(update) instanceof AssignExpr assignment) || !counter(counter, assignment.getTarget())) {
            return null;
        }
        return switch (assignment.getOperator()) {
            case PLUS -> assignment.getValue();
            case ASSIGN -> width(assignment.getValue(), counter);
            default -> null;
        };
    }

    public static Expression width(Expression expression, VariableDeclarator counter) {
        if (!(LocalTypes.initialExpression(expression) instanceof BinaryExpr sum)
                || sum.getOperator() != BinaryExpr.Operator.PLUS) {
            return null;
        }
        if (counter(counter, sum.getLeft())) {
            return sum.getRight();
        }
        return counter(counter, sum.getRight()) ? sum.getLeft() : null;
    }

    public static boolean noOverlap(VariableDeclarator counter, Expression stride, Expression upper) {
        Expression end = LocalTypes.initialExpression(upper);
        if (end instanceof MethodCallExpr call && call.getNameAsString().equals("min")
                && call.getArguments().size() == 2 && (LibrarySymbols.on(call, "java.lang.Math")
                || LibrarySymbols.on(call, "java.lang.Integer"))) {
            return fits(stride, width(call.getArgument(0), counter)) || fits(stride, width(call.getArgument(1), counter));
        }
        return fits(stride, width(end, counter));
    }

    public static boolean fits(Expression stride, Expression width) {
        if (width == null) {
            return false;
        }
        long step = IterationBounds.nonNegative(stride);
        long bound = IterationBounds.nonNegative(width);
        if (step >= 0 && bound >= 0) {
            return step > 0 && bound <= step;
        }
        Node declared = LocalTypes.aliasRoot(stride).orElse(null);
        if (declared == null || LocalTypes.aliasRoot(width).orElse(null) != declared) {
            return false;
        }
        if (declared.getParentNode().orElse(null) instanceof FieldDeclaration field) {
            return field.isFinal() && field.getElementType().isPrimitiveType();
        }
        return !ConstantValues.isReassigned(declared);
    }
}
