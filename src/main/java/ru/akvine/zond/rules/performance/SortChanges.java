package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import ru.akvine.zond.rules.streams.AggregateElements;
import ru.akvine.zond.rules.streams.PeekMethods;
import ru.akvine.zond.rules.support.ActiveInvocations;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.InvocationNumbers;
import ru.akvine.zond.rules.support.LocalTypes;

import java.util.Set;

/** Добавление в растущий список допускает пакетную сортировку. После замены данных порядок нужен заново. */
public final class SortChanges {
    private static final Set<String> ADD = Set.of("add", "addAll", "addFirst", "addLast", "offer", "push");
    private final CallGraph graph;
    private final AggregateElements elements;
    private final ArgumentWrites writes = new ArgumentWrites();
    private MethodCallExpr insertion;

    public SortChanges(CallGraph graph, int targetJava) {
        this.graph = graph;
        this.elements = new AggregateElements(graph, targetJava);
    }

    public MethodCallExpr insertion() {
        return insertion;
    }

    public boolean accepts(Node scope, Expression step, Node target, InvocationNumbers numbers) {
        for (AssignExpr assignment : scope.findAll(AssignExpr.class)) {
            if (same(assignment.getTarget(), target) && !ConstantValues.isUnreachable(assignment, null)
                    && numbers.reachable(assignment)) {
                return false;
            }
        }
        for (UnaryExpr update : scope.findAll(UnaryExpr.class)) {
            if (ArgumentWrites.step(update) && same(update.getExpression(), target) && numbers.reachable(update)) {
                return false;
            }
        }
        for (MethodCallExpr call : scope.findAll(MethodCallExpr.class)) {
            if (call == step || !numbers.reachable(call) || !ActiveInvocations.active(call)) {
                continue;
            }
            Expression modified = PeekMethods.destination(call);
            if (modified == null && (ArgumentWrites.setter(call) || PeekMethods.writes(call.getNameAsString(), ""))) {
                modified = call.getScope().orElse(null);
            }
            if (modified == null) {
                modified = elements.referenceWrite(call);
            }
            if (modified != null && same(modified, target)) {
                if (!ADD.contains(call.getNameAsString()) || binding(modified) != target) {
                    return false;
                }
                insertion = call;
            }
            if (!call.getArguments().isEmpty() && graph.isLinked(call)) {
                for (int i = 0; i < call.getArguments().size(); i++) {
                    if (same(call.getArgument(i), target) && writes.modifies(call, i)) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    public boolean same(Expression value, Node target) {
        return binding(value) == target || binding(elements.container(value)) == target;
    }

    public static Node binding(Expression value) {
        Expression current = ArgumentWrites.root(value);
        for (int step = 0; step < 8; step++) {
            Expression source = LocalTypes.initialExpression(current);
            if (!(source instanceof MethodCallExpr call) || !MembershipSources.isView(call)
                    || call.getArguments().isEmpty() || call.getNameAsString().equals("subList")) {
                break;
            }
            current = ArgumentWrites.root(call.getArgument(0));
        }
        return LocalTypes.findDeclaration(current).orElse(null);
    }
}
