package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** Сопоставляет конкретные периоды владения блокировкой, включая повторные захваты вызывающим кодом. */
public final class LockInterval {
    private static final Set<String> AWAIT = Set.of("await", "awaitNanos", "awaitUntil", "awaitUninterruptibly");
    private static final Set<String> RELEASE = Set.of("unlock", "unlockWrite", "unlockRead");
    private final SharedLocks scope;
    private final TaskLocks locks = new TaskLocks();

    public LockInterval(SharedLocks scope, Set<String> inherited) {
        this.scope = scope;
        inherited.forEach(locks::enter);
    }

    public Set<String> continuous(Node boundary, Node first, Node last, Set<String> held) {
        Map<String, TaskLocks.Hold> snapshot = null;
        for (MethodCallExpr call : boundary.findAll(MethodCallExpr.class)) {
            if (call == first) {
                for (String key : held) {
                    if (!locks.names().contains(key)) {
                        locks.enter(key);
                    }
                }
                snapshot = locks.snapshot();
                continue;
            }
            if (call == last) {
                break;
            }
            String name = call.getNameAsString();
            boolean enter = name.equals("lock") || name.equals("lockInterruptibly");
            if (!enter && !RELEASE.contains(name) && !name.equals("wait") && !AWAIT.contains(name)) {
                continue;
            }
            if (Nodes.isInNestedScope(call, boundary) || ConstantValues.isUnreachable(call, boundary)
                    || !(snapshot == null ? Evidence.before(call, first) : Evidence.between(first, call, last))) {
                continue;
            }
            if (enter) {
                if (dominates(call, snapshot == null ? first : last)) {
                    locks.enter(call.getScope().map(owner -> scope.identity(owner, 0, true))
                            .map(TaskLocks::explicit).orElse(null));
                }
            } else if (RELEASE.contains(name)) {
                Set<String> released = new HashSet<>();
                scope.release(call, released);
                released.forEach(locks::leave);
            } else if (snapshot != null) {
                interrupt(call);
            }
        }
        if (snapshot == null) {
            return Set.of();
        }
        Set<String> continuous = new HashSet<>(locks.continuousSince(snapshot));
        continuous.retainAll(held);
        return Set.copyOf(continuous);
    }

    public static boolean dominates(MethodCallExpr call, Node site) {
        return ValueOrigins.parent(call) instanceof ExpressionStmt statement
                && statement.getParentNode().orElse(null) instanceof BlockStmt block
                && Nodes.isInside(site, block);
    }

    /** wait и Condition.await на время освобождают все уровни одной блокировки. */
    public void interrupt(MethodCallExpr call) {
        String key;
        if (call.getNameAsString().equals("wait")) {
            key = "monitor:" + call.getScope().map(receiver -> scope.identity(receiver, 0, false)).orElse("this");
        } else {
            Expression receiver = call.getScope().orElse(null);
            if (receiver == null) {
                return;
            }
            Expression initial = ConstantOperations.stableSource(receiver);
            if (!(initial instanceof MethodCallExpr condition) || !condition.getNameAsString().equals("newCondition")
                    || condition.getScope().isEmpty()) {
                return;
            }
            key = TaskLocks.explicit(scope.identity(condition.getScope().orElseThrow(), 0, true));
        }
        while (key != null && locks.names().contains(key)) {
            locks.leave(key);
        }
    }
}
