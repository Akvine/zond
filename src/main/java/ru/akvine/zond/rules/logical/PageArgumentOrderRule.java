package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.expr.MethodCallExpr;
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
import ru.akvine.zond.rules.support.ActiveInvocations;
import ru.akvine.zond.rules.support.PagePositions;
import ru.akvine.zond.rules.support.PageRequestCall;

import java.util.ArrayList;
import java.util.List;

@Component
public final class PageArgumentOrderRule extends AbstractRule implements ProjectRule {
    @Override
    public String code() {
        return RuleCodes.PAGE_ARGUMENT_ORDER_RULE_CODE;
    }

    @Override
    public String description() {
        return "Проверяет порядок номера и размера страницы и повторное вычисление смещения в PageRequest";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sources) {
        List<Violation> findings = new ArrayList<>();
        PagePositions positions = new PagePositions(sources);
        DataSteps steps = new DataSteps(sources);
        for (SourceFile source : sources) {
            for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
                PageRequestCall request = PageRequestCall.of(call);
                if (request == null || request.number() == null || !ActiveInvocations.active(call)) {
                    continue;
                }
                PagePositions.Issue issue = positions.inspect(request);
                if (issue != null) {
                    findings.add(report(source, call, issue, steps));
                }
            }
        }
        return findings;
    }

    public Violation report(SourceFile file, MethodCallExpr call, PagePositions.Issue issue, DataSteps steps) {
        String message = issue.offset()
                ? "В первый аргумент PageRequest.of передано вычисленное смещение. Spring Data ещё раз умножит"
                + " его на размер страницы. Передайте номер страницы с нуля и проверьте границы выборки."
                : "Судя по источникам аргументов, в PageRequest.of перепутаны размер и номер страницы."
                + " Сначала укажите номер с нуля, затем число строк. Проверьте фактическое смещение и объём выборки.";
        Violation finding = violation(file, call.getName(), message)
                .withConfidence(issue.offset() ? Confidence.PROBABLE : Confidence.SUSPICION);
        if (!explainPaths()) {
            return finding;
        }
        steps.calls(issue.route(), "Передача аргументов страницы");
        steps.add(call, "Создание страницы");
        return steps.finish(finding);
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }
}
