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
public class RedeliveryAfterWriteRule extends EnterpriseRule {
    public RedeliveryAfterWriteRule() {
        super(RuleCodes.REDELIVERY_AFTER_WRITE_RULE_CODE,
                "Повторная доставка сообщения после записи без защиты от повторов",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    protected void inspect(Review scan) {
        EnterpriseAnalysis.inspect(scan, EnterpriseAnalysis.Kind.REDELIVERY_AFTER_WRITE);
    }
}
