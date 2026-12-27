package ru.akvine.zond.rules.support.concurrent;

import com.github.javaparser.ast.Node;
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

import java.util.Optional;
import java.util.Set;

public final class PoolLimits {
    private static final Set<String> QUEUES = Set.of("ArrayBlockingQueue", "LinkedBlockingQueue", "LinkedBlockingDeque",
            "PriorityBlockingQueue");
    private static final Set<String> SCHEDULERS = Set.of("ScheduledExecutorService", "ScheduledThreadPoolExecutor");

    private PoolLimits() {
    }

    public static void inspect(Review scan) {
        scan.context().sources().forEach(file -> file.nodesOf(ObjectCreationExpr.class).stream()
                .filter(creation -> !TestClasses.isInside(creation))
                .forEach(creation -> invalid(creation).ifPresent(message -> {
                    Node owner = Nodes.enclosingCallable(creation).orElse(creation);
                    if (!ConstantValues.isUnreachable(creation, owner)) {
                        scan.report(creation, message);
                    }
                })));
        scan.calls("allowCoreThreadTimeOut").filter(call -> call.getArguments().size() == 1
                && ConstantValues.condition(call.getArgument(0)).orElse(false))
                .filter(call -> !TestClasses.isInside(call)).forEach(call -> checkTimeout(call, scan));
    }

    public static Optional<String> invalid(ObjectCreationExpr pool) {
        if (!"ThreadPoolExecutor".equals(pool.getType().getNameAsString()) || !PoolSettings.supported(pool)) {
            return Optional.empty();
        }
        long core = ValueOrigins.number(pool.getArgument(0));
        long maximum = ValueOrigins.number(pool.getArgument(1));
        long ttl = ValueOrigins.number(pool.getArgument(2));
        if (core != Long.MIN_VALUE && core < 0 || maximum != Long.MIN_VALUE && maximum < 1
                || maximum != Long.MIN_VALUE && maximum < core) {
            return Optional.of("Конструктор требует 0 ≤ corePoolSize ≤ maximumPoolSize и maximumPoolSize > 0");
        }
        if (ttl != Long.MIN_VALUE && ttl < 0) {
            return Optional.of("Время простоя keepAliveTime не может быть отрицательным");
        }
        Expression value = LocalTypes.initialExpression(pool.getArgument(4));
        if (value instanceof ObjectCreationExpr queue && !queue.getArguments().isEmpty()
                && QUEUES.contains(queue.getType().getNameAsString())) {
            long capacity = ValueOrigins.number(queue.getArgument(0));
            String name = queue.getType().getNameAsString();
            if (capacity != Long.MIN_VALUE && capacity <= 0
                    && LibraryTypes.compatible(value, name, "java.util.concurrent." + name)) {
                return Optional.of("Начальная ёмкость " + name + " должна быть положительной");
            }
        }
        return Optional.empty();
    }

    public static boolean invalidPeriod(MethodCallExpr call) {
        if (!Evidence.named(call, "scheduleAtFixedRate", "scheduleWithFixedDelay")
                || call.getArguments().size() != 4 || call.getScope().isEmpty()) {
            return false;
        }
        long period = ValueOrigins.number(call.getArgument(2));
        if (period == Long.MIN_VALUE || period > 0) {
            return false;
        }
        Expression receiver = call.getScope().orElseThrow();
        String type = Evidence.receiverType(call);
        if (SCHEDULERS.contains(type)) {
            return LibraryTypes.compatible(receiver, type, "java.util.concurrent." + type);
        }
        Expression value = LocalTypes.initialExpression(receiver);
        return value instanceof MethodCallExpr source && Evidence.receiver(source).equals("Executors")
                && Evidence.named(source, "newScheduledThreadPool", "newSingleThreadScheduledExecutor")
                && source.getScope().filter(scope -> LibraryTypes.compatible(scope, "Executors",
                        "java.util.concurrent.Executors")).isPresent();
    }

    private static void checkTimeout(MethodCallExpr call, Review scan) {
        Node root = Nodes.enclosingCallable(call).orElse(null);
        if (root == null || ConstantValues.isUnreachable(call, root)) {
            return;
        }
        ValueOrigins values = new ValueOrigins(root);
        ObjectCreationExpr pool = call.getScope().flatMap(receiver -> PoolSettings.origin(receiver, values)).orElse(null);
        if (pool == null || !pool.getType().getNameAsString().equals("ThreadPoolExecutor")
                || invalid(pool).isPresent()) {
            return;
        }
        long ttl = ValueOrigins.number(pool.getArgument(2));
        for (MethodCallExpr setter : root.findAll(MethodCallExpr.class)) {
            if (Evidence.named(setter, "setKeepAliveTime") && setter.getArguments().size() == 2
                    && Evidence.before(setter, call) && !Nodes.isInNestedScope(setter, root)
                    && setter.getScope().flatMap(scope -> PoolSettings.origin(scope, values)).orElse(null) == pool) {
                ttl = Branches.guardedBeforeOnNormalPath(setter, call)
                        ? Long.MIN_VALUE : ValueOrigins.number(setter.getArgument(0));
            }
        }
        if (ttl == 0) {
            scan.report(call, "Для allowCoreThreadTimeOut(true) требуется положительное время простоя keepAliveTime");
        }
    }
}
