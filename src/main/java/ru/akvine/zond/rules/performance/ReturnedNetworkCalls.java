package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.CallChains;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.CallbackLoops;
import ru.akvine.zond.rules.support.DataCallbacks;
import ru.akvine.zond.rules.support.DataTraversal;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.OperationReachability;
import ru.akvine.zond.rules.support.ReturnedCallbacks;
import ru.akvine.zond.rules.support.ReturnedCallbacks.Invocation;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;

/** Отдельно индексирует применение возвращённой функции. Фабрика может выполнять и свои запросы. */
public final class ReturnedNetworkCalls {
    private final Map<MethodCallExpr, List<Invocation>> handlers = new IdentityHashMap<>();
    private final CallGraph graph;

    public ReturnedNetworkCalls(CallGraph graph, CallbackLoops loops, int targetJava) {
        this.graph = graph;
        for (SourceFile source : graph.sources()) {
            for (LambdaExpr lambda : source.nodesOf(LambdaExpr.class)) {
                if (ReturnedCallbacks.returned(lambda) && Nodes.enclosingCallable(lambda).orElse(null) instanceof MethodDeclaration factory
                        && ReturnedCallbacks.returnedBy(lambda, factory)) {
                    index(factory, lambda, loops, targetJava);
                }
            }
        }
    }

    private void index(MethodDeclaration factory, LambdaExpr body, CallbackLoops loops, int targetJava) {
        for (CallGraph.Invocation creation : graph.invocationsTo(graph.sources(), factory, false)) {
            MethodCallExpr call = creation.site();
            if (graph.operations().simulated(call)) {
                continue;
            }
            for (DataTraversal traversal : DataCallbacks.executions(call, targetJava)) {
                if (loops.repeated(traversal)) {
                    handlers.computeIfAbsent(traversal.operation(), ignored -> new ArrayList<>())
                            .add(new Invocation(factory, call, body));
                }
            }
        }
    }

    public boolean repeated(MethodCallExpr operation) {
        return handlers.containsKey(operation);
    }

    public Optional<LoopOperation> describe(MethodCallExpr operation, int depth) {
        for (Invocation use : handlers.getOrDefault(operation, List.of())) {
            Optional<CallChains.Found> path = CallChains.operationFrom(graph,
                    OperationReachability.network(use.creation()), use.factory(), depth, edge -> false,
                    node -> NetworkResponse.describe(node, graph, operation), use::excludes);
            if (path.isPresent()) {
                CallChains.Found found = path.get();
                String action = "Обработчик в '" + operation.getNameAsString() + "(...)'";
                Confidence confidence = found.uncertainResource() ? Confidence.SUSPICION : Confidence.PROBABLE;
                return Optional.of(HttpCallInLoopRule.describePath(action, found, confidence));
            }
        }
        return Optional.empty();
    }

    public static Predicate<Node> excludeBody(MethodDeclaration target, Node entry, Predicate<Node> excluded) {
        if (!(entry instanceof MethodReferenceExpr) && !ReturnedCallbacks.functional(target)) {
            return excluded;
        }
        return site -> excluded.test(site) || ReturnedCallbacks.deferred(site, target)
                && Nodes.enclosingCallable(site).orElse(null) == target;
    }
}
