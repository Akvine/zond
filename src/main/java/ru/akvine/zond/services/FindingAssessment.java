package ru.akvine.zond.services;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.AnalysisCoverage;
import ru.akvine.zond.models.FindingEvidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.RuleCodes;

/** Согласование доказательств после завершения всех правил, до применения порога уверенности. */
public final class FindingAssessment {
    private static final Set<String> ABSENCE_RULES = Set.of(
            RuleCodes.UNUSED_METHOD_RULE_CODE, RuleCodes.UNUSED_CLASS_RULE_CODE,
            RuleCodes.UNUSED_CONFIG_PROPERTY_RULE_CODE);
    private final AnalysisCoverage coverage;
    private final ConfidenceCalibration calibration;

    public FindingAssessment(AnalysisCoverage coverage, ConfidenceCalibration calibration) {
        this.coverage = coverage;
        this.calibration = calibration;
    }

    /** Совпадения одного номера строки недостаточно для объединения двух разыменований. */
    public record Site(Path path, int line, int column, int endLine, int endColumn) {
        public static Site of(Violation issue) {
            FindingEvidence evidence = issue.evidence();
            return new Site(issue.file(), issue.line(), evidence.column(), evidence.endLine(), evidence.endColumn());
        }
    }

    public List<Violation> apply(List<Violation> issues) {
        Set<Site> definiteNulls = new HashSet<>();
        List<Violation> assessed = new ArrayList<>(issues.size());
        for (Violation issue : issues) {
            Violation weighted = weigh(issue);
            FindingEvidence evidence = weighted.evidence().withContext(coverage.context(weighted));
            Violation result = calibration.apply(evidence == weighted.evidence() ? weighted : weighted.withEvidence(evidence));
            if (result.ruleCode().equals(RuleCodes.ALWAYS_NULL_DEREFERENCE_RULE_CODE)
                    && result.confidenceOrDefault() == Confidence.CONFIRMED && direct(result)) {
                definiteNulls.add(Site.of(result));
            }
            assessed.add(result);
        }
        if (!definiteNulls.isEmpty()) {
            assessed.removeIf(issue -> issue.ruleCode().equals(RuleCodes.POSSIBLE_NULL_DEREFERENCE_RULE_CODE)
                    && direct(issue) && definiteNulls.contains(Site.of(issue)));
        }
        return assessed;
    }

    public boolean direct(Violation issue) {
        FindingEvidence evidence = issue.evidence();
        return evidence.kind() == FindingEvidence.Kind.FLOW && evidence.column() > 0 && evidence.endColumn() > 0;
    }

    public Violation weigh(Violation issue) {
        if (coverage.incompleteBody(issue.file(), issue.line())) {
            return limited(issue, "В этом методе пропущена инструкция с синтаксической ошибкой.");
        }
        if (ABSENCE_RULES.contains(issue.ruleCode()) && coverage.incompleteUsages(issue.file())) {
            return limited(issue, "Поиск использований ограничен доступным кодом и зависимостями.");
        }
        if (issue.evidence().kind() == FindingEvidence.Kind.CALL_CHAIN) {
            List<String> gaps = coverage.limitations(issue);
            if (!gaps.isEmpty()) {
                return limited(issue, "Неполный анализ пути · " + String.join(", ", gaps.stream().limit(3).toList()) + ".");
            }
        }
        return issue;
    }

    public Violation limited(Violation issue, String reason) {
        Confidence confidence = issue.confidenceOrDefault() == Confidence.CONFIRMED
                ? Confidence.PROBABLE : issue.confidenceOrDefault();
        return issue.withConfidence(confidence)
                .withEvidence(issue.evidence().withReason(FindingEvidence.Kind.PARTIAL, reason));
    }
}
