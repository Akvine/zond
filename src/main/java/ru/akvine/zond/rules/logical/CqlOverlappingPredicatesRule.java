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
public class CqlOverlappingPredicatesRule extends EnterpriseRule {
    public CqlOverlappingPredicatesRule() {
        super(RuleCodes.CQL_OVERLAPPING_PREDICATES_RULE_CODE,
                "Выявляет повторное равенство или две границы одной стороны в ограничениях CQL",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        CqlChecks.inspect(scan, CqlChecks.Kind.PREDICATE);
    }
}
