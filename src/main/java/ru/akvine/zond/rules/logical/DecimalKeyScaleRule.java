package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.money.DecimalLookup;

@Component
public class DecimalKeyScaleRule extends EnterpriseRule {
    public DecimalKeyScaleRule() {
        super(RuleCodes.DECIMAL_KEY_SCALE_RULE_CODE,
                "Поиск ключа BigDecimal с другим масштабом не найдёт численно равное значение",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        DecimalLookup.inspect(scan);
    }
}
