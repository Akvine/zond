package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.DatabasePartitions;

import java.util.Set;
import java.util.function.Predicate;

/** От источника итерации до аргумента конкретного запроса. Для нескольких операций одного помощника путь общий. */
public final class NetworkBatches {
    public enum Kind {
        INDIVIDUAL, PARTITION, GROUP
    }

    private final CallGraph graph;
    private final Node site;
    private final MethodDeclaration target;
    private final int depth;
    private Kind kind;
    private Predicate<Expression> source;
    private ForwardedBatches trace;

    public NetworkBatches(CallGraph graph, Node site, MethodDeclaration target, int depth) {
        this.graph = graph;
        this.site = site;
        this.target = target;
        this.depth = depth;
    }

    public static Kind direct(Node site, CallGraph graph) {
        return new NetworkBatches(graph, site, null, 0).classify(site);
    }

    public Kind classify(Node operation) {
        if (kind == null) {
            kind = detect();
        }
        if (kind == Kind.INDIVIDUAL) {
            return kind;
        }
        if (site == operation && operation instanceof MethodReferenceExpr) {
            return kind;
        }
        if (!(operation instanceof MethodCallExpr call) || call.getArguments().isEmpty()) {
            return Kind.INDIVIDUAL;
        }
        Predicate<Expression> input = source;
        if (target != null) {
            if (trace == null) {
                trace = new ForwardedBatches(graph, site, target, depth, source, NetworkPayload::transfer);
            }
            Set<Parameter> batches = trace.parametersOf(call);
            if (batches.isEmpty()) {
                return Kind.INDIVIDUAL;
            }
            input = expression -> ForwardedBatches.parameter(expression, batches);
        }
        return NetworkPayload.carries(call, graph, input) ? kind : Kind.INDIVIDUAL;
    }

    public Kind detect() {
        if (site instanceof MethodCallExpr call && !call.getArguments().isEmpty()) {
            source = DatabasePartitions.sourceOf(call);
        } else if (site instanceof MethodReferenceExpr reference) {
            if (DatabasePartitions.consumesBatch(reference)) {
                source = expression -> true;
            }
        } else {
            return Kind.INDIVIDUAL;
        }
        if (source != null) {
            return Kind.PARTITION;
        }
        source = GroupedValues.sourceOf(site, graph);
        return source == null ? Kind.INDIVIDUAL : Kind.GROUP;
    }
}
