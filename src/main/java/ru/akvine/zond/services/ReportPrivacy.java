package ru.akvine.zond.services;

import ru.akvine.zond.models.FindingEvidence;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.models.Violation.Step;
import ru.akvine.zond.rules.support.privacy.ReportValues;

import java.util.ArrayList;
import java.util.List;

/** Защита действует независимо от включённых правил и выбранного формата отчёта. */
public final class ReportPrivacy {
    private final ReportValues values;

    public ReportPrivacy(ScanContext context) {
        this.values = new ReportValues(context);
    }

    public static List<Violation> protect(ScanContext context, List<Violation> visible) {
        if (visible.isEmpty()) {
            return visible;
        }
        ReportPrivacy privacy = new ReportPrivacy(context);
        List<Violation> result = new ArrayList<>(visible.size());
        for (Violation finding : visible) {
            result.add(privacy.protect(finding));
        }
        return result;
    }

    public Violation protect(Violation finding) {
        String message = values.mask(finding.message());
        FindingEvidence proof = finding.evidence();
        String explanation = values.mask(proof.explanation());
        List<Step> path = finding.steps();
        List<Step> masked = null;
        for (int i = 0; i < path.size(); i++) {
            Step step = path.get(i);
            String action = values.mask(step.action());
            if (!action.equals(step.action())) {
                if (masked == null) {
                    masked = new ArrayList<>(path);
                }
                masked.set(i, new Step(step.file(), step.line(), action, step.task()));
            }
        }
        if (masked == null && message.equals(finding.message()) && explanation.equals(proof.explanation())) {
            return finding;
        }
        FindingEvidence safe = new FindingEvidence(proof.kind(), proof.column(), proof.endLine(), proof.endColumn(),
                explanation, proof.origins(), proof.preferredRule());
        return new Violation(finding.errorLevel(), finding.errorType(), finding.ruleCode(), finding.ruleName(),
                finding.file(), finding.line(), message, finding.confidence(), masked == null ? path : masked, safe);
    }
}
