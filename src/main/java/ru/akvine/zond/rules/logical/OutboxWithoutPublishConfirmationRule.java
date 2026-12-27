package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.messaging.OutboxConfirmations;

@Component
public class OutboxWithoutPublishConfirmationRule extends EnterpriseRule {
    public OutboxWithoutPublishConfirmationRule() {
        super(RuleCodes.OUTBOX_WITHOUT_PUBLISH_CONFIRMATION_RULE_CODE,
                "Запись outbox помечена отправленной до подтверждения Kafka",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        OutboxConfirmations.inspect(scan);
    }
}
