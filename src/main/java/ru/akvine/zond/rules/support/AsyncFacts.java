package ru.akvine.zond.rules.support;

import static ru.akvine.zond.rules.support.Evidence.*;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import java.util.*;
import lombok.experimental.UtilityClass;

@UtilityClass
public class AsyncFacts {
    private record Pool(int id, String label, long threads) {}

    private record Wait(Pool from, Pool to, MethodCallExpr site) {}

    private static final PerSources<List<Wait>> WAITS = new PerSources<>();

    public void starvation(Review scan, boolean single) {
        for (Wait w : waits(scan)) {
            if (w.from.equals(w.to) && single == (w.from.threads == 1)) {
                scan.report(
                        w.site,
                        "Число потоков в пуле "
                                + w.from.label
                                + " — "
                                + w.from.threads
                                + ". Вынесите ожидание за пределы задачи");
            }
        }
    }

    public void cycles(Review scan) {
        Map<Pool, List<Wait>> edges = new LinkedHashMap<>();
        for (AsyncFacts.Wait w : waits(scan)) {
            if (w.from.threads == 1 && w.to.threads == 1 && !w.from.equals(w.to)) {
                edges.computeIfAbsent(w.from, k -> new ArrayList<>()).add(w);
            }
        }
        for (DependencyCycles.Cycle<AsyncFacts.Pool, AsyncFacts.Wait> cycle :
                DependencyCycles.find(edges, Wait::to, Wait::site, 2)) {
            scan.report(
                    cycle.last().site,
                    "Задачи ждут друг друга без таймаута в пулах "
                            + String.join(
                                    " → ",
                                    cycle.path().stream().map(Pool::label).toList()));
        }
    }

    private List<Wait> waits(Review scan) {
        return WAITS.get(scan.context().sources(), files -> {
            List<Wait> result = new ArrayList<>();
            Map<Node, Pool> pools = new IdentityHashMap<>();
            scan.calls("submit", "execute", "supplyAsync", "runAsync").forEach(task -> {
                Pool from = pool(task, pools, Map.of());
                if (from == null) {
                    return;
                }
                for (Expression arg : task.getArguments()) {
                    if (arg instanceof LambdaExpr lambda) {
                        collect(scan, lambda, from, pools, new IdentityHashMap<>(), result, 0, new int[] {64});
                    }
                }
            });
            return List.copyOf(result);
        });
    }

    private Pool pool(MethodCallExpr task, Map<Node, Pool> pools, Map<Node, Pool> parameters) {
        Node declaration = executor(task).flatMap(LocalTypes::findDeclaration).orElse(null);
        if (declaration == null) {
            return null;
        }
        if (parameters.containsKey(declaration)) {
            return parameters.get(declaration);
        }
        if (!(declaration instanceof VariableDeclarator v)) {
            return null;
        }
        return pools.computeIfAbsent(v, k -> {
            Expression init = v.getInitializer().orElse(null);
            long count = init instanceof MethodCallExpr creation ? size(creation) : -1;
            return count > 0 ? new Pool(pools.size(), v.getNameAsString(), count) : null;
        });
    }

    private void collect(
            Review scan,
            Node body,
            Pool from,
            Map<Node, Pool> pools,
            Map<Node, Pool> bindings,
            List<Wait> result,
            int depth,
            int[] budget) {
        if (depth > 4 || budget[0]-- <= 0) {
            return;
        }
        for (MethodCallExpr c : inside(body).toList()) {
            if (c.findAncestor(LambdaExpr.class).orElse(null) != (body instanceof LambdaExpr ? body : null)) {
                continue;
            }
            if (named(c, "get", "join") && c.getArguments().isEmpty()) {
                Expression child = c.getScope()
                        .map(v -> LocalTypes.findInitializer(v).orElse(v))
                        .orElse(null);
                if (child instanceof MethodCallExpr inner
                        && named(inner, "submit", "supplyAsync", "runAsync")
                        && Nodes.isInside(inner, body)) {
                    Pool to = pool(inner, pools, bindings);
                    if (to != null) {
                        result.add(new Wait(from, to, c));
                    }
                }
            } else if (!named(c, "submit", "execute", "supplyAsync", "runAsync")) {
                MethodDeclaration target = target(scan, c).orElse(null);
                if (target == null
                        || TransactionScopes.isAsync(target)
                        || target.getBody().isEmpty()) {
                    continue;
                }
                IdentityHashMap<Node, AsyncFacts.Pool> args = new IdentityHashMap<Node, Pool>();
                for (int i = 0;
                        i
                                < Math.min(
                                        c.getArguments().size(),
                                        target.getParameters().size());
                        i++) {
                    Node key = LocalTypes.findDeclaration(c.getArgument(i)).orElse(null);
                    Pool p = bindings.getOrDefault(key, pools.get(key));
                    if (p != null) {
                        args.put(target.getParameter(i), p);
                    }
                }
                collect(scan, target, from, pools, args, result, depth + 1, budget);
            }
        }
    }

    private Optional<Expression> executor(MethodCallExpr c) {
        if (named(c, "submit", "execute")) {
            return c.getScope();
        }
        return c.getArguments().size() == 2 ? Optional.of(c.getArgument(1)) : Optional.empty();
    }

    private long size(MethodCallExpr c) {
        if (!receiver(c).equals("Executors")) {
            return -1;
        }
        if (named(c, "newSingleThreadExecutor", "newSingleThreadScheduledExecutor")) {
            return 1;
        }
        return named(c, "newFixedThreadPool", "newScheduledThreadPool")
                        && !c.getArguments().isEmpty()
                ? positive(literal(c.getArgument(0)))
                : -1;
    }

    public boolean mutation(MethodCallExpr call) {
        return PersistenceFacts.setter(call)
                || named(call, "add", "addAll", "clear", "put", "remove", "append", "sort");
    }

    public boolean asynchronous(Review scan, MethodCallExpr call) {
        return asyncCall(call)
                || target(scan, call)
                        .filter(t -> TransactionScopes.throughProxy(call, t) && TransactionScopes.isAsync(t))
                        .isPresent();
    }
}
