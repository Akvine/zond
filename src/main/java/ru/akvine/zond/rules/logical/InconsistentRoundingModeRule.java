package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.money.MonetaryCalculations;

@Component
public class InconsistentRoundingModeRule extends EnterpriseRule {
    public InconsistentRoundingModeRule() {
        super(RuleCodes.INCONSISTENT_ROUNDING_MODE_RULE_CODE,
                "Для одного значения и масштаба применены разные способы округления",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        MonetaryCalculations.inconsistent(scan);
    }
}
