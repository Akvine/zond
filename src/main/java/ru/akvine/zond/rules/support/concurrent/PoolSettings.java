package ru.akvine.zond.rules.support.concurrent;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ValueOrigins;

import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Параметры пула в точке отправки. Локальная настройка имеет приоритет над аргументом конструктора. */
public record PoolSettings(ObjectCreationExpr creation, Strategy strategy, Node configuredAt, boolean handoff) {
    public enum Strategy {
        DROP, DROP_OLDEST, OTHER
    }

    private static final String JDK = "java.util.concurrent.";
    private static final String SPRING_POOL = "org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor";
    private static final Set<String> UNBOUNDED = Set.of("LinkedBlockingQueue", "LinkedBlockingDeque",
            "PriorityBlockingQueue", "DelayQueue", "LinkedTransferQueue");

    public static boolean supported(ObjectCreationExpr creation) {
        String type = creation.getType().getNameAsString();
        return switch (type) {
            case "ThreadPoolExecutor" -> creation.getArguments().size() >= 5
                    && LibraryTypes.compatible(creation, type, JDK + type);
            case "ThreadPoolTaskExecutor" -> LibraryTypes.compatible(creation, type, SPRING_POOL);
            default -> false;
        };
    }

    public static boolean unbounded(Expression argument) {
        Expression queue = LocalTypes.initialExpression(argument);
        if (!(queue instanceof ObjectCreationExpr instance)) {
            return false;
        }
        String type = instance.getType().getNameAsString();
        if (!UNBOUNDED.contains(type) || !LibraryTypes.compatible(instance, type, JDK + type)) {
            return false;
        }
        if (type.equals("LinkedBlockingQueue") || type.equals("LinkedBlockingDeque")) {
            return instance.getArguments().isEmpty()
                    || ValueOrigins.number(instance.getArgument(0)) == Integer.MAX_VALUE;
        }
        return true;
    }

    public static Optional<ObjectCreationExpr> origin(Expression receiver, ValueOrigins values) {
        Expression value = values.source(receiver);
        if (value.isNameExpr() || value.isFieldAccessExpr()) {
            Node declaration = LocalTypes.findDeclaration(value).orElse(null);
            if (declaration instanceof VariableDeclarator variable && variable.getInitializer().isPresent()
                    && !ConstantValues.isReassigned(variable)) {
                value = values.source(variable.getInitializer().orElseThrow());
            }
        }
        return value instanceof ObjectCreationExpr creation && supported(creation)
                ? Optional.of(creation) : Optional.empty();
    }

    public static PoolSettings at(ObjectCreationExpr creation, List<MethodCallExpr> calls,
                                  ValueOrigins values, Node site) {
        boolean spring = creation.getType().getNameAsString().equals("ThreadPoolTaskExecutor");
        boolean handoff = !spring && synchronous(values.source(creation.getArgument(4)));
        boolean unbounded = spring || unbounded(values.source(creation.getArgument(4)));
        Strategy strategy = !spring && creation.getArguments().size() >= 6
                ? policy(values.source(creation.getArguments().getLast().orElseThrow())) : Strategy.OTHER;
        Node configuredAt = creation;
        for (MethodCallExpr setter : calls) {
            if (!Evidence.named(setter, "setRejectedExecutionHandler", "setQueueCapacity")
                    || setter.getArguments().size() != 1 || site != null && !Evidence.before(setter, site)
                    || setter.getScope().flatMap(scope -> origin(scope, values)).orElse(null) != creation) {
                continue;
            }
            boolean certain = site != null ? !Branches.guardedBeforeOnNormalPath(setter, site)
                    : !Branches.isGuardedOnNormalPath(setter, Nodes.enclosingCallable(setter).orElse(null));
            Expression argument = values.source(setter.getArgument(0));
            if (Evidence.named(setter, "setRejectedExecutionHandler")) {
                strategy = certain ? policy(argument) : Strategy.OTHER;
                configuredAt = setter;
            } else if (spring) {
                long capacity = ValueOrigins.number(argument);
                handoff = certain && capacity != Long.MIN_VALUE && capacity <= 0;
                unbounded = !certain || capacity == Long.MIN_VALUE || capacity == Integer.MAX_VALUE;
            }
        }
        return new PoolSettings(creation, unbounded ? Strategy.OTHER : strategy, configuredAt, handoff);
    }

    private static boolean synchronous(Expression value) {
        return value instanceof ObjectCreationExpr queue && queue.getType().getNameAsString().equals("SynchronousQueue")
                && LibraryTypes.compatible(value, "SynchronousQueue", JDK + "SynchronousQueue");
    }

    private static Strategy policy(Expression value) {
        if (!(value instanceof ObjectCreationExpr handler) || handler.getAnonymousClassBody().isPresent()) {
            return Strategy.OTHER;
        }
        String type = handler.getType().getNameAsString();
        String owner = handler.getType().getNameWithScope();
        if (owner.startsWith("ThreadPoolExecutor.")) {
            if (handler.findCompilationUnit().stream().flatMap(unit -> unit.getImports().stream())
                    .anyMatch(item -> item.getNameAsString().endsWith(".ThreadPoolExecutor")
                            && !item.getNameAsString().equals(JDK + "ThreadPoolExecutor"))
                    || ProjectDeclarations.of(handler).find("ThreadPoolExecutor", handler).isPresent()) {
                return Strategy.OTHER;
            }
        } else if (!LibraryTypes.compatible(value, type, JDK + "ThreadPoolExecutor." + type)) {
            return Strategy.OTHER;
        }
        return switch (type) {
            case "DiscardPolicy" -> Strategy.DROP;
            case "DiscardOldestPolicy" -> Strategy.DROP_OLDEST;
            default -> Strategy.OTHER;
        };
    }
}
