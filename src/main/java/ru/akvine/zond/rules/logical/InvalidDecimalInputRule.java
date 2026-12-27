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
public class InvalidDecimalInputRule extends EnterpriseRule {
    public InvalidDecimalInputRule() {
        super(RuleCodes.INVALID_DECIMAL_INPUT_RULE_CODE,
                "Константа приводит к NumberFormatException при создании BigDecimal",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        DecimalInputs.invalid(scan);
    }
}
