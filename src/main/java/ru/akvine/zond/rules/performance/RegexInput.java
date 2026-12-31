package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.RegexCalls;

import java.util.Optional;

/** Быстрый разделитель, общий на проход шаблон либо шаблон из обрабатываемой строки. */
public enum RegexInput {
    FAST, CONSTANT, SHARED, VARIABLE, POSSIBLE;

    public static RegexInput of(MethodCallExpr call, RepeatedExecutions.Origin origin, CallGraph graph,
                                RepeatedExecutions executions) {
        Expression input = call.getArgument(0);
        Optional<String> value = RegexCalls.text(input);
        if (value.isPresent()) {
            if (RegexCalls.splitting(call) && RegexCalls.splitsWithoutRegex(value.get())) {
                return FAST;
            }
            if (call.getNameAsString().equals("compile") && call.getArguments().size() == 2
                    && !fixed(call.getArgument(1), origin, graph, 0)) {
                return VARIABLE;
            }
            return CONSTANT;
        }
        if (RegexCalls.splitting(call)) {
            return new SplitDelimiters(graph, executions).fast(input, origin != null, 0) ? FAST : POSSIBLE;
        }
        return fixed(input, origin, graph, 0) ? SHARED : VARIABLE;
    }

    public static boolean fixed(Expression input, RepeatedExecutions.Origin origin, CallGraph graph, int depth) {
        if (depth >= 6) {
            return false;
        }
        Expression value = LocalTypes.initialExpression(input);
        if (ConstantValues.evaluate(value).isPresent()) {
            return true;
        }
        if (value instanceof MethodCallExpr call && call.getArguments().size() == 1
                && (call.getNameAsString().equals("quote") && LibrarySymbols.on(call, "java.util.regex.Pattern")
                || call.getNameAsString().equals("valueOf") && LibrarySymbols.on(call, "java.lang.String"))) {
            return fixed(call.getArgument(0), origin, graph, depth + 1);
        }
        Node declared = LocalTypes.findDeclaration(value).orElse(null);
        if (declared == null || ConstantValues.isReassigned(declared)) {
            return false;
        }
        if (origin != null && declared instanceof Parameter parameter
                && parameter.getParentNode().orElse(null) instanceof MethodDeclaration method
                && origin.site() instanceof MethodCallExpr site && graph.targetsOf(site).contains(method)) {
            int index = method.getParameters().indexOf(parameter);
            return index >= 0 && site.getArguments().size() > index && fixed(site.getArgument(index), null, graph, depth + 1);
        }
        if (origin != null || declared instanceof Parameter parameter
                && !(parameter.getParentNode().orElse(null) instanceof MethodDeclaration)) {
            return false;
        }
        Node iteration = Loops.enclosingIteration(input).orElse(null);
        return (iteration == null || Loops.isDeclaredOutside(iteration, declared))
                && (declared instanceof Parameter || LocalTypes.stableLocal(value).isPresent());
    }

    public boolean conditional() {
        return this == VARIABLE || this == POSSIBLE;
    }
}
