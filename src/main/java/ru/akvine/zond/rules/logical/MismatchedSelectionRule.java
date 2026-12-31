package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LocalTypes;

import java.util.ArrayList;
import java.util.List;

@Component
public class MismatchedSelectionRule extends AbstractRule {
    @Override
    public String code() {
        return RuleCodes.MISMATCHED_SELECTION_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет выбор позиции по размеру одного списка с чтением из другого после фильтрации или среза";
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    @Override
    public List<Violation> check(SourceFile source) {
        List<Violation> findings = new ArrayList<>();
        for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
            if (!call.getNameAsString().equals("get") || call.getArguments().size() != 1 || call.getScope().isEmpty()) {
                continue;
            }
            SelectionIndex index = SelectionIndex.of(call.getArgument(0));
            if (index == null) {
                continue;
            }
            Node actual = LocalTypes.aliasRoot(call.getScope().orElseThrow()).orElse(null);
            if (actual == null || actual == index.source() || ConstantValues.isUnreachable(call, null)) {
                continue;
            }
            ListSubset subset = ListSubset.of(index.source(), index.size());
            if (subset != null && subset.shifts() && subset.original() == actual) {
                findings.add(finding(source, call, subset, index, "Индекс рассчитан по размеру выборки, но get()"
                        + " читает исходный список. Можно получить элемент, исключённый из выборки."));
                continue;
            }
            subset = ListSubset.of(actual, call);
            if (subset != null && subset.original() == index.source()) {
                findings.add(finding(source, call, subset, index, "Индекс рассчитан по размеру исходного списка,"
                        + " но get() читает выборку. При меньшем числе элементов возможен IndexOutOfBoundsException."));
            }
        }
        return findings;
    }

    public Violation finding(SourceFile source, MethodCallExpr call, ListSubset subset, SelectionIndex index, String risk) {
        Violation issue = violation(source, call.getName(), risk + " Используйте один список для расчёта позиции и чтения.")
                .withConfidence(Confidence.PROBABLE);
        if (!explainPaths()) {
            return issue;
        }
        return issue.withSteps(List.of(
                new Violation.Step(source.path(), line(subset.change()), "создание выборки", 0),
                new Violation.Step(source.path(), line(index.size()), "граница индекса", 0),
                new Violation.Step(source.path(), issue.line(), "чтение из другого списка", 0)));
    }

    public static int line(Node node) {
        return node.getBegin().map(position -> position.line).orElse(1);
    }
}
