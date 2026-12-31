package ru.akvine.zond.rules.streams;

import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.performance.DataSteps;

import java.util.ArrayList;
import java.util.List;

@Component
public class AggregatesInSeparatePassesRule extends AbstractRule implements ProjectRule {
    private int targetJava;

    @Value("${zond.scan.target-java:0}")
    public void setTargetJava(int targetJava) {
        this.targetJava = targetJava;
    }

    @Override
    public String code() {
        return RuleCodes.AGGREGATES_IN_SEPARATE_PASSES_RULE_CODE;
    }

    @Override
    public String description() {
        return "Выявляет вычисление итогов отдельными проходами по одной версии коллекции или массива";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sources) {
        AggregatePasses passes = null;
        for (SourceFile source : sources) {
            for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
                AggregateOperation aggregate = AggregateOperation.find(call, sources, targetJava);
                if (aggregate != null) {
                    if (passes == null) {
                        passes = new AggregatePasses(sources, targetJava);
                    }
                    passes.add(aggregate);
                }
            }
        }
        if (passes == null) {
            return List.of();
        }
        DataSteps steps = explainPaths() ? new DataSteps(sources) : null;
        List<Violation> findings = new ArrayList<>();
        passes.forEach(group -> findings.add(report(group, steps)));
        return findings;
    }

    public Violation report(AggregatePasses.Group group, DataSteps steps) {
        AggregatePasses.Use first = group.passes().getFirst();
        AggregatePasses.Use second = group.passes().get(1);
        MethodCallExpr site = group.size() == null ? second.site() : first.site();
        Violation finding = violation(group.file(), site.getName(), message(group));
        if (steps != null) {
            int number = 0;
            for (AggregatePasses.Use pass : group.passes()) {
                if (pass.indirect()) {
                    steps.add(pass.site(), "Передача данных для " + pass.kind());
                }
                steps.add(pass.operation().site(), "Проход №" + ++number + " для " + pass.kind());
            }
            finding = steps.finish(finding);
        }
        return group.conditional() ? finding.withConfidence(Confidence.SUSPICION) : finding;
    }

    public String message(AggregatePasses.Group group) {
        List<String> kinds = group.passes().stream().map(AggregatePasses.Use::kind).distinct().toList();
        String source = group.passes().getFirst().input().label();
        int count = group.passes().size();
        String work = (group.bounded() ? "не менее " : "") + count + " " + passes(count);
        String action = group.conditional() ? "на одном из путей возможны " : "обнаружены ";
        AggregatePasses.Use first = group.passes().getFirst();
        boolean opposite = group.passes().stream().anyMatch(pass -> !pass.input().key().equals(first.input().key()));
        boolean different = group.passes().stream().anyMatch(pass ->
                !pass.operation().selection().equals(first.operation().selection()));
        if (opposite || different) {
            String order = opposite ? " Порядок обхода различается. Проверьте влияние на округление и выбор при равенстве." : "";
            return "Для '" + source + "' " + action + work + " по одним данным."
                    + " Рассмотрите общий цикл с отдельными условиями и накопителями для каждого итога." + order;
        }
        if (kinds.size() == 1) {
            String purpose = kinds.getFirst().equals("sum") ? "подсчёта сумм" : "вычисления " + kinds.getFirst();
            return "Для " + purpose + " по '" + source + "' " + action + work
                    + ". Рассмотрите один цикл с отдельными накопителями. Сохраните условия каждого вычисления.";
        }
        String label = (group.size() == null ? "" : "count, ") + String.join(", ", kinds);
        String size = group.size() == null ? "" : " count() может вернуть размер без обхода.";
        String collector = targetJava > 0 && targetJava < 12 || count > 2 ? "Используйте один цикл"
                : "Объедините вычисления через Collectors.teeing";
        return "По '" + source + "' считают " + label + ". Для этих итогов " + action + work + "." + size
                + " " + collector + " или summaryStatistics() для одной числовой проекции. "
                + "Сохраните поведение на пустом входе.";
    }

    public static String passes(int count) {
        if (count % 100 >= 11 && count % 100 <= 14) {
            return "проходов";
        }
        return switch (count % 10) {
            case 1 -> "проход";
            case 2, 3, 4 -> "прохода";
            default -> "проходов";
        };
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.INFO;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.STREAM;
    }
}
