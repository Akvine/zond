package ru.akvine.zond.rules.support.concurrent;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.ExecutorCreations;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ValueOrigins;

import java.util.Set;

public final class PoolActivity {
    private static final Set<String> CONFIGURATION = Set.of("setMaximumPoolSize", "setCorePoolSize", "setKeepAliveTime",
            "setThreadFactory", "setRejectedExecutionHandler", "allowCoreThreadTimeOut", "getMaximumPoolSize",
            "getCorePoolSize", "getPoolSize", "getKeepAliveTime", "allowsCoreThreadTimeOut", "isShutdown",
            "isTerminated", "awaitTermination", "setQueueCapacity", "setAllowCoreThreadTimeOut");

    private PoolActivity() {
    }

    /** Пул сконфигурировали и закрыли локально, не передав ни одной задачи и ни одной ссылки наружу. */
    public static boolean closedUnused(Expression creation) {
        if (!(creation.getParentNode().orElse(null) instanceof VariableDeclarator pool)
                || !(pool.getParentNode().orElse(null) instanceof VariableDeclarationExpr)
                || ConstantValues.isReassigned(pool)) {
            return false;
        }
        Node scope = Nodes.enclosingCallable(pool).orElse(null);
        if (scope == null || !ExecutorCreations.creates(creation)) {
            return false;
        }
        // JavaParser может представить pool в pool::submit как TypeExpr, в том числе без разрешения типов.
        if (scope.findAll(MethodReferenceExpr.class).stream()
                .anyMatch(reference -> pool.getNameAsString().equals(Nodes.text(reference.getScope())))) {
            return false;
        }
        boolean closed = false;
        for (NameExpr use : scope.findAll(NameExpr.class)) {
            if (!pool.getNameAsString().equals(use.getNameAsString())
                    || LocalTypes.findDeclaration(use).orElse(null) != pool) {
                continue;
            }
            if (!(use.getParentNode().orElse(null) instanceof MethodCallExpr call)
                    || call.getScope().orElse(null) != use || Nodes.isInNestedScope(use, scope)) {
                return false;
            }
            if (Evidence.named(call, "shutdown", "shutdownNow", "close")) {
                closed = true;
            } else if (!CONFIGURATION.contains(call.getNameAsString())) {
                return false;
            }
        }
        return closed;
    }

    public static boolean stoppedBefore(MethodCallExpr stop, MethodCallExpr task, Expression receiver,
                                         ValueOrigins values) {
        return Evidence.named(stop, "shutdown", "shutdownNow", "close") && stop.getArguments().isEmpty()
                && Evidence.before(stop, task) && !Branches.guardedBeforeOnNormalPath(stop, task)
                && stop.findAncestor(LambdaExpr.class).orElse(null) == task.findAncestor(LambdaExpr.class).orElse(null)
                && stop.getScope().filter(scope -> values.same(receiver, scope)).isPresent();
    }

    public static boolean guardedAfterStop(MethodCallExpr task, Expression receiver, ValueOrigins values,
                                           MethodCallExpr stop) {
        return Guards.guardedByBranch(task, (test, truth) -> !truth && test instanceof MethodCallExpr check
                && Evidence.named(check, "isShutdown") && Evidence.before(stop, check)
                && check.getScope().filter(scope -> values.same(receiver, scope)).isPresent());
    }

    public static boolean unreachableSubmission(MethodCallExpr call) {
        Node root = Nodes.enclosingCallable(call).orElse(null);
        if (root == null || call.getScope().isEmpty()) {
            return false;
        }
        if (ConstantValues.isUnreachable(call, root)) {
            return true;
        }
        Expression scope = call.getScope().orElseThrow();
        ValueOrigins values = new ValueOrigins(root);
        return root.findAll(MethodCallExpr.class).stream().anyMatch(stop -> stoppedBefore(stop, call, scope, values)
                && guardedAfterStop(call, scope, values, stop));
    }
}
