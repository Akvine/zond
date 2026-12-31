package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;

import java.util.Set;

/** Верхняя граница размера на данном пути. После расширения коллекции прежняя проверка уже не действует. */
public final class GuardedSize {
    private static final Set<String> PRESERVING = Set.of("stream", "parallelStream", "sorted", "filter", "peek",
            "map", "mapToObj", "mapToInt", "mapToLong", "mapToDouble", "parallel", "sequential", "boxed",
            "skip", "limit", "takeWhile", "dropWhile", "distinct", "unordered", "keySet", "values", "entrySet",
            "subList", "reversed");
    private static final Set<String> MAY_GROW = Set.of("add", "addAll", "addFirst", "addLast", "offer",
            "offerFirst", "offerLast", "push", "put", "putAll", "putIfAbsent", "merge", "compute",
            "computeIfAbsent", "putFirst", "putLast", "putIfMissing");

    private GuardedSize() {
    }

    public static boolean smallSource(Expression source, Node usage) {
        return sourceAtMost(source, usage, IterationBounds.SMALL_INPUT);
    }

    /** Одна запись исключает N+1, но две записи уже допускают повторный запрос. */
    public static boolean sourceAtMost(Expression source, Node usage, long maximum) {
        Expression current = Nodes.unwrap(source);
        for (int step = 0; step < 24; step++) {
            Node target = LocalTypes.aliasRoot(current).orElse(null);
            if (target != null && atMost(target, usage, maximum)) {
                return true;
            }
            if (!(LocalTypes.initialExpression(current) instanceof MethodCallExpr call)
                    || !PRESERVING.contains(call.getNameAsString()) || call.getScope().isEmpty()) {
                return false;
            }
            current = Nodes.unwrap(call.getScope().orElseThrow());
        }
        return false;
    }

    public static boolean small(Node target, Node usage) {
        return atMost(target, usage, IterationBounds.SMALL_INPUT);
    }

    public static boolean atMost(Node target, Node usage, long limit) {
        return Guards.guardedByBranch(usage, (condition, truth) -> {
            Expression measured = measurement(condition, truth, limit);
            if (measured == null) {
                return false;
            }
            Expression receiver = receiver(measured);
            return receiver != null && LocalTypes.aliasRoot(receiver).orElse(null) == target
                    && unchanged(target, measured, usage);
        });
    }

    public static Expression measurement(Expression condition, boolean truth) {
        return measurement(condition, truth, IterationBounds.SMALL_INPUT);
    }

    public static Expression measurement(Expression condition, boolean truth, long limit) {
        if (truth && condition instanceof MethodCallExpr check && check.getNameAsString().equals("isEmpty")
                && check.getArguments().isEmpty()) {
            return check;
        }
        if (!(condition instanceof BinaryExpr test)) {
            return null;
        }
        BinaryExpr.Operator operator = test.getOperator();
        boolean equality = operator == BinaryExpr.Operator.EQUALS && truth
                || operator == BinaryExpr.Operator.NOT_EQUALS && !truth;
        boolean less = operator == BinaryExpr.Operator.LESS || operator == BinaryExpr.Operator.LESS_EQUALS;
        boolean greater = operator == BinaryExpr.Operator.GREATER || operator == BinaryExpr.Operator.GREATER_EQUALS;
        if (!equality && !less && !greater) {
            return null;
        }
        boolean strict = !equality && (operator == BinaryExpr.Operator.LESS || operator == BinaryExpr.Operator.GREATER) == truth;
        if (equality || less == truth) {
            Expression measured = bounded(test.getLeft(), test.getRight(), strict, limit);
            if (measured != null) {
                return measured;
            }
        }
        return equality || greater == truth ? bounded(test.getRight(), test.getLeft(), strict, limit) : null;
    }

    public static Expression bounded(Expression subject, Expression bound, boolean strict) {
        return bounded(subject, bound, strict, IterationBounds.SMALL_INPUT);
    }

    public static Expression bounded(Expression subject, Expression bound, boolean strict, long limit) {
        Expression value = LocalTypes.initialExpression(subject);
        if (receiver(value) == null) {
            return null;
        }
        long maximum = IterationBounds.nonNegative(bound);
        if (maximum < 0 || (strict ? maximum - 1 : maximum) > limit) {
            return null;
        }
        return value;
    }

    public static Expression receiver(Expression measurement) {
        if (measurement instanceof MethodCallExpr call && call.getArguments().isEmpty()
                && (call.getNameAsString().equals("size") || call.getNameAsString().equals("isEmpty"))) {
            return call.getScope().orElse(null);
        }
        if (measurement instanceof FieldAccessExpr access && access.getNameAsString().equals("length")) {
            return access.getScope();
        }
        return null;
    }

    public static boolean unchanged(Node target, Expression measurement, Node usage) {
        Node scope = Nodes.localBindingScope(usage).orElse(null);
        if (scope == null || !Nodes.isInside(measurement, scope)) {
            return false;
        }
        Node loop = Nodes.enclosingLoop(usage).orElse(null);
        if (scope.findFirst(AssignExpr.class, write -> intervenes(write, measurement, usage, loop)
                && LocalTypes.findDeclaration(write.getTarget()).orElse(null) == target).isPresent()) {
            return false;
        }
        if (measurement instanceof FieldAccessExpr) {
            return true;
        }
        return scope.findFirst(MethodCallExpr.class, call -> intervenes(call, measurement, usage, loop)
                && grows(call, target)).isEmpty();
    }

    public static boolean intervenes(Node action, Node measurement, Node usage, Node loop) {
        return action != usage && (Evidence.between(measurement, action, usage)
                || loop != null && Nodes.isInside(action, loop) && !Nodes.isInside(measurement, loop));
    }

    public static boolean grows(MethodCallExpr call, Node target) {
        if (MAY_GROW.contains(call.getNameAsString()) && call.getScope().filter(scope -> backedBy(scope, target)).isPresent()) {
            return true;
        }
        for (Expression argument : call.getArguments()) {
            if (backedBy(argument, target)) {
                return true;
            }
        }
        return false;
    }

    /** Изменяемые представления списка могут расширить и исходный список. */
    public static boolean backedBy(Expression input, Node target) {
        Expression current = input;
        for (int step = 0; step < 8; step++) {
            if (LocalTypes.aliasRoot(current).orElse(null) == target) {
                return true;
            }
            if (!(LocalTypes.initialExpression(current) instanceof MethodCallExpr call)
                    || !Evidence.named(call, "subList", "reversed") || call.getScope().isEmpty()) {
                return false;
            }
            current = call.getScope().get();
        }
        return false;
    }
}
