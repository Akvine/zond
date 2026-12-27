package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.cql.CqlChecks;

@Component
public class CqlDistinctSelectionRule extends EnterpriseRule {
    public CqlDistinctSelectionRule() {
        super(RuleCodes.CQL_DISTINCT_SELECTION_RULE_CODE,
                "Проверяет колонки и область выборки SELECT DISTINCT в Cassandra",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        CqlChecks.inspect(scan, CqlChecks.Kind.DISTINCT);
    }
}
