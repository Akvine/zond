package ru.akvine.zond.rules.support.concurrent;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.List;
import java.util.Set;

/** Тождество задачи и её фактического запуска. Отмена результата не откатывает уже выполненную запись. */
public final class FutureTasks {
    private static final Set<String> STOPS = Set.of("cancel", "completeExceptionally", "obtrudeException");
    private static final Set<String> OBSERVATIONS = Set.of(
            "debug", "trace", "warn", "log", "info", "error", "println", "print", "format", "toString",
            "identityHashCode", "hash", "hashCode", "contains", "equals", "valueOf", "requireNonNull", "isNull");

    private FutureTasks() {
    }

    public static boolean same(Expression first, Expression second) {
        Expression left = Nodes.unwrap(first);
        Expression right = Nodes.unwrap(second);
        if (left == right) {
            return true;
        }
        Node declared = LocalTypes.aliasRoot(left).orElse(null);
        if (declared != null) {
            return declared == LocalTypes.aliasRoot(right).orElse(null);
        }
        if (left.isMethodCallExpr() || left.isObjectCreationExpr()) {
            return false;
        }
        return Evidence.same(left, right);
    }

    public static MethodCallExpr started(Expression task) {
        Expression source = LocalTypes.initialExpression(task);
        for (int step = 0; step < 8 && source instanceof MethodCallExpr call; step++) {
            if (Evidence.named(call, "submit") && Evidence.asyncCall(call) || completable(call)) {
                return call;
            }
            if (!Evidence.named(call, "orTimeout", "completeOnTimeout", "toCompletableFuture", "copy",
                    "exceptionally", "handle", "whenComplete", "thenApply", "thenAccept", "thenRun")
                    || call.getScope().isEmpty()) {
                return null;
            }
            source = LocalTypes.initialExpression(call.getScope().get());
        }
        return null;
    }

    public static boolean completable(MethodCallExpr call) {
        return call != null && Evidence.named(call, "supplyAsync", "runAsync") && FutureInputs.factory(call);
    }

    public static boolean noWork(Expression task, MethodCallExpr wait) {
        if (CompletionGroups.at(task, wait) == CompletionGroups.State.DONE) {
            return true;
        }
        Expression current = LocalTypes.initialExpression(task);
        for (int step = 0; step < 8 && current instanceof MethodCallExpr call; step++) {
            if (Evidence.named(call, "anyOf", "allOf") && FutureInputs.factory(call)) {
                return FutureInputs.arguments(call).filter(List::isEmpty).isPresent();
            }
            if (!Evidence.named(call, "orTimeout", "completeOnTimeout", "copy") || call.getScope().isEmpty()) {
                break;
            }
            current = LocalTypes.initialExpression(call.getScope().get());
        }
        return false;
    }

    public static boolean handled(Node block, Expression task) {
        return block.findFirst(MethodCallExpr.class, call -> !Nodes.isInNestedScope(call, block)
                && !ConstantValues.isUnreachable(call, block) && handles(call, task)).isPresent();
    }

    private static boolean handles(MethodCallExpr call, Expression task) {
        String method = call.getNameAsString();
        if (STOPS.contains(method)) {
            return call.getScope().filter(receiver -> same(receiver, task)).isPresent();
        }
        if (method.equals("shutdownNow")) {
            MethodCallExpr source = started(task);
            if (source == null) {
                return true;
            }
            Expression pool = completable(source) ? source.getArguments().size() == 2 ? source.getArgument(1) : null
                    : source.getScope().orElse(null);
            return pool != null && call.getScope().filter(receiver -> same(receiver, pool)).isPresent();
        }
        if (Evidence.named(call, "cancelAll", "interrupt", "destroy", "destroyForcibly", "abort")) {
            return true;
        }
        return !OBSERVATIONS.contains(method) && call.getArguments().stream().anyMatch(value -> same(value, task));
    }
}
