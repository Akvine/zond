package ru.akvine.zond.rules.security;

import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.FindingEvidence;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ContextRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ExecutionSources;
import ru.akvine.zond.rules.support.privacy.DiagnosticIndex;
import ru.akvine.zond.rules.support.privacy.DiagnosticIndex.Finding;
import ru.akvine.zond.rules.support.privacy.DiagnosticIndex.Group;
import ru.akvine.zond.rules.support.privacy.PrivateValue.Origin;
import ru.akvine.zond.rules.support.privacy.PrivateValue.Proof;

import java.util.ArrayList;
import java.util.List;

public abstract class AbstractDiagnosticRule extends AbstractRule implements ProjectRule, ContextRule {
    private final String code;
    private final Group group;
    private final ErrorLevel level;
    private final String description;
    private final String advice;

    public AbstractDiagnosticRule(String code, Group group, ErrorLevel level, String description, String advice) {
        this.code = code;
        this.group = group;
        this.level = level;
        this.description = description;
        this.advice = advice;
    }

    @Override
    public String code() {
        return code;
    }

    @Override
    public String description() {
        return description;
    }

    @Override
    public ErrorLevel errorLevel() {
        return level;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.SECURITY;
    }

    @Override
    public List<Violation> check(SourceFile source) {
        return checkProject(List.of(source));
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        return select(DiagnosticIndex.of(context));
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sources) {
        return select(DiagnosticIndex.of(sources));
    }

    public List<Violation> select(List<Finding> findings) {
        return findings.stream().filter(finding -> finding.group() == group)
                .map(this::describe).toList();
    }

    public Violation describe(Finding finding) {
        Proof proof = finding.proof();
        String otherUse = finding.otherPlace().isEmpty() ? "" : " Место чтения — " + finding.otherPlace() + ".";
        String message = finding.sink().location() + " может попасть " + proof.category() + ". "
                + proof.explanation() + otherUse + " " + advice;
        Confidence confidence = ExecutionSources.test(finding.source()) ? Confidence.SUSPICION : proof.confidence();
        Violation report = violation(finding.source(), finding.site(), message).withConfidence(confidence)
                .withEvidence(FindingEvidence.at(finding.site(), FindingEvidence.Kind.RULE, List.of()));
        if (finding.authorizationOnly()) {
            report = report.withEvidence(report.evidence().coveredBy(RuleCodes.AUTHORIZATION_HEADER_LOGGING_RULE_CODE));
        }
        if (explainPaths() && !proof.path().isEmpty()) {
            List<Violation.Step> steps = new ArrayList<>(proof.path());
            steps.add(new Violation.Step(report.file(), report.line(), finding.sink().location()
                    + " передаётся чувствительное значение", 0));
            report = report.withSteps(steps);
        }
        if (proof.oneTime() || proof.origin() == Origin.OTHER_USE) {
            return report.withLevel(ErrorLevel.MAJOR);
        }
        if (group == Group.EXCEPTION && (proof.category().equals("секретное значение")
                || proof.category().equals("заголовок авторизации"))) {
            return report.withLevel(ErrorLevel.CRITICAL);
        }
        return report;
    }
}
