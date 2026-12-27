package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.messaging.RabbitDeliveries;

@Component
public class DuplicateRabbitAcknowledgementRule extends EnterpriseRule {
    public DuplicateRabbitAcknowledgementRule() {
        super(RuleCodes.DUPLICATE_RABBIT_ACKNOWLEDGEMENT_RULE_CODE,
                "Один тег доставки RabbitMQ подтверждается или отклоняется несколько раз",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        RabbitDeliveries.inspect(scan, RabbitDeliveries.Kind.REPEATED);
    }
}
