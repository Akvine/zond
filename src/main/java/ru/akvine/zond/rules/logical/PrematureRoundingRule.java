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
public class PrematureRoundingRule extends EnterpriseRule {
    public PrematureRoundingRule() {
        super(RuleCodes.PREMATURE_ROUNDING_RULE_CODE,
                "Промежуточный денежный результат округляется до следующего умножения",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        MonetaryCalculations.premature(scan);
    }
}
