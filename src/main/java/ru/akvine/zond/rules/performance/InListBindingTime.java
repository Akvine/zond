package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.Nodes;

/** Отдельно созданная копия фиксирует значения. Изменения исходного списка видны через представление до выполнения SQL. */
public record InListBindingTime(Expression source, boolean live) {
    public static InListBindingTime of(Expression argument) {
        Expression current = argument;
        boolean live = true;
        for (int step = 0; step < 8; step++) {
            if (current.isNameExpr() || current.isFieldAccessExpr()) {
                return new InListBindingTime(current, live);
            }
            if (current instanceof ObjectCreationExpr object && InListVolume.constructorCopy(object)) {
                live = false;
                current = Nodes.unwrap(object.getArgument(0));
            } else if (current instanceof MethodCallExpr call && call.getArguments().size() == 1
                    && InListVolume.copy(call)) {
                live &= LibrarySymbols.on(call, "java.util.Collections");
                current = Nodes.unwrap(call.getArgument(0));
            } else {
                break;
            }
        }
        return null;
    }

    public boolean limited(Node scope, MethodCallExpr execution) {
        if (!live && scope.findFirst(MethodCallExpr.class, change ->
                Evidence.named(change, "clear", "remove", "removeAll", "removeIf", "retainAll", "removeFirst", "removeLast")
                        && Evidence.between(source, change, execution)
                        && change.getScope().filter(receiver -> InListWrites.same(receiver, source)).isPresent()).isPresent()) {
            return false;
        }
        return Guards.guardedByBranch(execution, (test, truth) ->
                InListLimits.proves(source, test, truth, execution));
    }
}
