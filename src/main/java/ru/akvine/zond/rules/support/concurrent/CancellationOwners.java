package ru.akvine.zond.rules.support.concurrent;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.TryStmt;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

/** Отмена у владельца должна охватывать именно переданную задачу на каждом вызывающем пути. */
public final class CancellationOwners {
    private static final int MAX_DEPTH = 6;
    private static final int MAX_EDGES = 96;
    private final CallGraph graph;
    private final Set<MethodDeclaration> stack = Collections.newSetFromMap(new IdentityHashMap<>());
    private int edges;

    private CancellationOwners(CallGraph graph) {
        this.graph = graph;
    }

    public static boolean cancels(CallGraph graph, MethodDeclaration method, Expression task) {
        return new CancellationOwners(graph).incoming(method, TaskGroup.single(task));
    }

    private boolean incoming(MethodDeclaration method, TaskGroup tracked) {
        if (stack.size() >= MAX_DEPTH || !stack.add(method)) {
            return false;
        }
        try {
            int index = method.getParameters().indexOf(LocalTypes.aliasRoot(tracked.value()).orElse(null));
            List<CallGraph.Call> callers = graph.callsTo(method);
            if (index < 0 || callers.isEmpty()) {
                return false;
            }
            for (CallGraph.Call call : callers) {
                if (++edges > MAX_EDGES || index >= call.site().getArguments().size()) {
                    return false;
                }
                TaskGroup argument = tracked.argument(call.site().getArgument(index));
                if (!protectedAt(call, argument)) {
                    return false;
                }
            }
            return true;
        } finally {
            stack.remove(method);
        }
    }

    private boolean protectedAt(CallGraph.Call caller, TaskGroup argument) {
        MethodCallExpr site = caller.site();
        if (cancelsOnFailure(site, argument)) {
            return true;
        }
        TaskGroup tasks = argument.enclosingCollection();
        if (tasks != argument && cancelsOnFailure(site, tasks)) {
            return true;
        }
        TaskGroup owner = tasks.owner(graph, site);
        if (owner != null && !owner.equals(tasks)) {
            return cancelsOnFailure(site, owner) || incoming(caller.caller(), owner);
        }
        return incoming(caller.caller(), tasks);
    }

    private boolean cancelsOnFailure(MethodCallExpr site, TaskGroup tracking) {
        Node child = site;
        Node current = site.getParentNode().orElse(null);
        while (current != null && !(current instanceof MethodDeclaration)) {
            if (current instanceof TryStmt attempt && attempt.getTryBlock() == child
                    && (attempt.getCatchClauses().stream().anyMatch(handler -> handles(handler, tracking))
                    || attempt.getFinallyBlock().filter(handler -> handles(handler, tracking)).isPresent())) {
                return true;
            }
            child = current;
            current = current.getParentNode().orElse(null);
        }
        return false;
    }

    private boolean handles(Node handler, TaskGroup tracked) {
        if (tracked.kind() == TaskGroup.Kind.TASK) {
            return FutureTasks.handled(handler, tracked.value());
        }
        if (tracked.kind() == TaskGroup.Kind.COLLECTION) {
            return cancelsElements(handler, source -> FutureTasks.same(tracked.value(), source));
        }
        for (MethodCallExpr action : handler.findAll(MethodCallExpr.class)) {
            if (action.getScope().filter(receiver -> FutureTasks.same(tracked.value(), receiver)).isEmpty()
                    || Nodes.isInNestedScope(action, handler) || ConstantValues.isUnreachable(action, handler)) {
                continue;
            }
            MethodDeclaration method = TaskGroup.uniqueTarget(graph, action);
            if (method != null && cancelsElements(method, source -> field(source, tracked.field()))) {
                return true;
            }
        }
        return false;
    }

    private boolean field(Expression source, String field) {
        if (source.isFieldAccessExpr()) {
            return source.asFieldAccessExpr().getScope().isThisExpr()
                    && source.asFieldAccessExpr().getNameAsString().equals(field);
        }
        return source.isNameExpr() && source.asNameExpr().getNameAsString().equals(field)
                && LocalTypes.findDeclaration(source).filter(VariableDeclarator.class::isInstance)
                .flatMap(Node::getParentNode).filter(FieldDeclaration.class::isInstance).isPresent();
    }

    private boolean cancelsElements(Node block, Predicate<Expression> matches) {
        for (MethodCallExpr call : block.findAll(MethodCallExpr.class)) {
            if (!Evidence.named(call, "cancel") || call.getScope().isEmpty()
                    || ConstantValues.isUnreachable(call, block)) {
                continue;
            }
            Expression values = TaskGroup.container(call.getScope().get());
            if (values != null && matches.test(values)) {
                return true;
            }
        }
        return false;
    }
}
