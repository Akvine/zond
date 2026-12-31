package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.performance.MembershipSources.Access;
import ru.akvine.zond.rules.performance.MembershipSources.Origin;
import ru.akvine.zond.rules.performance.MembershipSources.Repeated;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.LinearSources;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.StreamDemand;

import java.util.ArrayList;
import java.util.List;

@Component
public class ListRemoveInLoopRule extends RepeatedSearchRule {
    @Override
    public String code() {
        return RuleCodes.LIST_REMOVE_IN_LOOP_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет повторное удаление элементов списка с линейным поиском или сдвигом хвоста";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sources) {
        List<Violation> findings = new ArrayList<>();
        MembershipSources inputs = inputs(sources);
        for (SourceFile source : sources) {
            for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
                if (!call.getNameAsString().equals("remove") || call.getScope().isEmpty() || call.getArguments().size() > 1) {
                    continue;
                }
                Expression receiver = Nodes.unwrap(call.getScope().orElseThrow());
                boolean iterator = call.getArguments().isEmpty();
                boolean indexed = !iterator && ListEdits.indexed(call);
                if (indexed && ListEdits.fixedIndex(call)) {
                    continue;
                }
                Expression list = iterator ? iteratedList(receiver) : receiver;
                if (list == null) {
                    continue;
                }
                Access kind = iterator || indexed ? Access.SHIFT : Access.REMOVE_VALUE;
                Origin origin = inputs.expression(list, kind, call, 0);
                Repeated match = inputs.repeated(call, origin, candidate -> !ListEdits.iteratesOver(candidate.loop(), list)
                        && (!indexed || ListEdits.shiftsTail(call, list, candidate)));
                if (match != null) {
                    findings.add(report(source, call.getName(), ListEdits.label(call), list, iterator, match, inputs));
                } else if (origin == null && !iterator && getterInLoop(call, list)) {
                    findings.add(report(source, call.getName(), ListEdits.label(call), list, false, null, inputs));
                }
            }
            for (MethodReferenceExpr reference : source.nodesOf(MethodReferenceExpr.class)) {
                if (reference.getIdentifier().equals("remove")) {
                    Repeated match = inputs.repeated(reference, Access.REMOVE_VALUE);
                    if (match != null) {
                        findings.add(report(source, reference, "remove", reference.getScope(), false, match, inputs));
                    }
                }
            }
        }
        return findings;
    }

    public static Expression iteratedList(Expression iterator) {
        if (LocalTypes.initialExpression(iterator) instanceof MethodCallExpr call
                && (call.getNameAsString().equals("iterator") || call.getNameAsString().equals("listIterator"))) {
            return call.getScope().map(Nodes::unwrap).orElse(null);
        }
        return null;
    }

    /** Разрешённый тип getRows() у владельца, не зависящего от очередной строки. */
    public boolean getterInLoop(MethodCallExpr call, Expression list) {
        if (!(list instanceof MethodCallExpr getter) || !getter.getNameAsString().startsWith("get")
                || !getter.getArguments().isEmpty() || !LinearSources.isList(list) || Loops.endsIteration(call)
                || !StreamDemand.mayRepeat(call, targetJava())) {
            return false;
        }
        Node iteration = Loops.enclosingIteration(call).orElse(null);
        if (iteration == null || IterationBounds.isSmallIteration(iteration) || ListEdits.iteratesOver(iteration, list)) {
            return false;
        }
        Expression current = list;
        while (current instanceof MethodCallExpr read && read.getNameAsString().startsWith("get")
                && read.getArguments().isEmpty()) {
            if (read.getScope().isEmpty()) {
                return true;
            }
            current = Nodes.unwrap(read.getScope().orElseThrow());
        }
        return current.isThisExpr() || LocalTypes.aliasRoot(current)
                .filter(declaration -> Loops.isDeclaredOutside(iteration, declaration)).isPresent();
    }

    public Violation report(SourceFile source, Node site, String operation, Expression list, boolean iterator,
                            Repeated match, MembershipSources inputs) {
        String name = list.isNameExpr() ? MethodCalls.receiverName(list) : "";
        String shown = name.isEmpty() ? "removeIf(...)" : name + ".removeIf(...)";
        String context = iterator && !name.isEmpty() ? " по списку '" + name + "'" : "";
        String message = "'" + operation + "' в цикле" + context
                + " может повторять поиск элемента или сдвигать хвост массива. В худшем случае это O(n²)."
                + " Если семантика дубликатов и порядок сохранятся, рассмотрите " + shown + " за один проход.";
        Violation risk = violation(source, site, message);
        if (match == null) {
            return risk.withConfidence(Confidence.SUSPICION);
        }
        if (!match.origin().linear()) {
            risk = risk.withConfidence(Confidence.SUSPICION);
        }
        return MembershipTrace.explain(risk, inputs, match, explainPaths(),
                "изменяемый список", "вызов метода удаления", "поиск или сдвиг элементов");
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }
}
