package ru.akvine.zond.rules.performance;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.cql.CqlChecks;

@Component
public class CqlFilteringRequirementRule extends EnterpriseRule {
    public CqlFilteringRequirementRule() {
        super(RuleCodes.CQL_FILTERING_REQUIREMENT_RULE_CODE,
                "Проверяет, хватает ли известного ключа или индекса Cassandra для фильтра без ALLOW FILTERING",
                ErrorLevel.MINOR, ErrorType.PERFORMANCE, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        CqlChecks.inspect(scan, CqlChecks.Kind.FILTER);
    }
}
