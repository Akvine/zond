package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.DoStmt;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.IterationUse;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

/** Отслеживает один накопитель по объявлению. Одноимённое поле и локальная переменная независимы. */
public record AccumulatorLoop(Node iteration, Node declaration) {
    private static final int SIZE_LOOKUP_DEPTH = 8;

    public static boolean isKnownEmpty(Expression expression) {
        return IterationBounds.upperBound(expression, SIZE_LOOKUP_DEPTH) == 0;
    }

    public static Optional<AccumulatorLoop> find(Node site, Expression target) {
        Node declaration = LocalTypes.findDeclaration(target).orElse(null);
        if (declaration == null || TestClasses.isInside(site) || Loops.endsIteration(site)) {
            return Optional.empty();
        }
        return CodeContexts.loopOverOuter(site, declaration)
                .filter(loop -> !IterationBounds.isSmallIteration(loop) && !IterationUse.small(site))
                .filter(loop -> !Nodes.isInNestedScope(site, loop) && !ConstantValues.isUnreachable(site, loop))
                .map(loop -> new AccumulatorLoop(loop, declaration))
                .filter(loop -> loop.keepsValue(site) && !loop.hasSizeLimit(site));
    }

    public boolean refersTo(Expression expression) {
        return LocalTypes.findDeclaration(expression).orElse(null) == declaration;
    }

    public boolean isReceiver(MethodCallExpr call) {
        return call.getScope().filter(this::refersTo).isPresent();
    }

    public boolean hasCall(Set<String> names, Predicate<MethodCallExpr> condition) {
        return iteration.findFirst(MethodCallExpr.class, call -> names.contains(call.getNameAsString())
                && !Nodes.isInNestedScope(call, iteration) && !ConstantValues.isUnreachable(call, iteration)
                && condition.test(call)).isPresent();
    }

    public boolean isArrayLength(Expression expression) {
        return Nodes.unwrap(expression) instanceof FieldAccessExpr field
                && field.getNameAsString().equals("length") && refersTo(field.getScope());
    }

    public boolean keepsValue(Node site) {
        return iteration.findFirst(AssignExpr.class, assignment -> assignment != site
                && refersTo(assignment.getTarget()) && !Nodes.isInNestedScope(assignment, iteration)
                && !ConstantValues.isUnreachable(assignment, iteration)).isEmpty();
    }

    public boolean hasSizeLimit(Node site) {
        return Guards.isProven(site, this::limitsSize, call -> false)
                || iteration instanceof DoStmt loop && Guards.implies(loop.getCondition(), true, this::limitsSize);
    }

    // Учитываем только верхнюю границу на пути к вставке. Например, проверка length() > 0 росту не мешает.
    private boolean limitsSize(Expression condition, boolean truth) {
        if (!Nodes.isInside(condition, iteration)) {
            return false;
        }
        if (condition instanceof MethodCallExpr call) {
            return truth && call.getNameAsString().equals("isEmpty") && call.getArguments().isEmpty() && isReceiver(call);
        }
        if (!(condition instanceof BinaryExpr comparison)) {
            return false;
        }
        boolean onLeft = measuresSize(comparison.getLeft());
        if (!onLeft && !measuresSize(comparison.getRight())) {
            return false;
        }
        Expression limit = onLeft ? comparison.getRight() : comparison.getLeft();
        if (IterationBounds.nonNegative(limit) < 0) {
            return false;
        }
        return switch (comparison.getOperator()) {
            case LESS, LESS_EQUALS -> truth == onLeft;
            case GREATER, GREATER_EQUALS -> truth != onLeft;
            case EQUALS -> truth;
            case NOT_EQUALS -> !truth;
            default -> false;
        };
    }

    private boolean measuresSize(Expression value) {
        Expression size = Nodes.unwrap(value);
        if (size.isNameExpr()) {
            Expression initial = LocalTypes.initialExpression(size);
            if (Nodes.isInside(initial, iteration)) {
                size = initial;
            }
        }
        return isArrayLength(size)
                || size instanceof MethodCallExpr call && call.getArguments().isEmpty()
                && (call.getNameAsString().equals("size") || call.getNameAsString().equals("length"))
                && isReceiver(call);
    }
}
