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
public class ImmediateRabbitRequeueRule extends EnterpriseRule {
    public ImmediateRabbitRequeueRule() {
        super(RuleCodes.IMMEDIATE_RABBIT_REQUEUE_RULE_CODE,
                "Возврат сообщения RabbitMQ без видимого ограничения повторов",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        RabbitDeliveries.inspect(scan, RabbitDeliveries.Kind.REQUEUE);
    }
}
