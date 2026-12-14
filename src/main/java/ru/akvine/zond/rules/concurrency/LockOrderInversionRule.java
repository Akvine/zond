package ru.akvine.zond.rules.concurrency;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.SynchronizedStmt;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Optional;
import java.util.Set;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ControlFlow;
import ru.akvine.zond.rules.support.ControlFlow.Block;
import ru.akvine.zond.rules.support.DependencyCycles;
import ru.akvine.zond.rules.support.DependencyCycles.Cycle;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.TransactionScopes;

/**
 * transfer() берет synchronized (from), а внутри synchronized (to), а refund() - в обратном порядке: два потока,
 * которые вызвали их одновременно, держат по замку и ждут друг друга вечно. Проверяется порядок вложенных
 * synchronized и lock() у замков ReentrantLock в пределах одного класса
 */
@Component
public class LockOrderInversionRule extends AbstractRule {
    private static final String THIS = "this";
    private static final String THIS_PREFIX = "this.";
    private static final String LOCK = "lock";
    private static final String LOCK_INTERRUPTIBLY = "lockInterruptibly";
    private static final String UNLOCK = "unlock";

    /**
     * Замок inner берется, пока держится outer
     */
    private record Nesting(String outer, String inner, String method, Node place) {}

    @Override
    public String code() {
        return RuleCodes.LOCK_ORDER_INVERSION_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет циклы в порядке захвата блокировок";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (ClassOrInterfaceDeclaration type : sourceFile.nodesOf(ClassOrInterfaceDeclaration.class)) {
            List<Nesting> nestings = new ArrayList<>();
            for (MethodDeclaration method : type.getMethods()) {
                collectSynchronized(method, nestings);
                collectHelperLocks(type, method, nestings);
                collectExplicitLocks(method, nestings);
            }
            Map<Order, Nesting> first = new LinkedHashMap<>();
            Set<Order> reported = new HashSet<>();
            nestings.sort(Comparator.comparingInt(n -> line(n.place())));
            for (Nesting nesting : nestings) {
                Order order = new Order(nesting.outer(), nesting.inner());
                Order reverse = new Order(nesting.inner(), nesting.outer());
                first.putIfAbsent(order, nesting);
                Nesting other = first.get(reverse);
                if (other == null
                        || reported.contains(order)
                        || reported.contains(reverse)
                        || other.place() == nesting.place()) {
                    continue;
                }
                reported.add(order);
                violations.add(violation(
                        sourceFile,
                        nesting.place(),
                        "Замки '" + nesting.outer() + "' и '" + nesting.inner() + "' берутся в разном"
                                + " порядке. В '" + other.method() + "' сначала захватывается '" + other.outer()
                                + "', а в '" + nesting.method() + "' сначала '" + nesting.outer()
                                + "'. Возможна взаимная блокировка. Захватывайте замки в одном порядке"));
            }
            Map<String, List<Nesting>> edges = new LinkedHashMap<>();
            for (Entry<LockOrderInversionRule.Order, LockOrderInversionRule.Nesting> edge : first.entrySet()) {
                if (!reported.contains(edge.getKey())) {
                    edges.computeIfAbsent(edge.getValue().outer(), key -> new ArrayList<>())
                            .add(edge.getValue());
                }
            }
            for (Cycle<String, LockOrderInversionRule.Nesting> cycle :
                    DependencyCycles.find(edges, Nesting::inner, Nesting::place, 3)) {
                violations.add(violation(
                        sourceFile,
                        cycle.last().place(),
                        "Цикл захвата блокировок " + String.join(" → ", cycle.path())));
            }
        }
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.CRITICAL;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.CONCURRENCY;
    }

    // synchronized (a) { synchronized (b) { ... } }; synchronized-метод держит this
    private void collectSynchronized(MethodDeclaration method, List<Nesting> nestings) {
        for (SynchronizedStmt block : method.findAll(SynchronizedStmt.class)) {
            if (Nodes.isInNestedScope(block, method)) {
                continue;
            }
            String inner = lockName(block.getExpression());
            Node current = block.getParentNode().orElse(null);
            while (current != null && current != method) {
                if (current instanceof SynchronizedStmt outer) {
                    add(nestings, lockName(outer.getExpression()), inner, method, block);
                }
                current = current.getParentNode().orElse(null);
            }
            if (method.isSynchronized()) {
                add(nestings, THIS, inner, method, block);
            }
        }
    }

    // Синхронный вызов вспомогательного метода не освобождает мониторы вызывающего.
    private void collectHelperLocks(
            ClassOrInterfaceDeclaration type, MethodDeclaration method, List<Nesting> nestings) {
        if (!method.isSynchronized() && method.findFirst(SynchronizedStmt.class).isEmpty()) {
            return;
        }
        for (MethodCallExpr call : method.findAll(MethodCallExpr.class)) {
            if (Nodes.isInNestedScope(call, method)) {
                continue;
            }
            Set<String> held = new HashSet<>();
            if (method.isSynchronized() && !method.isStatic()) {
                held.add(THIS);
            }
            for (Node p = call.getParentNode().orElse(null);
                    p != null && p != method;
                    p = p.getParentNode().orElse(null)) {
                if (p instanceof SynchronizedStmt s && Nodes.isInside(call, s.getBody())) {
                    held.add(lockName(s.getExpression()));
                }
            }
            if (held.isEmpty()) {
                continue;
            }
            HashSet<String> acquired = new HashSet<String>();
            helperMonitors(type, call, acquired, new HashSet<>(), 3);
            for (String outer : held) {
                for (String inner : acquired) {
                    add(nestings, outer, inner, method, call);
                }
            }
        }
    }

    private void helperMonitors(
            ClassOrInterfaceDeclaration type, MethodCallExpr call, Set<String> result, Set<String> visited, int depth) {
        if (depth == 0 || call.getScope().filter(e -> !e.isThisExpr()).isPresent()) {
            return;
        }
        List<MethodDeclaration> targets = type.getMethodsByName(call.getNameAsString()).stream()
                .filter(m -> m.getParameters().size() == call.getArguments().size())
                .toList();
        if (targets.size() != 1) {
            return;
        }
        MethodDeclaration helper = targets.getFirst();
        if (!(helper.isPrivate() || helper.isFinal() || type.isFinal())
                || helper.isStatic()
                || TransactionScopes.isAsync(helper)
                || !visited.add(helper.getSignature().asString())) {
            return;
        }
        if (helper.isSynchronized()) {
            result.add(THIS);
        }
        for (SynchronizedStmt sync : helper.findAll(SynchronizedStmt.class)) {
            if (Nodes.isInNestedScope(sync, helper)) {
                continue;
            }
            String name = lockName(sync.getExpression());
            if (name.equals(THIS) || type.getFieldByName(name).isPresent()) {
                result.add(name);
            }
        }
        for (MethodCallExpr nested : helper.findAll(MethodCallExpr.class)) {
            if (!Nodes.isInNestedScope(nested, helper)) {
                helperMonitors(type, nested, result, visited, depth - 1);
            }
        }
    }

    private record Order(String outer, String inner) {}

    private record Held(ControlFlow.Block block, Map<String, Integer> counts) {}

    // Держим отдельные множества захваченных замков на альтернативных путях.
    private void collectExplicitLocks(MethodDeclaration method, List<Nesting> nestings) {
        if (method.getBody().isEmpty()
                || method.findFirst(
                                MethodCallExpr.class,
                                c -> acquire(c) && c.getScope().isPresent() && !Nodes.isInNestedScope(c, method))
                        .isEmpty()) {
            return;
        }
        ControlFlow graph = new ControlFlow(method.getBody().get());
        if (!graph.complete()) {
            return;
        }
        ArrayDeque<LockOrderInversionRule.Held> queue = new ArrayDeque<Held>();
        queue.add(new Held(graph.entry(), Map.of()));
        HashSet<LockOrderInversionRule.Held> visited = new HashSet<Held>();
        while (!queue.isEmpty() && visited.size() < 1024) {
            Held current = queue.removeFirst();
            if (!visited.add(current)) {
                continue;
            }
            Map<String, Integer> held = new LinkedHashMap<>(current.counts);
            Node node = current.block.node();
            if (node != null) {
                for (MethodCallExpr call : node.findAll(MethodCallExpr.class)) {
                    if (call.getScope().isEmpty()
                            || !call.getArguments().isEmpty()
                            || Nodes.isInNestedScope(call, method)) {
                        continue;
                    }
                    if (!acquire(call) && !UNLOCK.equals(call.getNameAsString())) {
                        continue;
                    }
                    String lock = lockName(call.getScope().get());
                    if (acquire(call)) {
                        if (!held.containsKey(lock)) {
                            held.keySet().forEach(outer -> add(nestings, outer, lock, method, call));
                        }
                        held.merge(lock, 1, (a, b) -> Math.min(3, a + b));
                    } else {
                        held.computeIfPresent(lock, (k, n) -> n <= 1 ? null : n - 1);
                    }
                }
            }
            for (Block next : current.block.next()) {
                queue.add(new Held(next, Map.copyOf(held)));
            }
        }
    }

    private boolean acquire(MethodCallExpr call) {
        return LOCK.equals(call.getNameAsString()) || LOCK_INTERRUPTIBLY.equals(call.getNameAsString());
    }

    private void add(List<Nesting> nestings, String outer, String inner, MethodDeclaration method, Node place) {
        if (!outer.equals(inner) && !outer.isEmpty() && !inner.isEmpty()) {
            nestings.add(new Nesting(outer, inner, method.getNameAsString(), place));
        }
    }

    private String lockName(Expression expression) {
        if (Nodes.unwrap(expression).isNameExpr()
                && LocalTypes.findDeclaration(expression).orElse(null) instanceof VariableDeclarator v
                && v.getParentNode().orElse(null) instanceof com.github.javaparser.ast.expr.VariableDeclarationExpr) {
            Optional<MethodDeclaration> method = expression.findAncestor(MethodDeclaration.class);
            if (method.isPresent()
                    && method.get()
                            .findFirst(
                                    AssignExpr.class,
                                    a -> a.getTarget().isNameExpr()
                                            && a.getTarget()
                                                    .asNameExpr()
                                                    .getNameAsString()
                                                    .equals(v.getNameAsString()))
                            .isPresent()) {
                return "";
            }
            if (v.getInitializer().isEmpty() || v.getInitializer().get().isObjectCreationExpr()) {
                return "";
            }
            expression = v.getInitializer().get();
        }
        String text = Nodes.unwrap(expression).toString();
        return text.startsWith(THIS_PREFIX) ? text.substring(THIS_PREFIX.length()) : text;
    }

    private int line(Node node) {
        return node.getBegin().map(position -> position.line).orElse(0);
    }
}
