package ru.akvine.zond.rules.streams;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.stmt.ForEachStmt;
import ru.akvine.zond.rules.performance.ArgumentWrites;
import ru.akvine.zond.rules.support.ActiveInvocations;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.LazyPipeline;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodReferences;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.StreamDemand;

import java.util.Set;

/** Запись в поле элемента между двумя обходами может изменить второй итог без изменения размера коллекции. */
public final class AggregateElements {
    private static final Set<String> READS = Set.of("get", "getFirst", "getLast", "element", "next", "previous",
            "peek", "peekFirst", "peekLast", "first", "last", "iterator", "listIterator");
    private static final Set<String> ACTIONS = Set.of("forEach", "forEachOrdered", "forEachRemaining", "peek",
            "filter", "anyMatch", "allMatch", "noneMatch", "map", "mapToInt", "mapToLong", "mapToDouble");
    private final CallGraph graph;
    private final int targetJava;

    public AggregateElements(CallGraph graph, int targetJava) {
        this.graph = graph;
        this.targetJava = targetJava;
    }

    public Expression container(Expression input) {
        Expression current = Nodes.unwrap(input);
        for (int step = 0; step < 8 && current instanceof MethodCallExpr access; step++) {
            Expression backing = AggregateInput.recordArgument(access);
            if (backing != null) {
                return backing;
            }
            if (access.getScope().isEmpty()) {
                break;
            }
            current = Nodes.unwrap(access.getScope().get());
        }
        current = ArgumentWrites.root(input);
        for (int step = 0; step < 8; step++) {
            Node binding = LocalTypes.findDeclaration(current).orElse(null);
            if (binding instanceof VariableDeclarator local && local.getParentNode().flatMap(Node::getParentNode)
                    .orElse(null) instanceof ForEachStmt loop && loop.getVariableDeclarator() == local) {
                current = ArgumentWrites.root(loop.getIterable());
                continue;
            }
            if (binding instanceof Parameter parameter
                    && parameter.getParentNode().orElse(null) instanceof LambdaExpr lambda
                    && lambda.getParentNode().orElse(null) instanceof MethodCallExpr call && executed(call)) {
                current = ArgumentWrites.root(call.getScope().orElseThrow());
                continue;
            }
            Expression initial = LocalTypes.initialExpression(current);
            if (initial instanceof MethodCallExpr call && READS.contains(call.getNameAsString())
                    && call.getScope().isPresent() || initial.isArrayAccessExpr()) {
                current = ArgumentWrites.root(initial);
                continue;
            }
            break;
        }
        return current;
    }

    public boolean executed(MethodCallExpr operation) {
        return operation.getScope().isPresent() && operation.getArguments().size() == 1
                && ACTIONS.contains(operation.getNameAsString()) && !LazyPipeline.dormant(operation)
                && !StreamDemand.at(operation, targetJava).skipped() && ActiveInvocations.active(operation);
    }

    public Expression referenceWrite(MethodCallExpr operation) {
        if (!executed(operation)) {
            return null;
        }
        Expression action = LocalTypes.initialExpression(operation.getArgument(0));
        if (!(action instanceof MethodReferenceExpr reference)) {
            return null;
        }
        String method = reference.getIdentifier();
        if (!PeekMethods.writes(method, MethodReferences.scopeType(reference).orElse(""))
                && new PeekEffects(graph.sources()).first(reference) == null) {
            return null;
        }
        if (!MethodReferences.receiverName(reference).isEmpty()) {
            return reference.getScope();
        }
        return operation.getScope().orElseThrow();
    }
}
