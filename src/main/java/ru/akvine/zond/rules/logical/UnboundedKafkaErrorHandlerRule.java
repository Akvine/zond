package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.messaging.KafkaRecovery;

@Component
public class UnboundedKafkaErrorHandlerRule extends EnterpriseRule {
    public UnboundedKafkaErrorHandlerRule() {
        super(RuleCodes.UNBOUNDED_KAFKA_ERROR_HANDLER_RULE_CODE,
                "Обработчик ошибок Kafka повторяет доставку без предела времени и числа попыток",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        KafkaRecovery.inspect(scan, KafkaRecovery.Kind.UNBOUNDED);
    }
}
