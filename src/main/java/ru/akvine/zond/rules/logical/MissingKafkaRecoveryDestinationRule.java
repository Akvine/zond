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
public class MissingKafkaRecoveryDestinationRule extends EnterpriseRule {
    public MissingKafkaRecoveryDestinationRule() {
        super(RuleCodes.MISSING_KAFKA_RECOVERY_DESTINATION_RULE_CODE,
                "Функция выбора топика для сбойных записей Kafka всегда возвращает null",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        KafkaRecovery.inspect(scan, KafkaRecovery.Kind.MISSING);
    }
}
