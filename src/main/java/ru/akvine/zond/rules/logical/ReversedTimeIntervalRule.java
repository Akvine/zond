package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.EnterpriseAnalysis;
import ru.akvine.zond.rules.support.Review;

@Component
public class ReversedTimeIntervalRule extends EnterpriseRule {
    public ReversedTimeIntervalRule() {
        super(RuleCodes.REVERSED_TIME_INTERVAL_RULE_CODE,
                "Границы интервала дат заданы в обратном порядке",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        EnterpriseAnalysis.inspect(scan, EnterpriseAnalysis.Kind.REVERSED_TIME_INTERVAL);
    }
}
