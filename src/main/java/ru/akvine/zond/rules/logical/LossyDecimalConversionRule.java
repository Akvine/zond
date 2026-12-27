package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.money.DecimalArithmetic;

@Component
public class LossyDecimalConversionRule extends EnterpriseRule {
    public LossyDecimalConversionRule() {
        super(RuleCodes.LOSSY_DECIMAL_CONVERSION_RULE_CODE,
                "Преобразование BigDecimal в целое меняет значение",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        DecimalArithmetic.lossy(scan);
    }
}
