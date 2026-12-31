package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.performance.MembershipSources.Access;
import ru.akvine.zond.rules.performance.MembershipSources.Origin;
import ru.akvine.zond.rules.performance.MembershipSources.Repeated;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.GuardedSize;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.StreamDemand;
import ru.akvine.zond.rules.support.algorithms.LinkedPositions;

import java.util.ArrayList;
import java.util.List;

@Component
public class LinkedListGetInLoopRule extends RepeatedSearchRule {
    @Override
    public String code() {
        return RuleCodes.LINKED_LIST_GET_IN_LOOP_RULE_CODE;
    }

    @Override
    public String description() {
        return "Повторный доступ по индексу в середине LinkedList";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sources) {
        List<Violation> result = new ArrayList<>();
        MembershipSources inputs = inputs(sources);
        boolean hasLinked = MembershipSources.present(sources, Access.LINKED_POSITION);
        for (SourceFile source : sources) {
            for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
                if (call.getScope().isEmpty() || !LinkedPositions.indexed(call)) {
                    continue;
                }
                Expression list = call.getScope().orElseThrow();
                if (hasLinked) {
                    Origin origin = inputs.expression(list, Access.LINKED_POSITION, call, 0);
                    if (origin != null) {
                        Repeated match = inputs.repeated(call, origin, candidate ->
                                LinkedPositions.far(call.getArgument(0), list, candidate.path()));
                        if (match != null) {
                            result.add(report(source, call.getName(), match, inputs));
                        }
                        continue;
                    }
                }
                // Разрешённый тип результата метода или последнее присваивание до доступа.
                if (LinkedPositions.expensive(call) && StreamDemand.mayRepeat(call, targetJava())
                        && !GuardedSize.smallSource(list, call) && !IterationBounds.isSmallSource(list)
                        && !ConstantValues.isUnreachable(call, null)) {
                    result.add(report(source, call.getName(), null, inputs));
                }
            }
            if (hasLinked) {
                for (MethodReferenceExpr reference : source.nodesOf(MethodReferenceExpr.class)) {
                    if (reference.getIdentifier().equals("get") || reference.getIdentifier().equals("listIterator")) {
                        Repeated match = inputs.repeated(reference, Access.LINKED_POSITION);
                        if (match != null) {
                            result.add(report(source, reference, match, inputs));
                        }
                    }
                }
            }
        }
        return result;
    }

    public Violation report(SourceFile source, Node site, Repeated match, MembershipSources inputs) {
        Violation risk = violation(source, site, "LinkedList ищет узел по индексу от ближайшего конца списка."
                + " При повторных обращениях к середине или полном обходе по индексам число переходов"
                + " может расти квадратично. Используйте итератор или ArrayList.");
        return match == null ? risk : MembershipTrace.explain(risk, inputs, match, explainPaths(),
                "связный список", "передача списка или индекса", "обращение по индексу");
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }
}
