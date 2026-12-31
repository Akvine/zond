package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.RegexCalls;

import java.util.List;
import java.util.Optional;

/** Разделители, передаваемые по путям с повторными вызовами. Для неизвестных входов доказательства нет. */
public final class SplitDelimiters {
    private static final int MAX_STEPS = 64;
    private static final int MAX_DEPTH = 6;
    private final CallGraph graph;
    private final RepeatedExecutions executions;
    private int remaining = MAX_STEPS;

    public SplitDelimiters(CallGraph graph, RepeatedExecutions executions) {
        this.graph = graph;
        this.executions = executions;
    }

    public boolean fast(Expression expression, boolean hot, int depth) {
        if (depth >= MAX_DEPTH || --remaining < 0) {
            return false;
        }
        Expression current = LocalTypes.initialExpression(expression);
        Optional<String> value = RegexCalls.text(current);
        if (value.isPresent()) {
            return RegexCalls.splitsWithoutRegex(value.get());
        }
        if (current.isConditionalExpr()) {
            return fast(current.asConditionalExpr().getThenExpr(), hot, depth + 1)
                    && fast(current.asConditionalExpr().getElseExpr(), hot, depth + 1);
        }
        if (current instanceof MethodCallExpr call && call.getArguments().size() == 1
                && call.getNameAsString().equals("valueOf") && LibrarySymbols.on(call, "java.lang.String")) {
            return fast(call.getArgument(0), hot, depth + 1);
        }
        if (!(LocalTypes.findDeclaration(current).orElse(null) instanceof Parameter parameter)
                || ConstantValues.isReassigned(parameter)
                || !(parameter.getParentNode().orElse(null) instanceof MethodDeclaration method)) {
            return false;
        }
        int index = method.getParameters().indexOf(parameter);
        List<CallGraph.Call> calls = graph.callsTo(method);
        if (index < 0 || calls.isEmpty() || calls.size() > MAX_STEPS || executions.references().containsKey(method)) {
            return false;
        }
        boolean seen = false;
        for (CallGraph.Call edge : calls) {
            MethodCallExpr site = edge.site();
            if (!RepeatedExecutions.active(site)) {
                continue;
            }
            boolean indirect = hot && !executions.repeated(site);
            if (indirect && executions.throughCaller(site).isEmpty()) {
                continue;
            }
            if (site.getArguments().size() <= index || edge.caller() == method
                    || !fast(site.getArgument(index), indirect, depth + 1)) {
                return false;
            }
            seen = true;
        }
        return seen;
    }
}
