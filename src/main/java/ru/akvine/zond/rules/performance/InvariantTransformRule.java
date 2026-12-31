package ru.akvine.zond.rules.performance;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.performance.TextTransforms.Finding;

import java.util.ArrayList;
import java.util.List;

@Component
public class InvariantTransformRule extends RepeatedSearchRule {
    @Override
    public String code() {
        return RuleCodes.INVARIANT_TRANSFORM_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет повторный разбор и преобразование одной строки при обходе данных";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sources) {
        TextTransforms scan = TextTransforms.of(sources, targetJava());
        List<Violation> results = new ArrayList<>();
        MembershipSources paths = explainPaths() ? inputs(sources) : null;
        for (SourceFile source : sources) {
            for (Finding finding : scan.analysis(source).findings()) {
                results.add(report(source, finding, paths));
            }
        }
        return results;
    }

    public Violation report(SourceFile source, Finding finding, MembershipSources paths) {
        TextTransform transform = finding.transform();
        String locale = transform.defaultLocale() ? " Убедитесь, что локаль не меняется во время обхода." : "";
        Violation risk = violation(source, finding.site(), transform.operation()
                + " повторно обрабатывает одну и ту же строку при обходе данных."
                + " Сохраните результат при первом использовании или до обхода,"
                + " если это безопасно для пустого ввода, null и исключений." + locale)
                .withConfidence(transform.defaultLocale() ? Confidence.SUSPICION : Confidence.PROBABLE);
        if (paths == null) {
            return risk;
        }
        List<Violation.Step> steps = new ArrayList<>();
        steps.add(MembershipTrace.step(risk, paths, finding.input(), "неизменяемый вход"));
        steps.add(MembershipTrace.step(risk, paths, finding.loop(), "повторная обработка данных"));
        steps.add(MembershipTrace.step(risk, paths, finding.site(), "повторный вызов"));
        if (finding.helper() != null) {
            steps.add(MembershipTrace.step(risk, paths, finding.helper(), transform.operation()));
        }
        return risk.withSteps(List.copyOf(steps));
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
