package ru.akvine.zond.rules.support.concurrent;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.TestClasses;
import ru.akvine.zond.rules.support.ValueOrigins;

import java.util.Set;

public final class FutureResults {
    private static final Set<String> FUTURES = Set.of("Future", "CompletableFuture", "FutureTask", "ScheduledFuture",
            "ForkJoinTask", "RunnableFuture");
    private static final String JDK = "java.util.concurrent.";

    private FutureResults() {
    }

    public static void inspect(Review scan) {
        scan.calls("resultNow", "exceptionNow").filter(call -> call.getArguments().isEmpty()
                        && call.getScope().isPresent() && !TestClasses.isInside(call) && !TaskState.handled(call))
                .forEach(call -> Evidence.method(call).filter(owner -> !ConstantValues.isUnreachable(call, owner))
                        .ifPresent(owner -> inspect(scan, call, owner)));
    }

    private static void inspect(Review scan, MethodCallExpr use, MethodDeclaration method) {
        Expression task = use.getScope().orElseThrow();
        ValueOrigins values = new ValueOrigins(method);
        Expression source = values.source(task);
        boolean result = Evidence.named(use, "resultNow");
        TaskState state = new TaskState(task, values);
        if (!jdk(task, source) || state.proven(use, result ? "SUCCESS" : "FAILED")) {
            return;
        }
        boolean done = state.checked(use, "isDone", true);
        if (result && (done && state.checked(use, "isCompletedExceptionally", false)
                || afterSuccess(use, state) || successfulWaitBefore(use, state, method))) {
            return;
        }
        if (source instanceof MethodCallExpr start) {
            if (Evidence.named(start, "completedFuture", "failedFuture")) {
                if (result == Evidence.named(start, "completedFuture")) {
                    return;
                }
            } else if (!done && !Evidence.named(start, "submit", "schedule", "supplyAsync", "runAsync", "allOf",
                    "anyOf", "thenApply", "thenApplyAsync", "thenCompose", "thenComposeAsync", "handle",
                    "handleAsync", "whenComplete", "whenCompleteAsync", "thenAccept", "thenAcceptAsync")) {
                return;
            }
        } else if (source instanceof ObjectCreationExpr creation && FUTURES.contains(creation.getType().getNameAsString())) {
            boolean completed = Evidence.inside(method).anyMatch(call -> Evidence.before(call, use) && state.matches(call)
                    && (result ? Evidence.named(call, "complete", "obtrudeValue")
                    : Evidence.named(call, "completeExceptionally", "obtrudeException"))
                    && !Branches.guardedBeforeOnNormalPath(call, use));
            if (completed || done && Evidence.inside(method).noneMatch(call -> Evidence.before(call, use)
                    && state.matches(call) && Evidence.named(call, "cancel", "complete", "completeExceptionally",
                    "obtrudeValue", "obtrudeException", "completeAsync", "run"))) {
                return;
            }
        } else if (!done && !state.proven(use, result ? "FAILED" : "SUCCESS")
                && !state.proven(use, "CANCELLED") && !state.proven(use, "RUNNING")) {
            return;
        }
        String needed = result ? "SUCCESS" : "FAILED";
        scan.report(use, use.getNameAsString() + "() требует состояния " + needed
                + ". Проверьте state() или обработайте завершение задачи. Одного isDone() недостаточно");
    }

    private static boolean jdk(Expression task, Expression source) {
        String declared = LocalTypes.typeOf(task).orElse("");
        if (FUTURES.contains(declared)) {
            return LibraryTypes.compatible(task, declared, JDK + declared);
        }
        if (source instanceof ObjectCreationExpr creation) {
            String type = creation.getType().getNameAsString();
            return FUTURES.contains(type) && LibraryTypes.compatible(creation, type, JDK + type);
        }
        if (!(source instanceof MethodCallExpr start)) {
            return false;
        }
        return Evidence.receiver(start).equals("CompletableFuture")
                && start.getScope().filter(scope -> LibraryTypes.compatible(scope, "CompletableFuture",
                        JDK + "CompletableFuture")).isPresent()
                || Evidence.named(start, "submit") && Set.of("ExecutorService", "ThreadPoolExecutor",
                "ScheduledExecutorService", "ForkJoinPool").contains(Evidence.receiverType(start));
    }

    /** Обычное продолжение allOf запускается только при успешном завершении каждого участника. */
    public static boolean afterSuccess(MethodCallExpr use, TaskState task) {
        LambdaExpr callback = use.findAncestor(LambdaExpr.class).orElse(null);
        if (callback == null || !(callback.getParentNode().orElse(null) instanceof MethodCallExpr stage)
                || !Evidence.named(stage, "thenApply", "thenApplyAsync", "thenRun", "thenRunAsync", "thenAccept",
                "thenAcceptAsync", "thenCompose", "thenComposeAsync")) {
            return false;
        }
        return stage.getScope().filter(scope -> provesAll(scope, task)).isPresent();
    }

    public static boolean successfulWaitBefore(MethodCallExpr use, TaskState task, Node method) {
        return method.findAll(MethodCallExpr.class).stream().anyMatch(wait ->
                Evidence.named(wait, "get", "join") && Evidence.before(wait, use)
                        && (wait.getArguments().isEmpty() || wait.getArguments().size() == 2)
                        && !Branches.isConditionalBefore(wait, use)
                        && !Nodes.isInNestedScope(wait, method)
                        && wait.getScope().filter(scope -> provesAll(scope, task)).isPresent());
    }

    private static boolean provesAll(Expression scope, TaskState task) {
        if (task.values().same(scope, task.task())) {
            return true;
        }
        return task.values().source(scope) instanceof MethodCallExpr combined
                && Evidence.named(combined, "allOf") && Set.of("CompletableFuture", JDK + "CompletableFuture")
                .contains(Evidence.receiver(combined)) && combined.getArguments().stream()
                .anyMatch(argument -> task.values().same(argument, task.task()));
    }
}
