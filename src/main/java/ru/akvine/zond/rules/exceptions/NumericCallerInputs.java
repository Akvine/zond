package ru.akvine.zond.rules.exceptions;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.CallFrame;
import ru.akvine.zond.rules.support.ArgumentFacts;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.CallerGuards;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.text.StringBranches;

import java.util.List;

import static ru.akvine.zond.rules.exceptions.NumberParsers.HANDLING_EXCEPTIONS;
import static ru.akvine.zond.rules.exceptions.NumberParsers.NULL_EXCEPTIONS;

/** Подставляет фактические строки только в замкнутые цепочки вызовов с неизменяемым параметром. */
public final class NumericCallerInputs {
    private final MethodCallExpr parse;
    private final CallerGuards guards;
    private final boolean nullThrowsNpe;
    private int remaining = CallerGuards.MAX_SITES;

    private NumericCallerInputs(MethodCallExpr parse, CallerGuards guards) {
        this.parse = parse;
        this.guards = guards;
        this.nullThrowsNpe = NumberParsers.nullThrowsNpe(parse);
    }

    /** Проверки каждого промежуточного метода ограничивают множество путей до парсера. */
    public record Step(MethodCallExpr call, MethodDeclaration target, Parameter parameter, MethodCallExpr use, Step next) {
        public boolean reaches(StringBranches.Value branch) {
            if (!branch.absent() && branch.text() == null) {
                return true;
            }
            ArgumentFacts arguments = new ArgumentFacts();
            for (Step step = this; step != null; step = step.next) {
                arguments = arguments.invoke(step.call, step.target);
                if (branch.absent()) {
                    arguments.bindNull(step.parameter);
                } else {
                    arguments.bind(step.parameter, branch.text());
                }
                if (!arguments.reachable(step.use, step.target)) {
                    return false;
                }
            }
            return true;
        }
    }

    public static NumericAlternatives analyze(MethodCallExpr parse, CallerGuards guards) {
        Expression input = parse.getArgument(0);
        if (Nodes.unwrap(input).isLiteralExpr()) {
            return NumericAlternatives.at(parse);
        }
        return new NumericCallerInputs(parse, guards).read(parse, input, null, 0);
    }

    public NumericAlternatives read(MethodCallExpr site, Expression input, Step next, int depth) {
        if (depth >= CallerGuards.MAX_DEPTH || remaining <= 0) {
            return NumericAlternatives.UNKNOWN;
        }
        if (next != null && NumericText.provenAt(parse, site, input)) {
            return NumericAlternatives.ACCEPTED;
        }
        MethodDeclaration method = site.findAncestor(MethodDeclaration.class).orElse(null);
        boolean closed = method != null && method.isPrivate() && !method.getParameters().isEmpty()
                && !Nodes.isInNestedScope(site, method);
        int index = closed ? CallerGuards.parameterIndex(method, input) : -1;
        List<CallGraph.Invocation> entries = closed ? guards.callsTo(method) : List.of();
        if (entries.isEmpty()) {
            return next == null ? NumericAlternatives.at(parse) : NumericAlternatives.at(parse, input, next::reaches);
        }
        if (entries.size() > remaining) {
            return NumericAlternatives.UNKNOWN;
        }
        remaining -= entries.size();
        NumericAlternatives result = new NumericAlternatives(null, null, false, false);
        for (CallGraph.Invocation edge : entries) {
            MethodCallExpr call = edge.site();
            if (index >= call.getArguments().size()) {
                result = result.merge(NumericAlternatives.UNKNOWN);
                continue;
            }
            if (Nodes.enclosingCallable(call).filter(owner -> ConstantValues.isUnreachable(call, owner)).isPresent()) {
                continue;
            }
            boolean formatCaught = CallerGuards.caught(call, HANDLING_EXCEPTIONS);
            boolean nullCaught = nullThrowsNpe ? CallerGuards.caught(call, NULL_EXCEPTIONS) : formatCaught;
            if (formatCaught && nullCaught) {
                result = result.merge(NumericAlternatives.ACCEPTED);
                continue;
            }
            NumericAlternatives incoming;
            if (index >= 0) {
                Step step = new Step(call, method, method.getParameter(index), site, next);
                incoming = read(call, call.getArgument(index), step, depth + 1);
            } else {
                incoming = specialize(call, method, site, input, next);
            }
            // Обработчик действует на этом ребре. Другой вызывающий метод может не иметь такого catch.
            result = result.merge(incoming.handled(nullCaught, formatCaught));
        }
        return result;
    }

    /** Для выражения, зависящего от нескольких параметров, подставляем весь набор одного вызова. */
    public NumericAlternatives specialize(MethodCallExpr call, MethodDeclaration method,
                                           MethodCallExpr site, Expression input, Step next) {
        CallFrame frame = new CallFrame(call).enter(call, method);
        if (!frame.facts().reachable(site, method)) {
            return NumericAlternatives.ACCEPTED;
        }
        StringBranches.Alternatives alternatives = StringBranches.possible(input, frame);
        return NumericAlternatives.at(parse, alternatives, branch -> next == null || next.reaches(branch));
    }
}
