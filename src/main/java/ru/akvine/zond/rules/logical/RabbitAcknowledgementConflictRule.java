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
public class RabbitAcknowledgementConflictRule extends EnterpriseRule {
    public RabbitAcknowledgementConflictRule() {
        super(RuleCodes.RABBIT_ACKNOWLEDGEMENT_CONFLICT_RULE_CODE,
                "Ручной ответ RabbitMQ конфликтует с режимом подтверждения контейнера",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        RabbitDeliveries.inspect(scan, RabbitDeliveries.Kind.CONTAINER);
    }
}
