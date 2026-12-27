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
public class RabbitAcknowledgementChannelRule extends EnterpriseRule {
    public RabbitAcknowledgementChannelRule() {
        super(RuleCodes.RABBIT_ACKNOWLEDGEMENT_CHANNEL_RULE_CODE,
                "Для подтверждения доставки RabbitMQ открыт другой канал",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        RabbitDeliveries.inspect(scan, RabbitDeliveries.Kind.WRONG_CHANNEL);
    }
}
