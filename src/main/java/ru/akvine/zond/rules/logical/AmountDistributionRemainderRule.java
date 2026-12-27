package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.money.EqualPayouts;

@Component
public class AmountDistributionRemainderRule extends EnterpriseRule {
    public AmountDistributionRemainderRule() {
        super(
                RuleCodes.AMOUNT_DISTRIBUTION_REMAINDER_RULE_CODE,
                "Равные округлённые выплаты в сумме отличаются от исходной величины",
                ErrorLevel.CRITICAL,
                ErrorType.LOGICAL,
                Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        EqualPayouts.inspect(scan);
    }
}
