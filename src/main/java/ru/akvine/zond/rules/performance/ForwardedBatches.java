package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import ru.akvine.zond.rules.support.BatchArgument;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.DatabaseIterations;
import ru.akvine.zond.rules.support.DatabasePartitions;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Для одного вызова из цикла определяет, какой параметр доходит до операции целой пачкой.
 * На пересечении путей оставляет только параметры, получающие пачку на каждом из них.
 */
public final class ForwardedBatches {
    private static final int MAX_EDGES = 128;
    private final CallGraph graph;
    private final Node site;
    private final MethodDeclaration target;
    private final int depth;
    private final Predicate<Expression> source;
    private final Function<Expression, BatchArgument.Transfer> conversion;
    private Map<MethodDeclaration, Set<Parameter>> parameters;

    public record Step(MethodDeclaration method, int depth) {
    }

    public ForwardedBatches(CallGraph graph, Node site, MethodDeclaration target, int depth) {
        this(graph, site, target, depth, null, expression -> null);
    }

    public ForwardedBatches(CallGraph graph, Node site, MethodDeclaration target, int depth,
                            Predicate<Expression> source, Function<Expression, BatchArgument.Transfer> conversion) {
        this.source = source;
        this.conversion = conversion;
        this.graph = graph;
        this.site = site;
        this.target = target;
        this.depth = depth;
    }

    public boolean covers(Node operation) {
        if (!(operation instanceof MethodCallExpr call) || call.getArguments().isEmpty()) {
            return false;
        }
        Set<Parameter> batches = parametersOf(call);
        return !batches.isEmpty() && call.getArguments().stream().anyMatch(argument ->
                BatchArgument.matches(argument, expression -> parameter(expression, batches), conversion));
    }

    public Set<Parameter> parametersOf(MethodCallExpr call) {
        if (parameters == null) {
            parameters = trace();
        }
        if (parameters.isEmpty() || DatabaseIterations.overData(call)) {
            return Set.of();
        }
        return Nodes.enclosingCallable(call).map(parameters::get).orElse(Set.of());
    }

    public Map<MethodDeclaration, Set<Parameter>> trace() {
        Set<Parameter> first;
        if (site instanceof MethodCallExpr call) {
            if (call.getArguments().isEmpty()) {
                return Map.of();
            }
            Predicate<Expression> input = source == null ? DatabasePartitions.sourceOf(call) : source;
            if (input == null) {
                return Map.of();
            }
            first = bind(call, target, input);
        } else if (site instanceof MethodReferenceExpr reference && target.getParameters().size() == 1
                && (source != null || DatabasePartitions.consumesBatch(reference))) {
            first = identitySet();
            first.add(target.getParameter(0));
        } else {
            return Map.of();
        }
        if (first.isEmpty()) {
            return Map.of();
        }
        Map<MethodDeclaration, Set<Parameter>> result = new IdentityHashMap<>();
        result.put(target, first);
        ArrayDeque<Step> work = new ArrayDeque<>();
        work.add(new Step(target, 1));
        int remaining = MAX_EDGES;
        while (!work.isEmpty()) {
            Step current = work.removeFirst();
            if (current.depth() >= depth) {
                continue;
            }
            Set<Parameter> incoming = result.get(current.method());
            for (CallGraph.Call edge : graph.callsFrom(current.method())) {
                if (--remaining < 0) {
                    return Map.of();
                }
                if (edge.target().getBody().isEmpty() || DatabaseIterations.excluded(edge.site())) {
                    continue;
                }
                Set<Parameter> next = incoming.isEmpty() || DatabaseIterations.overData(edge.site())
                        ? identitySet() : bind(edge.site(), edge.target(), expression -> parameter(expression, incoming));
                Set<Parameter> known = result.putIfAbsent(edge.target(), next);
                if (known == null || known.retainAll(next)) {
                    work.addLast(new Step(edge.target(), current.depth() + 1));
                }
            }
        }
        return result;
    }

    public static boolean parameter(Expression expression, Set<Parameter> batch) {
        return expression.isNameExpr() && LocalTypes.findDeclaration(expression).orElse(null) instanceof Parameter parameter
                && batch.contains(parameter) && !ConstantValues.isReassigned(parameter);
    }

    public Set<Parameter> bind(MethodCallExpr call, MethodDeclaration method, Predicate<Expression> input) {
        Set<Parameter> accepted = identitySet();
        if (call.getArguments().size() != method.getParameters().size()) {
            return accepted;
        }
        for (int i = 0; i < method.getParameters().size(); i++) {
            Parameter formal = method.getParameter(i);
            if (!formal.isVarArgs() && BatchArgument.matches(call.getArgument(i), input, conversion)) {
                accepted.add(formal);
            }
        }
        return accepted;
    }

    public static Set<Parameter> identitySet() {
        return Collections.newSetFromMap(new IdentityHashMap<>());
    }
}
