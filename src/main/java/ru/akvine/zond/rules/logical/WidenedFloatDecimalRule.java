package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.money.DecimalInputs;

@Component
public class WidenedFloatDecimalRule extends EnterpriseRule {
    public WidenedFloatDecimalRule() {
        super(RuleCodes.WIDENED_FLOAT_DECIMAL_RULE_CODE,
                "BigDecimal.valueOf сохраняет погрешность расширения float до double",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        DecimalInputs.widened(scan);
    }
}
