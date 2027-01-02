package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.CallbackLoops;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LazyPipeline;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.MethodReferences;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

/** Ищет ближайший повторяющийся вызов. Ссылки и лямбды учитываются только при их выполнении. */
public final class RepeatedExecutions {
    private static final int MAX_CALLS = 72;
    private static final int MAX_DEPTH = 5;
    private final CallbackLoops loops;
    private final CallGraph graph;
    private final Predicate<Node> ordinary;
    private final Map<MethodDeclaration, Optional<Origin>> origins = new IdentityHashMap<>();
    private Map<MethodDeclaration, Origin> references;

    public record Origin(Node site, String place, boolean exact, List<Node> intermediate) {
        public Origin(Node site, String place, boolean exact) {
            this(site, place, exact, List.of());
        }
    }

    public record Step(MethodDeclaration method, boolean exact, int depth, Step previous, Node edge) {
        public List<Node> intermediate() {
            if (edge == null) {
                return List.of();
            }
            List<Node> path = new java.util.ArrayList<>(depth);
            for (Step step = this; step.edge() != null; step = step.previous()) {
                path.add(step.edge());
            }
            return List.copyOf(path);
        }
    }

    public RepeatedExecutions(CallGraph graph, int targetJava) {
        this(graph, targetJava, CodeContexts::isRepeatedOverData);
    }

    public RepeatedExecutions(CallGraph graph, int targetJava, Predicate<Node> ordinary) {
        this.ordinary = ordinary;
        this.graph = graph;
        this.loops = new CallbackLoops(targetJava);
    }

    public static boolean active(Expression site) {
        return !ConstantValues.isUnreachable(site, null) && !LazyPipeline.insideDormantCallback(site)
                && !TestClasses.isInside(site);
    }

    public boolean repeated(MethodCallExpr call) {
        return repeated((Expression) call);
    }

    public boolean repeated(Expression call) {
        if (call instanceof MethodReferenceExpr reference) {
            return repeated(reference);
        }
        return loops.overData(call, ordinary) && !Loops.endsIteration(call)
                && loops.mayRepeat(call);
    }

    public boolean repeated(MethodReferenceExpr reference) {
        return loops.operation(reference).isPresent() && loops.mayRepeat(reference);
    }

    public Optional<Origin> throughCaller(MethodCallExpr call) {
        return throughCaller((Expression) call);
    }

    public Optional<Origin> throughCaller(Expression call) {
        if (CodeContexts.isStartup(call) || CodeContexts.isDeferred(call)) {
            return Optional.empty();
        }
        return Nodes.invocationOwner(call).filter(MethodDeclaration.class::isInstance)
                .map(MethodDeclaration.class::cast).flatMap(this::origin);
    }

    public Optional<Origin> origin(MethodDeclaration method) {
        return origins.computeIfAbsent(method, this::find);
    }

    public Optional<Origin> find(MethodDeclaration start) {
        Set<MethodDeclaration> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        Deque<Step> work = new ArrayDeque<>();
        work.add(new Step(start, true, 0, null, null));
        int remaining = MAX_CALLS;
        while (!work.isEmpty()) {
            Step step = work.removeFirst();
            if (!seen.add(step.method())) {
                continue;
            }
            Origin reference = references().get(step.method());
            if (reference != null) {
                return Optional.of(new Origin(reference.site(), reference.place(), reference.exact() && step.exact(), step.intermediate()));
            }
            for (CallGraph.Call edge : graph.callsTo(step.method())) {
                if (--remaining < 0) {
                    return Optional.empty();
                }
                MethodCallExpr call = edge.site();
                if (edge.caller() == step.method() || !active(call) || CodeContexts.isStartup(call)) {
                    continue;
                }
                boolean exact = step.exact() && graph.isExact(call);
                if (repeated(call)) {
                    return Optional.of(new Origin(call, place(edge.caller()), exact, step.intermediate()));
                }
                if (step.depth() + 1 < MAX_DEPTH && !CodeContexts.isDeferred(call) && !seen.contains(edge.caller())) {
                    work.addLast(new Step(edge.caller(), exact, step.depth() + 1, step, call));
                }
            }
        }
        return Optional.empty();
    }

    public Map<MethodDeclaration, Origin> references() {
        if (references != null) {
            return references;
        }
        references = new IdentityHashMap<>();
        ProjectClasses classes = ProjectClasses.of(graph.sources());
        for (SourceFile source : graph.sources()) {
            for (MethodReferenceExpr reference : source.nodesOf(MethodReferenceExpr.class)) {
                if (!repeated(reference) || !active(reference) || CodeContexts.isStartup(reference)) {
                    continue;
                }
                List<MethodDeclaration> targets = MethodReferences.targets(reference, classes);
                for (MethodDeclaration target : targets) {
                    String caller = reference.findAncestor(MethodDeclaration.class)
                            .map(RepeatedExecutions::place).orElse("инициализация поля");
                    references.putIfAbsent(target, new Origin(reference, caller, targets.size() == 1));
                }
            }
        }
        return references;
    }

    public static String place(MethodDeclaration caller) {
        return caller.findAncestor(TypeDeclaration.class)
                .map(type -> ((TypeDeclaration<?>) type).getNameAsString() + ".")
                .orElse("") + caller.getNameAsString();
    }
}
