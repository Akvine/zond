package ru.akvine.zond.rules.support;

import static ru.akvine.zond.rules.support.Evidence.*;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import java.util.*;

public final class ConcurrentProtocols {
    public enum Kind {
        IGNORED_COMPARE_AND_SET,
        SPLIT_CONCURRENT_MAP_ACTION,
        ATOMIC_REFERENCE_ABA
    }

    private static final Set<String> ATOMIC = Set.of("AtomicInteger", "AtomicLong", "AtomicBoolean", "AtomicReference");

    private ConcurrentProtocols() {}

    public static void inspect(Review scan, Kind kind) {
        if (kind == Kind.SPLIT_CONCURRENT_MAP_ACTION) {
            scan.calls("get", "containsKey")
                    .filter(c -> c.getArguments().size() == 1
                            && c.getScope()
                                    .filter(CollectionKinds::isConcurrentMap)
                                    .isPresent()
                            && assigned(c).isPresent())
                    .forEach(c -> map(scan, c));
            return;
        }
        scan.calls(
                        "compareAndSet",
                        "weakCompareAndSetPlain",
                        "weakCompareAndSetAcquire",
                        "weakCompareAndSetRelease",
                        "weakCompareAndSet",
                        "compareAndExchange")
                .filter(c -> c.getArguments().size() == 2 && ATOMIC.contains(receiverType(c)) && !locked(c))
                .forEach(c -> {
                    Expression expected = c.getArgument(0);
                    if (LocalTypes.findDeclaration(expected)
                            .filter(ConstantValues::isReassigned)
                            .isPresent()) {
                        return;
                    }
                    Expression prior = LocalTypes.findInitializer(expected).orElse(expected);
                    if (!(prior instanceof MethodCallExpr get)
                            || !named(get, "get", "getAcquire", "getVolatile")
                            || !sameReceiver(c, get)) {
                        return;
                    }
                    if (kind == Kind.IGNORED_COMPARE_AND_SET && discarded(c) && !loop(c)) {
                        report(
                                scan,
                                get,
                                c,
                                "При конфликте "
                                        + c.getNameAsString()
                                        + " может не записать значение. Обработайте результат операции");
                    }
                    if (kind == Kind.ATOMIC_REFERENCE_ABA
                            && receiverType(c).equals("AtomicReference")
                            && expected.isNameExpr()) {
                        aba(scan, c, get, expected);
                    }
                });
    }

    private static boolean loop(Node n) {
        return n.findAncestor(ForStmt.class).isPresent()
                || n.findAncestor(WhileStmt.class).isPresent()
                || n.findAncestor(DoStmt.class).isPresent();
    }

    private static boolean locked(Node n) {
        return n.findAncestor(SynchronizedStmt.class).isPresent()
                || method(n).filter(MethodDeclaration::isSynchronized).isPresent()
                || n.findAncestor(TryStmt.class)
                        .filter(t -> t.getFinallyBlock()
                                .filter(b -> inside(b).anyMatch(c -> named(c, "unlock")))
                                .isPresent())
                        .isPresent();
    }

    private static void aba(Review scan, MethodCallExpr cas, MethodCallExpr get, Expression old) {
        MethodDeclaration m = method(cas).orElse(null);
        if (m == null || m.getBody().isEmpty()) {
            return;
        }
        for (MethodCallExpr task : inside(m)
                .filter(Evidence::asyncCall)
                .filter(c -> between(get, c, cas))
                .toList()) {
            if (task.getArguments().isEmpty()
                    || !(task.getArgument(0) instanceof LambdaExpr l)
                    || !(l.getBody() instanceof BlockStmt body)
                    || task.findAncestor(LambdaExpr.class).orElse(null)
                            != cas.findAncestor(LambdaExpr.class).orElse(null)
                    || !MethodIR.of(m.getBody().get()).visitsInOrder(get, task, cas)) {
                continue;
            }
            List<MethodCallExpr> writes = inside(l)
                    .filter(c -> sameReceiver(c, cas)
                            && named(c, "set", "getAndSet")
                            && c.getArguments().size() == 1
                            && c.findAncestor(LambdaExpr.class).orElse(null) == l)
                    .toList();
            for (MethodCallExpr update : writes) {
                for (MethodCallExpr restore : writes) {
                    if (before(update, restore)
                            && !same(update.getArgument(0), old)
                            && same(restore.getArgument(0), old)
                            && update.getArgument(0).isObjectCreationExpr()
                            && MethodIR.of(body).visitsInOrder(update, restore)) {
                        String detail = "После чтения " + old + " задача меняет ссылку и возвращает прежний объект. "
                                + "CAS не видит промежуточного изменения. Проверьте необходимость метки версии";
                        if (scan.explainPaths()) {
                            scan.report(
                                    cas,
                                    detail,
                                    List.of(
                                            scan.step(get, "чтение A", 0),
                                            scan.step(update, "замена на B", 1),
                                            scan.step(restore, "возврат A", 1),
                                            scan.step(cas, "сравнение с A", 0)));
                        } else {
                            scan.report(cas, detail);
                        }
                        return;
                    }
                }
            }
        }
    }

    private static void map(Review scan, MethodCallExpr read) {
        VariableDeclarator saved = assigned(read).orElseThrow();
        BlockStmt body = read.findAncestor(BlockStmt.class).orElse(null);
        if (body == null
                || body.findFirst(
                                AssignExpr.class,
                                a -> LocalTypes.findDeclaration(a.getTarget()).orElse(null) == saved)
                        .isPresent()) {
            return;
        }
        for (IfStmt branch : body.findAll(IfStmt.class)) {
            if (!before(read, branch)) {
                continue;
            }
            Expression condition = Nodes.unwrap(branch.getCondition());
            if (named(read, "get")) {
                if (!(condition instanceof BinaryExpr cmp)
                        || cmp.getOperator() != BinaryExpr.Operator.EQUALS
                                && cmp.getOperator() != BinaryExpr.Operator.NOT_EQUALS) {
                    continue;
                }
                condition = cmp.getLeft().isNullLiteralExpr()
                        ? cmp.getRight()
                        : cmp.getRight().isNullLiteralExpr() ? cmp.getLeft() : null;
            } else if (condition instanceof UnaryExpr u && u.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
                condition = u.getExpression();
            }
            if (condition == null || LocalTypes.findDeclaration(condition).orElse(null) != saved) {
                continue;
            }
            for (MethodCallExpr write : inside(branch).toList()) {
                if (!sameReceiver(read, write)
                        || !named(write, "put", "remove", "replace")
                        || write.getArguments().isEmpty()
                        || named(write, "remove") && write.getArguments().size() != 1
                        || named(write, "replace") && write.getArguments().size() != 2
                        || !same(write.getArgument(0), read.getArgument(0))
                        || SharedState.protectedTogether(read, write)
                        || read.getScope().filter(SharedState::confined).isPresent()) {
                    continue;
                }
                if (read.findAncestor(LambdaExpr.class).orElse(null)
                                != write.findAncestor(LambdaExpr.class).orElse(null)
                        || !MethodIR.of(body).visitsInOrder(read, write)) {
                    continue;
                }
                report(
                        scan,
                        read,
                        write,
                        "Между чтением " + saved.getNameAsString() + " и вызовом " + write.getNameAsString()
                                + "() другой поток может изменить значение того же ключа.");
                return;
            }
        }
    }

    private static void report(Review scan, Node first, Node last, String text) {
        if (scan.explainPaths()) {
            scan.report(last, text, List.of(scan.step(first, "чтение", 0), scan.step(last, text, 0)));
        } else {
            scan.report(last, text);
        }
    }
}
