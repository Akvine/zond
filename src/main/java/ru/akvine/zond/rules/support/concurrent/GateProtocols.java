package ru.akvine.zond.rules.support.concurrent;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.TryStmt;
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

public final class GateProtocols {
    private static final String JDK = "java.util.concurrent.";
    private static final Set<String> LOCKS = Set.of("Lock", "ReentrantLock");

    private GateProtocols() {
    }

    public static void uncheckedAcquisition(Review scan) {
        scan.calls("tryLock", "tryAcquire").filter(Evidence::discarded).filter(GateProtocols::gate)
                .filter(call -> !TestClasses.isInside(call)).forEach(call -> owner(call).ifPresent(root -> {
                    TaskState target = target(call, root);
                    for (MethodCallExpr next : root.findAll(MethodCallExpr.class)) {
                        if (!Evidence.before(call, next) || !target.matches(next) || Nodes.isInNestedScope(next, root)
                                || ConstantValues.isUnreachable(next, root)) {
                            continue;
                        }
                        if (Evidence.named(next, "isHeldByCurrentThread", "tryLock", "tryAcquire", "lock",
                                "lockInterruptibly", "acquire", "acquireUninterruptibly")) {
                            return;
                        }
                        if (releases(call, next) && !Branches.guardedBeforeOnNormalPath(next, call)) {
                            scan.report(call, "После " + call.getNameAsString() + " вызывается "
                                    + next.getNameAsString() + "(), даже если захват не удался. "
                                    + "Проверяйте возвращаемое значение перед входом в защищённый участок");
                            return;
                        }
                    }
                }));
    }

    public static void releaseAfterFailure(Review scan) {
        scan.calls("acquire", "lockInterruptibly", "tryAcquire", "tryLock")
                .filter(call -> gate(call) && !TestClasses.isInside(call))
                .filter(call -> !Evidence.named(call, "tryLock", "tryAcquire") || !Evidence.discarded(call))
                .forEach(call -> owner(call).ifPresent(root -> {
                    TryStmt attempt = call.findAncestor(TryStmt.class, statement -> statement.getFinallyBlock().isPresent()
                            && Nodes.isInside(call, statement.getTryBlock())).orElse(null);
                    if (attempt == null || Nodes.isInNestedScope(call, attempt)) {
                        return;
                    }
                    BlockStmt cleanup = attempt.getFinallyBlock().orElseThrow();
                    TaskState target = target(call, root);
                    cleanup.findAll(MethodCallExpr.class).stream().filter(end -> releases(call, end) && target.matches(end)
                            && !Nodes.isInNestedScope(end, cleanup) && !Branches.isGuardedOnNormalPath(end, cleanup)
                            && !ConstantValues.isUnreachable(end, root)).findFirst().ifPresent(end ->
                            scan.report(end, "Блок finally с " + end.getNameAsString() + "() выполнится даже при сбое "
                                    + call.getNameAsString() + "(). Войдите в try только после успешного захвата"));
                }));
    }

    public static void timedLatch(Review scan) {
        scan.calls("await").filter(call -> call.getArguments().size() == 2 && Evidence.discarded(call)
                && type(call, "CountDownLatch") && !TestClasses.isInside(call))
                .forEach(call -> owner(call).ifPresent(root -> {
                    if (Nodes.enclosingLoop(call).isPresent()) {
                        return;
                    }
                    TaskState target = target(call, root);
                    if (target.values().source(target.task()) instanceof ObjectCreationExpr latch
                            && latch.getArguments().size() == 1 && ValueOrigins.number(latch.getArgument(0)) == 0) {
                        return;
                    }
                    BlockStmt block = call.findAncestor(BlockStmt.class).orElse(null);
                    if (block == null || block.findAll(MethodCallExpr.class).stream().anyMatch(after ->
                            Evidence.named(after, "getCount", "await") && target.matches(after)
                                    && Evidence.before(call, after) && !Nodes.isInNestedScope(after, block))) {
                        return;
                    }
                    boolean publishes = block.findAll(ReturnStmt.class).stream().anyMatch(exit ->
                            Evidence.before(call, exit) && !Nodes.isInNestedScope(exit, block)
                                    && !ConstantValues.isUnreachable(exit, root)
                                    && exit.getExpression().filter(GateProtocols::returnsValue).isPresent())
                            || block.findAll(MethodCallExpr.class).stream().anyMatch(after ->
                            Evidence.before(call, after) && !Nodes.isInNestedScope(after, block)
                                    && !ConstantValues.isUnreachable(after, root)
                                    && (Evidence.writes(after) || Evidence.named(after, "markComplete", "markReady")));
                    if (publishes) {
                        scan.report(call, "При таймауте CountDownLatch.await вернёт false. Проверьте результат "
                                + "перед публикацией данных, зависящих от завершения других потоков");
                    }
                }));
    }

    private static boolean returnsValue(Expression result) {
        return !result.isNullLiteralExpr() && ConstantValues.condition(result).orElse(true);
    }

    private static TaskState target(MethodCallExpr call, Node root) {
        return new TaskState(call.getScope().orElseThrow(), new ValueOrigins(root));
    }

    private static Optional<Node> owner(MethodCallExpr call) {
        return Nodes.enclosingCallable(call).filter(root -> !ConstantValues.isUnreachable(call, root));
    }

    private static boolean releases(MethodCallExpr start, MethodCallExpr end) {
        return Evidence.named(start, "tryLock", "lockInterruptibly")
                ? Evidence.named(end, "unlock") : Evidence.named(end, "release");
    }

    private static boolean gate(MethodCallExpr call) {
        if (Evidence.named(call, "tryAcquire", "acquire")) {
            return type(call, "Semaphore");
        }
        String type = Evidence.receiverType(call);
        return LOCKS.contains(type) && call.getScope()
                .filter(scope -> LibraryTypes.compatible(scope, type, JDK + "locks." + type)).isPresent();
    }

    private static boolean type(MethodCallExpr call, String expected) {
        return call.getScope().filter(scope -> LocalTypes.typeOf(scope).filter(expected::equals).isPresent()
                && LibraryTypes.compatible(scope, expected, JDK + expected)).isPresent();
    }
}
