package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.ArgumentFacts;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.CallbackLoops;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.IterationIndex;
import ru.akvine.zond.rules.support.IterationUse;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.StreamBindings;
import ru.akvine.zond.rules.support.StreamBindings.Path;
import ru.akvine.zond.rules.support.StreamSources.Origin;

import java.util.List;

/** Требуем один и тот же путь от создания потока до многократного выполнения операции. */
public final class IoExecutions {
    private static final int MAX_CALLS = 72;
    private static final int MAX_DEPTH = 6;
    private final CallGraph graph;
    private final StreamBindings bindings;
    private final CallbackLoops loops;
    private final RepeatedExecutions repeated;
    private final CallGraph.Invocations entries;

    public IoExecutions(List<SourceFile> sources, int targetJava) {
        this.graph = CallGraph.of(sources);
        this.bindings = new StreamBindings(graph);
        this.loops = new CallbackLoops(targetJava);
        this.repeated = new RepeatedExecutions(graph, targetJava);
        this.entries = CallGraph.invocations(sources);
    }

    public record Proof(Origin origin, Node iteration, boolean exact, Path path) {
        public void describe(DataSteps steps, Expression operation, boolean wrapper) {
            steps.add(origin.creation(), "создание источника или приёмника данных");
            if (!wrapper) {
                steps.add(iteration, "повторное выполнение");
            }
            for (Path frame = path; frame != null; frame = frame.previous()) {
                steps.add(frame.call().getName(), "вызов " + frame.call().getNameAsString() + "(...)");
            }
            steps.add(operation, wrapper ? "использование без буферизации" : "передача одной единицы данных");
        }
    }

    public Proof transfer(MethodCallExpr call) {
        Expression receiver = call.getScope().orElseThrow();
        Proof proof = new Trace(receiver, call).find(call, null, iteration(call), true, 0);
        if (proof == null || !TransferSize.single(call, proof.origin().kind(), bindings.locals(call))) {
            return null;
        }
        return proof;
    }

    public Proof wrapper(Expression input) {
        return new Trace(input, null).find(input, null, input, true, 0);
    }

    public Node iteration(MethodCallExpr call) {
        if (!loops.overData(call, Loops::isRepeated) || Loops.endsIteration(call) || !loops.mayRepeat(call)) {
            return null;
        }
        Node scope = Loops.enclosingIteration(call).orElse(null);
        if (scope == null) {
            return CallbackLoops.enclosingFunction(call);
        }
        if (IterationUse.small(call) || IterationBounds.isSmallIteration(scope) && !Loops.isRepeated(scope)) {
            return null;
        }
        return scope;
    }

    public static boolean small(Node iteration, ArgumentFacts facts) {
        IterationIndex index = IterationIndex.of(iteration);
        if (index == null || !index.ascending() || index.bound() == null || index.start() < 0 || index.partial()) {
            return false;
        }
        Object value = facts.constant(index.bound()).orElse(null);
        return value instanceof Number number && number.longValue() >= 0
                && number.longValue() - index.start() < IterationBounds.SMALL_INPUT;
    }

    public final class Trace {
        private final Expression input;
        private final MethodCallExpr operation;
        private int remaining = MAX_CALLS;

        public Trace(Expression input, MethodCallExpr operation) {
            this.input = input;
            this.operation = operation;
        }

        public Proof find(Expression site, Path path, Node iteration, boolean exact, int depth) {
            StreamBindings.Search search = bindings.new Search();
            Origin origin = search.source(input, path, 0);
            if (origin != null && iteration != null) {
                return Path.reachable(path, input) ? new Proof(origin, iteration, exact, path) : null;
            }
            if (origin == null && !search.needsCaller() || depth >= MAX_DEPTH
                    || !(Nodes.invocationOwner(site).orElse(null) instanceof MethodDeclaration method)
                    || Path.invocation(path, method) != null) {
                return null;
            }
            if (iteration == null && CodeContexts.isDeferred(site)) {
                return null;
            }
            for (CallGraph.Invocation edge : entries.uniqueCallsTo(method)) {
                if (--remaining < 0) {
                    return null;
                }
                MethodCallExpr caller = edge.site();
                if (edge.caller() == method || Path.invocation(path, edge.caller()) != null
                        || !RepeatedExecutions.active(caller)) {
                    continue;
                }
                Path entered = new Path(method, caller, path);
                ArgumentFacts facts = Path.facts(entered, method);
                if (!facts.reachable(site, method)) {
                    continue;
                }
                Node loop = iteration;
                if (operation != null && loop != null && Nodes.isInside(loop, method) && small(loop, facts)) {
                    loop = null;
                }
                Proof proof = find(caller, entered, loop == null ? iteration(caller) : loop,
                        exact && graph.isExact(caller), depth + 1);
                if (proof != null) {
                    return proof;
                }
            }
            if (origin != null && iteration == null) {
                RepeatedExecutions.Origin reference = repeated.references().get(method);
                if (reference != null && reference.site() instanceof MethodReferenceExpr siteReference) {
                    return new Proof(origin, siteReference, exact && reference.exact(), path);
                }
            }
            return null;
        }
    }
}
