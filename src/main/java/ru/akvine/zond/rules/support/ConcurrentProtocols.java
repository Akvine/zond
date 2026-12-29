package ru.akvine.zond.rules.support;

import static ru.akvine.zond.rules.support.Evidence.*;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import ru.akvine.zond.models.SourceFile;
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
            for (SourceFile source : scan.context().sources()) {
                MapWriters writers = new MapWriters(source);
                for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
                    String name = call.getNameAsString();
                    if ((name.equals("get") || name.equals("containsKey")) && call.getArguments().size() == 1
                            && GuardedMapAction.concurrentRead(call)) {
                        map(scan, source, call, writers);
                    }
                }
            }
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

    public static void map(Review scan, SourceFile source, MethodCallExpr read, MapWriters writers) {
        VariableDeclarator saved = read.findAncestor(VariableDeclarator.class).orElse(null);
        Expression assigned = saved == null ? null : saved.getInitializer().orElse(null);
        AssignExpr write = read.findAncestor(AssignExpr.class).orElse(null);
        if (write != null && write.getOperator() == AssignExpr.Operator.ASSIGN
                && Nodes.unwrap(write.getTarget()).isNameExpr()) {
            saved = LocalTypes.findDeclaration(write.getTarget())
                    .filter(VariableDeclarator.class::isInstance).map(VariableDeclarator.class::cast).orElse(null);
            assigned = write.getValue();
        }
        if (saved == null || assigned == null || saved.getParentNode().filter(VariableDeclarationExpr.class::isInstance).isEmpty()) {
            return;
        }
        BlockStmt body = saved.findAncestor(BlockStmt.class).orElse(null);
        if (body == null || !Nodes.isInside(read, body)) {
            return;
        }
        GuardedMapAction action = new GuardedMapAction(read, writers);
        Expression value = Nodes.unwrap(assigned);
        if (value != read && !Guards.implies(value, true, (part, ignored) -> action.checks(part))
                && !Guards.implies(value, false, (part, ignored) -> action.checks(part))) {
            return;
        }
        for (IfStmt branch : body.findAll(IfStmt.class)) {
            if (!before(read, branch)
                    || !action.checks(branch, true) && !action.checks(branch, false)) {
                continue;
            }
            MapWriters.Conflict conflict = action.find(branch).orElse(null);
            if (conflict != null && MethodIR.of(body).visitsInOrder(read, conflict.write())) {
                String detail = "Между чтением " + saved.getNameAsString()
                        + " и вызовом " + conflict.write().getNameAsString()
                        + "() другой поток может изменить значение того же ключа." + conflict.detail();
                scan.report(conflict.write(), detail, scan.explainPaths() ? conflict.steps(source.path()) : List.of());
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
