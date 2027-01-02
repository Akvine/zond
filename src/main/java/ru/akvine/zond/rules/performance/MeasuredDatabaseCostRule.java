package ru.akvine.zond.rules.performance;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.FindingEvidence;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ContextRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ObservedQueryPlans;
import ru.akvine.zond.rules.support.SqlSources;

import java.util.ArrayList;
import java.util.List;

@Component
public class MeasuredDatabaseCostRule extends AbstractRule implements ContextRule {
    @Override
    public String code() {
        return RuleCodes.MEASURED_DATABASE_COST_RULE_CODE;
    }

    @Override
    public String description() {
        return "Связывает дорогие операции в планах PostgreSQL и статистике вызовов с конкретным SQL в проекте";
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        List<Violation> findings = new ArrayList<>();
        new ObservedQueryPlans().match(context, (query, measured) -> findings.add(finding(query, measured)));
        return findings;
    }

    public Violation finding(SqlSources.Query query, ObservedQueryPlans.Observation measured) {
        List<FindingEvidence.Origin> sources = List.of(measured.source());
        FindingEvidence proof = query.node()
                .map(node -> FindingEvidence.at(node, FindingEvidence.Kind.INDIVIDUAL, sources))
                .orElseGet(() -> new FindingEvidence(FindingEvidence.Kind.INDIVIDUAL, 0, 0, 0, "", sources));
        String message = "В измерении PostgreSQL " + String.join(", ", measured.reasons())
                + ". Проверьте стоимость на характерных значениях параметров и актуальность статистики таблиц.";
        return new Violation(errorLevel(), errorType(), code(), name(), query.file(), query.line(),
                message, Confidence.PROBABLE, List.of(), proof);
    }
}
