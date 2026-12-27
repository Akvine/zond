package ru.akvine.zond.rules.support.concurrent;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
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

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

import static ru.akvine.zond.rules.support.concurrent.PoolSettings.Strategy.DROP_OLDEST;
import static ru.akvine.zond.rules.support.concurrent.PoolSettings.Strategy.OTHER;

/** Сопоставляет отказ с тем же пулом и тем же путём, что и отправку задачи. */
public record ExecutorSubmissions(List<Issue> issues) {
    public enum Kind {
        UNFINISHED, HANDOFF, STOPPED
    }

    public record Issue(Kind kind, Node origin, Node site, String cause) {
    }

    private static final Set<String> TYPES = Set.of("ExecutorService", "ScheduledExecutorService", "ThreadPoolExecutor",
            "ScheduledThreadPoolExecutor", "ForkJoinPool");
    private static final String JDK = "java.util.concurrent.";

    public static void report(Review scan, Kind kind, String detail) {
        ExecutorSubmissions submissions = scan.context().indexes().module(ExecutorSubmissions.class, () -> build(scan));
        submissions.issues().stream().filter(issue -> issue.kind() == kind).forEach(issue ->
                scan.report(issue.site(), issue.cause() + ". " + detail,
                        scan.explainPaths() && issue.origin() != issue.site()
                                ? List.of(scan.step(issue.origin(), issue.cause(), 0),
                                scan.step(issue.site(), "Отправка задачи", 0)) : List.of()));
    }

    private static ExecutorSubmissions build(Review scan) {
        List<Issue> result = new ArrayList<>();
        Set<MethodDeclaration> methods = Collections.newSetFromMap(new IdentityHashMap<>());
        List<MethodDeclaration> owners = scan.calls("submit", "submitCompletable", "invokeAll", "invokeAny", "supplyAsync", "runAsync", "execute",
                "schedule", "scheduleAtFixedRate", "scheduleWithFixedDelay", "thenApplyAsync", "thenRunAsync",
                "thenAcceptAsync", "thenComposeAsync").filter(call -> !TestClasses.isInside(call))
                .flatMap(call -> Evidence.method(call).stream()).filter(methods::add).toList();
        for (MethodDeclaration method : owners) {
            List<MethodCallExpr> calls = method.findAll(MethodCallExpr.class).stream()
                    .filter(call -> Evidence.method(call).orElse(null) == method && !ConstantValues.isUnreachable(call, method))
                    .toList();
            ValueOrigins values = new ValueOrigins(method);
            for (MethodCallExpr call : calls) {
                Expression receiver = executor(call);
                if (receiver != null) {
                    inspect(call, receiver, calls, values, result);
                }
            }
        }
        scan.context().sources().forEach(file -> file.nodesOf(ObjectCreationExpr.class).stream()
                .filter(PoolSettings::supported).filter(creation -> !TestClasses.isInside(creation))
                .forEach(creation -> inspectHandoff(creation, result)));
        return new ExecutorSubmissions(List.copyOf(result));
    }

    private static void inspectHandoff(ObjectCreationExpr creation, List<Issue> result) {
        Node root = Nodes.enclosingCallable(creation).orElse(creation);
        if (ConstantValues.isUnreachable(creation, root)) {
            return;
        }
        PoolSettings pool = PoolSettings.at(creation, root.findAll(MethodCallExpr.class), new ValueOrigins(root), null);
        if (pool.handoff() && pool.strategy() == DROP_OLDEST) {
            result.add(new Issue(Kind.HANDOFF, creation, pool.configuredAt(),
                    "Очередь SynchronousQueue не хранит ожидающие задачи"));
        }
    }

    public static Expression executor(MethodCallExpr call) {
        if (call.getArguments().isEmpty()) {
            return null;
        }
        if (Evidence.named(call, "submit", "submitCompletable", "invokeAll", "invokeAny", "execute", "schedule",
                "scheduleAtFixedRate", "scheduleWithFixedDelay")) {
            return call.getScope().orElse(null);
        }
        if (call.getArguments().size() == 2 && Evidence.named(call, "supplyAsync", "runAsync", "thenApplyAsync",
                "thenRunAsync", "thenAcceptAsync", "thenComposeAsync")) {
            String owner = Evidence.receiver(call);
            if ("CompletableFuture".equals(owner) || (JDK + "CompletableFuture").equals(owner)
                    || Set.of("CompletableFuture", "CompletionStage").contains(Evidence.receiverType(call))) {
                return call.getArgument(1);
            }
        }
        return null;
    }

    private static void inspect(MethodCallExpr task, Expression receiver, List<MethodCallExpr> calls,
                                ValueOrigins values, List<Issue> result) {
        ObjectCreationExpr pool = PoolSettings.origin(receiver, values).orElse(null);
        if (pool == null && !executorType(receiver, values)) {
            return;
        }
        if (closed(task, receiver, calls, values, result) || pool == null || Evidence.named(task, "execute")
                || Evidence.discarded(task) && !Evidence.named(task, "invokeAll", "invokeAny")) {
            return;
        }
        PoolSettings config = PoolSettings.at(pool, calls, values, task);
        if (config.strategy() != OTHER && !(config.handoff() && config.strategy() == DROP_OLDEST)
                && PoolPressure.canReject(config, task, calls, values)) {
            String policy = config.strategy() == DROP_OLDEST ? "DiscardOldestPolicy" : "DiscardPolicy";
            result.add(new Issue(Kind.UNFINISHED, config.configuredAt(), task,
                    policy + " отбрасывает задачу без отмены соответствующего Future"));
        }
    }

    private static boolean executorType(Expression receiver, ValueOrigins values) {
        Expression value = values.source(receiver);
        if (value instanceof MethodCallExpr call && Evidence.receiver(call).equals("Executors")
                && call.getNameAsString().startsWith("new")) {
            return call.getScope().filter(scope -> LibraryTypes.compatible(scope, "Executors", JDK + "Executors"))
                    .isPresent();
        }
        return LocalTypes.typeOf(receiver).filter(TYPES::contains)
                .filter(name -> LibraryTypes.compatible(receiver, name, JDK + name)).isPresent();
    }

    private static boolean closed(MethodCallExpr task, Expression receiver, List<MethodCallExpr> calls,
                                  ValueOrigins values, List<Issue> result) {
        for (MethodCallExpr stop : calls) {
            if (!PoolActivity.stoppedBefore(stop, task, receiver, values)) {
                continue;
            }
            if (!PoolActivity.guardedAfterStop(task, receiver, values, stop)) {
                result.add(new Issue(Kind.STOPPED, stop, task, "Этот пул уже остановлен через " + stop.getNameAsString()));
            }
            return true;
        }
        return false;
    }
}
