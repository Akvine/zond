package ru.akvine.zond.rules.support.concurrent;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ValueOrigins;

import java.util.List;
import java.util.Set;

/** Для короткого пакета задач в локальном пуле учитываем рабочие потоки и места в очереди. */
public final class PoolPressure {
    private static final Set<String> BOUNDED = Set.of("LinkedBlockingQueue", "LinkedBlockingDeque", "ArrayBlockingQueue");

    private PoolPressure() {
    }

    public static boolean canReject(PoolSettings config, MethodCallExpr task, List<MethodCallExpr> calls,
                                    ValueOrigins values) {
        ObjectCreationExpr pool = config.creation();
        MethodDeclaration owner = Evidence.method(task).orElse(null);
        if (owner == null || Evidence.method(pool).orElse(null) != owner || repeated(task, pool)) {
            return true;
        }
        long capacity = capacity(config, values, calls);
        if (capacity < 0) {
            return true;
        }
        boolean shared = false;
        int submitted = 0;
        for (MethodCallExpr call : calls) {
            if (Branches.areExclusive(call, task)) {
                continue;
            }
            Expression executor = ExecutorSubmissions.executor(call);
            if (executor != null && same(executor, pool, values)) {
                if (repeated(call, pool) || Evidence.named(call, "invokeAll", "invokeAny")) {
                    return true;
                }
                submitted++;
            } else if (call.getArguments().stream().anyMatch(arg -> same(arg, pool, values))) {
                shared = true;
            }
        }
        if (owner.findAll(AssignExpr.class).stream().anyMatch(assignment ->
                assignment.getTarget().isFieldAccessExpr() && same(assignment.getValue(), pool, values))) {
            return true;
        }
        long workers = pool.getType().getNameAsString().equals("ThreadPoolExecutor")
                ? ValueOrigins.number(pool.getArgument(1)) : 0;
        // После передачи пула вызываемому коду рабочие потоки могут быть уже заняты.
        // Для локального пула требуем свидетельство нагрузки хотя бы сверх размера очереди.
        return submitted > capacity + (shared ? 0 : Math.max(0, workers));
    }

    private static boolean repeated(Node site, Node pool) {
        return Nodes.enclosingLoop(site).filter(loop -> !Nodes.isInside(pool, loop)).isPresent()
                || site.findAncestor(LambdaExpr.class).filter(body -> !Nodes.isInside(pool, body)).isPresent();
    }

    private static boolean same(Expression value, ObjectCreationExpr pool, ValueOrigins values) {
        return PoolSettings.origin(value, values).orElse(null) == pool;
    }

    private static long capacity(PoolSettings config, ValueOrigins values, List<MethodCallExpr> calls) {
        if (config.handoff()) {
            return 0;
        }
        ObjectCreationExpr pool = config.creation();
        if (pool.getType().getNameAsString().equals("ThreadPoolTaskExecutor")) {
            long capacity = -1;
            for (MethodCallExpr call : calls) {
                if (Evidence.named(call, "setQueueCapacity") && call.getArguments().size() == 1
                        && call.getScope().filter(scope -> same(scope, pool, values)).isPresent()) {
                    capacity = ValueOrigins.number(call.getArgument(0));
                }
            }
            return capacity;
        }
        Expression value = values.source(pool.getArgument(4));
        if (value instanceof ObjectCreationExpr queue && BOUNDED.contains(queue.getType().getNameAsString())
                && !queue.getArguments().isEmpty()) {
            return ValueOrigins.number(queue.getArgument(0));
        }
        return -1;
    }
}
