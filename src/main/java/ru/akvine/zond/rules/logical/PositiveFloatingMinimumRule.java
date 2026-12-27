package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.money.FloatingBounds;

@Component
public class PositiveFloatingMinimumRule extends EnterpriseRule {
    public PositiveFloatingMinimumRule() {
        super(RuleCodes.POSITIVE_FLOATING_MINIMUM_RULE_CODE,
                "При ограничении знакового диапазона используется положительная граница MIN_VALUE",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        FloatingBounds.inspect(scan);
    }
}
