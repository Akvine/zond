package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayList;
import java.util.List;

@Component
public class FrequencyInLoopRule extends RepeatedSearchRule {
    @Override
    public String code() {
        return RuleCodes.FREQUENCY_IN_LOOP_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет повторный подсчёт частот через Collections.frequency в цикле";
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sources) {
        List<Violation> violations = new ArrayList<>();
        MembershipSources inputs = inputs(sources);
        for (SourceFile source : sources) {
            for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
                if (!call.getNameAsString().equals("frequency") || call.getArguments().size() != 2
                        || !LibrarySymbols.on(call, "java.util.Collections") || TestClasses.isInside(call)) {
                    continue;
                }
                MembershipSources.Origin data = inputs.expression(call.getArgument(0),
                        MembershipSources.Access.TRAVERSAL, call, 0);
                MembershipSources.Repeated match = inputs.repeated(call, data);
                if (match != null) {
                    Violation risk = violation(source, call.getName(),
                            "Collections.frequency() каждый раз просматривает всю коллекцию. Для N запросов по M"
                                    + " элементам это O(N×M). " + advice(call));
                    violations.add(MembershipTrace.explain(risk, inputs, match, explainPaths()));
                }
            }
        }
        return violations;
    }

    public static String advice(MethodCallExpr call) {
        if (call.getParentNode().orElse(null) instanceof BinaryExpr test && test.getLeft() == call) {
            long threshold = IterationBounds.nonNegative(test.getRight());
            if (test.getOperator() == BinaryExpr.Operator.GREATER && threshold == 1
                    || test.getOperator() == BinaryExpr.Operator.GREATER_EQUALS && threshold == 2) {
                return "Если достаточно обнаружить любой дубликат, пройдите набор один раз и проверяйте результат"
                        + " HashSet.add. Если важен первый элемент с повтором в исходном порядке, заранее соберите"
                        + " частоты через Map.merge";
            }
        }
        return "Для неизменных данных подсчитайте частоты за один проход через Map.merge и читайте их через"
                + " getOrDefault. При изменениях обновляйте счётчики";
    }
}
