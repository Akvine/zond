package ru.akvine.zond.rules.datetime;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.time.TimeAmounts;

@Component
public class IncompatibleTimeUnitsRule extends EnterpriseRule {
    public IncompatibleTimeUnitsRule() {
        super(RuleCodes.INCOMPATIBLE_TIME_UNITS_RULE_CODE,
                "Значение времени передаётся в других единицах",
                ErrorLevel.MAJOR, ErrorType.DATE_AND_TIME, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        TimeAmounts.inspect(scan);
    }
}
