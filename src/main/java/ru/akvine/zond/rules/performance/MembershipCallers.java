package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.performance.MembershipSources.Origin;
import ru.akvine.zond.rules.performance.MembershipSources.Repeated;
import ru.akvine.zond.rules.support.ArgumentFacts;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.ReturnedCallbacks;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.IndirectCalls;
import ru.akvine.zond.rules.support.LazyPipeline;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodReferences;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/** От тела поиска до места повторного вызова. Передача разных списков для каждой строки не образует такой путь. */
public final class MembershipCallers {
    private static final int MAX_DEPTH = 8;
    private static final int MAX_STATES = 128;
    private final List<SourceFile> sources;
    private final MembershipSources inputs;
    private final MembershipIterations iterations;
    private final MembershipContext context;
    private CallGraph.Invocations graph;

    public MembershipCallers(List<SourceFile> sources, MembershipSources inputs, MembershipIterations iterations) {
        this.sources = sources;
        this.inputs = inputs;
        this.iterations = iterations;
        this.context = new MembershipContext(sources, inputs);
    }

    /** При обращении к полю важен владелец, например, один catalogue или разные row.catalogue. */
    public record Binding(Origin origin, Node anchor) {
        public Binding(Origin origin) {
            this(origin, origin.anchor());
        }

        public boolean transferable(MethodDeclaration method) {
            if (anchor instanceof Parameter parameter) {
                return parameter.getParentNode().orElse(null) == method && !ConstantValues.isReassigned(parameter);
            }
            return anchor.getParentNode().orElse(null) instanceof FieldDeclaration;
        }
    }

    public record Step(MethodDeclaration method, Binding binding, Step next, Expression call, int depth) {
        public List<Expression> path(Expression entry) {
            List<Expression> calls = new ArrayList<>(depth + 1);
            calls.add(entry);
            for (Step step = this; step.call() != null; step = step.next()) {
                calls.add(step.call());
            }
            return List.copyOf(calls);
        }
    }

    public Repeated inLoop(Origin origin, Node loop) {
        return context.inLoop(origin, loop, List.of());
    }

    public Repeated repeated(Node usage, Origin origin, Predicate<Repeated> accepts) {
        if (!(Nodes.invocationOwner(usage).orElse(null) instanceof MethodDeclaration method)
                || Nodes.isInNestedScope(usage, method) || TestClasses.isInside(method)) {
            return null;
        }
        Binding start = new Binding(origin);
        if (!start.transferable(method)) {
            return null;
        }
        if (graph == null) {
            graph = CallGraph.invocations(sources);
        }
        Deque<Step> pending = new ArrayDeque<>();
        pending.add(new Step(method, start, null, null, 0));
        Map<Node, Set<Node>> visited = new IdentityHashMap<>();
        int count = 0;
        while (!pending.isEmpty() && count++ < MAX_STATES) {
            Step step = pending.removeFirst();
            if (!visited.computeIfAbsent(step.method(), ignored -> Collections.newSetFromMap(new IdentityHashMap<>()))
                    .add(step.binding().anchor())) {
                continue;
            }
            Repeated reference = reference(step, accepts);
            if (reference != null) {
                return reference;
            }
            for (CallGraph.Invocation entry : graph.uniqueCallsTo(step.method())) {
                MethodCallExpr call = entry.site();
                if (TestClasses.isInside(call) || LazyPipeline.insideDormantCallback(call)
                        || ConstantValues.isUnreachable(call, null)) {
                    continue;
                }
                Binding bound = bind(step, call);
                if (bound == null) {
                    continue;
                }
                Node loop = iterations.repeated(call, bound.anchor());
                if (loop != null && bound.origin().shared(call, loop)) {
                    Repeated match = context.inLoop(bound.origin(), loop, step.path(call));
                    if (match != null && accepts.test(match)) {
                        return match;
                    }
                }
                if (step.depth() + 1 < MAX_DEPTH && entry.caller() instanceof MethodDeclaration caller
                        && !Nodes.isInNestedScope(call, caller) && bound.transferable(caller)) {
                    pending.addLast(new Step(caller, bound, step, call, step.depth() + 1));
                }
            }
        }
        return null;
    }

    /** Привязка параметра происходит при создании функции. Число вызовов даёт место её применения. */
    public List<Repeated> returned(Expression function, MethodDeclaration method, Origin origin) {
        Binding captured = new Binding(origin);
        if (!captured.transferable(method) || TestClasses.isInside(method)
                || ConstantValues.isUnreachable(function, method)) {
            return List.of();
        }
        if (graph == null) {
            graph = CallGraph.invocations(sources);
        }
        List<Repeated> results = new ArrayList<>();
        Set<MethodCallExpr> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Deque<Step> work = new ArrayDeque<>();
        work.add(new Step(method, captured, null, null, 0));
        while (!work.isEmpty() && visited.size() < MAX_STATES) {
            Step step = work.removeFirst();
            for (CallGraph.Invocation invocation : graph.uniqueCallsTo(step.method())) {
                MethodCallExpr call = invocation.site();
                if (visited.size() >= MAX_STATES || !visited.add(call) || TestClasses.isInside(call)
                        || ConstantValues.isUnreachable(call, null) || LazyPipeline.insideDormantCallback(call)) {
                    continue;
                }
                Binding actual = bind(step, call);
                if (actual == null || !new ArgumentFacts().invoke(call, step.method()).reachable(
                        step.call() == null ? function : step.call(), step.method())) {
                    continue;
                }
                Node loop = iterations.callback(call, actual.anchor());
                if (loop != null && actual.origin().shared(call, loop)) {
                    Repeated match = context.inLoop(actual.origin(), loop, step.path(call));
                    if (match != null) {
                        results.add(match);
                    }
                }
                if (step.depth() + 1 < MAX_DEPTH && invocation.caller() instanceof MethodDeclaration caller
                        && actual.transferable(caller) && ReturnedCallbacks.returnedBy(call, caller)) {
                    work.addLast(new Step(caller, actual, step, call, step.depth() + 1));
                }
            }
        }
        return results;
    }

    public Repeated reference(Step step, Predicate<Repeated> accepts) {
        Binding binding = step.binding();
        if (!(binding.anchor().getParentNode().orElse(null) instanceof FieldDeclaration field)) {
            return null;
        }
        for (MethodReferenceExpr site : IndirectCalls.of(sources).referencesTo(step.method())) {
            if (TestClasses.isInside(site) || ConstantValues.isUnreachable(site, null)) {
                continue;
            }
            Binding actual = binding;
            if (!field.isStatic() && !site.getScope().isThisExpr() && !site.getScope().isSuperExpr()) {
                String name = MethodReferences.receiverName(site);
                Node owner = name.isEmpty() ? null : LocalTypes.findDeclaration(site, name).orElse(null);
                actual = context.owner(binding.origin(), owner);
            }
            if (actual == null) {
                continue;
            }
            Node loop = iterations.repeated(site, actual.anchor());
            if (loop != null && actual.origin().shared(site, loop)) {
                Repeated match = context.inLoop(actual.origin(), loop, step.path(site));
                if (match != null && accepts.test(match)) {
                    return match;
                }
            }
        }
        return null;
    }

    public Binding bind(Step step, MethodCallExpr call) {
        Binding binding = step.binding();
        Node anchor = binding.anchor();
        if (anchor instanceof Parameter parameter) {
            int position = step.method().getParameters().indexOf(parameter);
            if (position < 0 || position >= call.getArguments().size()
                    || parameter.isVarArgs() && call.getArguments().size() != position + 1) {
                return null;
            }
            Expression argument = call.getArgument(position);
            if (anchor != binding.origin().declaration()) {
                return owner(binding.origin(), argument);
            }
            Origin actual = inputs.expression(argument, binding.origin().access(), call, 0);
            return actual == null ? null : new Binding(actual);
        }
        FieldDeclaration field = (FieldDeclaration) anchor.getParentNode().orElseThrow();
        if (!field.isStatic() && !step.method().isStatic() && call.getScope().isPresent()) {
            Expression receiver = Nodes.unwrap(call.getScope().orElseThrow());
            if (!receiver.isThisExpr() && !receiver.isSuperExpr()) {
                return owner(binding.origin(), receiver);
            }
        }
        return inputs.shortAssignment(anchor, call) ? null : binding;
    }

    public Binding owner(Origin origin, Expression receiver) {
        Node holder = LocalTypes.aliasRoot(receiver).orElse(null);
        return context.owner(origin.on(holder), holder);
    }
}
