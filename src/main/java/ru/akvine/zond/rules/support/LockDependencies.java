package ru.akvine.zond.rules.support;

import static ru.akvine.zond.rules.support.Evidence.*;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import java.util.*;
import ru.akvine.zond.models.AnalysisRun;

/** Межпроцедурный граф владения и ожидания. Узлы задач отделены от узлов мониторов. */
public final class LockDependencies {
    private record Edge(String from, String to, Node site, boolean boundary) {}

    private record Order(String from, String to) {}

    private final Map<Order, Set<String>> guards = new HashMap<>();

    private record Held(Set<String> explicit) {}

    private final Map<String, List<Edge>> graph = new TreeMap<>();
    private final Set<String> pairs = new HashSet<>();
    private final Set<Node> stack = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Review scan;
    private final Set<MethodDeclaration> relevant;
    private final Set<MethodDeclaration> mayAcquire;
    private int budget;

    private LockDependencies(Review scan, Set<MethodDeclaration> relevant, Set<MethodDeclaration> mayAcquire) {
        this.scan = scan;
        this.relevant = relevant;
        this.mayAcquire = mayAcquire;
    }

    public static void inspect(Review scan) {
        List<MethodDeclaration> monitors = scan.methods()
                .filter(m -> m.getBody().isPresent() && !m.isAbstract()
                        && (m.isSynchronized() || m.findFirst(SynchronizedStmt.class).isPresent()))
                .toList();
        List<MethodDeclaration> acquisitions = scan.calls("lock", "lockInterruptibly")
                .flatMap(call -> method(call).stream()).toList();
        if (monitors.isEmpty() && acquisitions.isEmpty()) {
            return;
        }
        // При вызове из-под монитора важны и снятие явной блокировки, и ожидание задачи.
        // Остальные ветви не изменяют состояние правила и не должны расходовать его бюджет.
        List<MethodDeclaration> effects = new ArrayList<>(monitors);
        effects.addAll(acquisitions);
        scan.calls("unlock").flatMap(call -> method(call).stream()).forEach(effects::add);
        scan.calls("get", "join").filter(call -> awaitedTask(call) != null)
                .flatMap(call -> method(call).stream()).forEach(effects::add);
        CallGraph calls = scan.graph();
        Set<MethodDeclaration> relevant = calls.callersReaching(effects);
        Set<MethodDeclaration> mayAcquire = calls.callersReaching(acquisitions);
        LockDependencies flow = new LockDependencies(scan, relevant, mayAcquire);
        Set<MethodDeclaration> roots = Collections.newSetFromMap(new IdentityHashMap<>());
        roots.addAll(monitors);
        roots.addAll(acquisitions);
        // Как и у прямого lock(), захват в помощнике может пережить его возврат.
        // Здесь нужны места, где после такого вызова может быть ещё одно ожидание.
        for (MethodDeclaration caller : mayAcquire) {
            if (calls.callsFrom(caller).stream().filter(c -> relevant.contains(c.target())).limit(2).count() == 2) {
                roots.add(caller);
            }
        }
        scan.methods().filter(roots::contains).forEach(m -> {
            flow.budget = 96;
            flow.visit(m, Set.of(), Map.of(), new Held(Set.of()));
        });
        for (DependencyCycles.Cycle<String, LockDependencies.Edge> c :
                DependencyCycles.find(flow.graph, Edge::to, Edge::site, 2)) {
            ArrayList<LockDependencies.Edge> path = new ArrayList<Edge>();
            for (int i = 1; i < c.path().size(); i++) {
                String to = c.path().get(i);
                flow.graph.get(c.path().get(i - 1)).stream()
                        .filter(e -> e.to.equals(to))
                        .max(Comparator.comparing(Edge::boundary))
                        .ifPresent(path::add);
            }
            if (path.stream().noneMatch(Edge::boundary)) {
                continue;
            }
            // Если каждое ребро защищено одним и тем же внешним монитором, эти ожидания несовместимы.
            Set<String> common = null;
            for (LockDependencies.Edge edge : path) {
                Set<String> locks = flow.guards.get(new Order(edge.from, edge.to));
                if (common == null) {
                    common = new HashSet<>(locks);
                } else {
                    common.retainAll(locks);
                }
            }
            if (common != null && !common.isEmpty()) {
                continue;
            }
            String detail = "Возможен цикл ожидания " + String.join(" → ", c.path());
            if (scan.explainPaths()) {
                scan.report(
                        c.last().site,
                        detail,
                        path.stream()
                                .map(e -> scan.step(e.site, e.from + " ожидает " + e.to, 0))
                                .toList());
            } else {
                scan.report(c.last().site, detail);
            }
        }
    }

    private void edge(Set<String> held, String next, Node site, boolean boundary) {
        if (next == null || held.contains(next)) {
            return;
        }
        for (String from : new TreeSet<>(held)) {
            Set<String> common = guards.computeIfAbsent(new Order(from, next), ignored -> new HashSet<>(held));
            common.retainAll(held);
            common.remove(from);
            if (!pairs.add(from + "|" + next + "|" + boundary)) {
                continue;
            }
            graph.computeIfAbsent(from, k -> new ArrayList<>()).add(new Edge(from, next, site, boundary));
        }
    }

    private String owner(Node n) {
        return n.findAncestor(ClassOrInterfaceDeclaration.class)
                .map(t -> t.getFullyQualifiedName().orElse(t.getNameAsString()))
                .orElse("");
    }

    private String lock(Expression expression, Map<Node, String> bindings, int depth) {
        if (expression == null || depth > 5) {
            return null;
        }
        Expression e = Nodes.unwrap(expression);
        if (e.isThisExpr()) {
            return owner(e) + ".this";
        }
        if (e.isClassExpr()) {
            return e.toString();
        }
        Node declaration = LocalTypes.findDeclaration(e).orElse(null);
        if (declaration != null && bindings.containsKey(declaration)) {
            return bindings.get(declaration);
        }
        if (declaration instanceof VariableDeclarator v) {
            if (v.getParentNode().orElse(null) instanceof FieldDeclaration f) {
                if (!f.isFinal() && !f.isStatic() && v.getInitializer().isEmpty()) {
                    return null;
                }
                return owner(f) + "." + v.getNameAsString();
            }
            if (v.getInitializer().isPresent()) {
                return lock(v.getInitializer().get(), bindings, depth + 1);
            }
        }
        if (e instanceof FieldAccessExpr field
                && field.getScope() instanceof NameExpr name
                && LocalTypes.findDeclaration(name).isEmpty()) {
            ClassOrInterfaceDeclaration type =
                    scan.classes().find(name.getNameAsString()).orElse(null);
            if (type != null
                    && type.getFieldByName(field.getNameAsString())
                            .filter(FieldDeclaration::isStatic)
                            .isPresent()) {
                return type.getFullyQualifiedName().orElse(type.getNameAsString()) + "." + field.getNameAsString();
            }
        }
        return null;
    }

    private Set<Held> visit(MethodDeclaration m, Set<String> outer, Map<Node, String> bindings, Held initial) {
        if (!relevant.contains(m) || m.getBody().isEmpty() || stack.contains(m)) {
            return Set.of(initial);
        }
        if (budget-- <= 0 || stack.size() >= 7) {
            AnalysisRun.limit(m, "Глубина поиска порядка блокировок");
            return Set.of(initial);
        }
        stack.add(m);
        try {
            HashSet<String> monitors = new HashSet<>(outer);
            if (m.isSynchronized()) {
                String monitor = owner(m) + (m.isStatic() ? ".class" : ".this");
                edge(union(monitors, initial.explicit), monitor, m, stack.size() > 1);
                monitors.add(monitor);
            }
            return MethodIR.of(m.getBody().get())
                    .propagate(initial, (ins, state) -> {
                        if (ins.node() == null) {
                            return Set.of(state);
                        }
                        Set<String> scoped = new HashSet<>(monitors);
                        for (Node p = ins.node();
                                p != null && p != m;
                                p = p.getParentNode().orElse(null)) {
                            if (p instanceof SynchronizedStmt s) {
                                String id = lock(s.getExpression(), bindings, 0);
                                if (id != null && ins.node() != s.getExpression()) {
                                    scoped.add(id);
                                }
                            }
                        }
                        if (ins.node().getParentNode().orElse(null) instanceof SynchronizedStmt sync
                                && sync.getExpression() == ins.node()) {
                            edge(
                                    union(scoped, state.explicit),
                                    lock(sync.getExpression(), bindings, 0),
                                    sync,
                                    stack.size() > 1);
                        }
                        Set<Held> facts = Set.of(state);
                        ArrayList<MethodCallExpr> calls = new ArrayList<>(ins.calls());
                        calls.sort(Comparator.comparing(c -> c.getEnd().orElse(com.github.javaparser.Position.HOME)));
                        for (MethodCallExpr c : calls) {
                            if (c.findAncestor(LambdaExpr.class).isPresent()
                                    || method(c).orElse(null) != m) {
                                continue;
                            }
                            Set<Held> next = new LinkedHashSet<>();
                            for (LockDependencies.Held f : facts) {
                                next.addAll(step(c, scoped, bindings, f));
                            }
                            facts = next;
                        }
                        return facts;
                    })
                    .orElse(Set.of(initial));
        } finally {
            stack.remove(m);
        }
    }

    private static Set<String> union(Set<String> a, Set<String> b) {
        Set<String> result = new HashSet<>(a);
        result.addAll(b);
        return result;
    }

    private static MethodCallExpr awaitedTask(MethodCallExpr call) {
        if (!call.getArguments().isEmpty() || !named(call, "get", "join")) {
            return null;
        }
        Expression scope = call.getScope().orElse(null);
        Expression source = scope == null ? null : LocalTypes.findInitializer(scope).orElse(scope);
        if (source instanceof MethodCallExpr task && named(task, "submit", "runAsync", "supplyAsync")
                && !task.getArguments().isEmpty() && task.getArgument(0) instanceof LambdaExpr
                && (task == scope || before(task, call))) {
            return task;
        }
        return null;
    }

    private Set<Held> step(MethodCallExpr c, Set<String> monitors, Map<Node, String> bindings, Held state) {
        Set<String> held = union(monitors, state.explicit);
        if (named(c, "lock", "lockInterruptibly", "unlock") && c.getArguments().isEmpty()) {
            String id = lock(c.getScope().orElse(null), bindings, 0);
            if (id == null) {
                return Set.of(state);
            }
            HashSet<String> next = new HashSet<>(state.explicit);
            if (named(c, "unlock")) {
                next.remove("lock(" + id + ")");
            } else {
                edge(held, "lock(" + id + ")", c, stack.size() > 1);
                next.add("lock(" + id + ")");
            }
            return Set.of(new Held(Set.copyOf(next)));
        }
        if (!held.isEmpty() && named(c, "get", "join") && c.getArguments().isEmpty()) {
            MethodCallExpr task = awaitedTask(c);
            if (task != null) {
                LambdaExpr worker = task.getArgument(0).asLambdaExpr();
                String wait = "задача " + owner(task) + " "
                        + task.getBegin().map(p -> p.line + "." + p.column).orElse("?");
                edge(held, wait, c, true);
                for (SynchronizedStmt sync : worker.findAll(SynchronizedStmt.class)) {
                    edge(Set.of(wait), lock(sync.getExpression(), bindings, 0), sync, true);
                }
                for (MethodCallExpr op : inside(worker)
                        .filter(o -> o.findAncestor(LambdaExpr.class).orElse(null) == worker)
                        .toList()) {
                    if (named(op, "lock", "lockInterruptibly")) {
                        String id = lock(op.getScope().orElse(null), bindings, 0);
                        if (id != null) {
                            edge(Set.of(wait), "lock(" + id + ")", op, true);
                        }
                    } else {
                        target(scan, op)
                                .filter(t -> !TransactionScopes.isAsync(t))
                                .ifPresent(t -> visit(t, Set.of(wait), arguments(t, op, bindings), new Held(Set.of())));
                    }
                }
            }
        }
        MethodDeclaration target = target(scan, c).orElse(null);
        if (target == null || !relevant.contains(target) || TransactionScopes.isAsync(target)) {
            return Set.of(state);
        }
        if (held.isEmpty() && !mayAcquire.contains(target)
                && c.getArguments().stream().noneMatch(a -> lock(a, bindings, 0) != null)) {
            return Set.of(state);
        }
        return visit(target, monitors, arguments(target, c, bindings), state);
    }

    private Map<Node, String> arguments(MethodDeclaration target, MethodCallExpr call, Map<Node, String> previous) {
        IdentityHashMap<Node, String> next = new IdentityHashMap<Node, String>();
        for (int i = 0;
                i < Math.min(target.getParameters().size(), call.getArguments().size());
                i++) {
            String key = lock(call.getArgument(i), previous, 0);
            if (key != null) {
                next.put(target.getParameter(i), key);
            }
        }
        return next;
    }
}
