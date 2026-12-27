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
public class KafkaRecoveryToSourceRule extends EnterpriseRule {
    public KafkaRecoveryToSourceRule() {
        super(RuleCodes.KAFKA_RECOVERY_TO_SOURCE_RULE_CODE,
                "Маршрут неисправимой записи Kafka всегда ведёт в исходный топик",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        KafkaRecovery.inspect(scan, KafkaRecovery.Kind.SOURCE);
    }
}
