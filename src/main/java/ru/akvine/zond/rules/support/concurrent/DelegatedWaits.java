package ru.akvine.zond.rules.support.concurrent;

import com.github.javaparser.ast.DataKey;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.BranchConditions;
import ru.akvine.zond.rules.support.BranchConditions.Path;
import ru.akvine.zond.rules.support.CallFrame;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

/** Ищет ожидание, которому вызывающий код передал свою задачу. Условия и аргументы принадлежат конкретному вызову. */
public final class DelegatedWaits {
    private static final DataKey<Candidates> KEY = new DataKey<>() {};
    private static final Set<String> TYPES = Set.of("CompletableFuture", "CompletionStage", "Future", "ScheduledFuture",
            "ListenableFuture", "ForkJoinTask", "Mono", "Flux");
    private static final int MAX_CALLS = 6;
    private static final int MAX_SITES = 128;

    private final CallGraph graph;
    private final Predicate<MethodCallExpr> terminal;
    private final AwaitedValues values;
    private final BranchConditions conditions;
    private int remaining = MAX_SITES;

    public record Candidates(MethodDeclaration owner, List<MethodCallExpr> calls) {
    }

    public DelegatedWaits(CallGraph graph, Predicate<MethodCallExpr> terminal, AwaitedValues values,
                          BranchConditions conditions) {
        this.graph = graph;
        this.terminal = terminal;
        this.values = values;
        this.conditions = conditions;
    }

    public static boolean accepts(MethodCallExpr site, CallGraph graph) {
        return !site.getArguments().isEmpty() && target(site, graph) != null;
    }

    public static MethodDeclaration target(MethodCallExpr site, CallGraph graph) {
        MethodDeclaration method = graph.declarationOf(site).orElse(null);
        if (method == null || !CallFrame.fixed(method) || method.getParameters().size() != site.getArguments().size()) {
            return null;
        }
        for (Parameter parameter : method.getParameters()) {
            if (!parameter.isVarArgs() && TYPES.contains(LocalTypes.typeName(parameter.getType()))) {
                return method;
            }
        }
        return null;
    }

    public void collect(MethodCallExpr site, CallFrame caller, Path required) {
        if (required == null || remaining <= 0) {
            return;
        }
        MethodDeclaration target = target(site, graph);
        if (target == null || !canEnter(caller, target)) {
            return;
        }
        CallFrame frame = caller.enter(site, target);
        for (MethodCallExpr call : candidates(target)) {
            if (--remaining < 0) {
                return;
            }
            boolean wait = terminal.test(call);
            if ((!wait && !accepts(call, graph)) || !frame.facts().reachable(call, target)
                    || !WaitDependencies.immediate(call, target)) {
                continue;
            }
            Path path = BranchConditions.combine(required, conditions.returnPath(call, target, frame));
            if (wait) {
                call.getScope().ifPresent(receiver -> values.enqueue(receiver, frame, path));
            } else {
                collect(call, frame, path);
            }
        }
    }

    public static boolean canEnter(CallFrame frame, MethodDeclaration target) {
        int depth = 0;
        for (CallFrame current = frame; current != null; current = current.outer()) {
            if (current.method() == target || ++depth > MAX_CALLS) {
                return false;
            }
        }
        return true;
    }

    public static List<MethodCallExpr> candidates(MethodDeclaration method) {
        synchronized (method.getName()) {
            Candidates cached = method.getName().findData(KEY).orElse(null);
            if (cached == null || cached.owner() != method) {
                List<MethodCallExpr> calls = method.getBody().orElseThrow().findAll(MethodCallExpr.class).stream()
                        .filter(call -> !Nodes.isInNestedScope(call, method)).toList();
                cached = new Candidates(method, calls);
                method.getName().setData(KEY, cached);
            }
            return cached.calls();
        }
    }
}
