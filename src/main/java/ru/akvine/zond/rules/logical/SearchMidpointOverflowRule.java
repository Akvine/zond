package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.algorithms.Bisections;

@Component
public class SearchMidpointOverflowRule extends EnterpriseRule {
    public SearchMidpointOverflowRule() {
        super(RuleCodes.SEARCH_MIDPOINT_OVERFLOW_RULE_CODE,
                "Середина диапазона вычисляется через потенциально переполняющуюся сумму",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        Bisections.inspect(scan, Bisections.Kind.OVERFLOW);
    }
}
