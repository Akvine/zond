package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ServiceBoundaries;
import ru.akvine.zond.rules.support.Review;

@Component
public class KafkaOffsetBeforeProcessingRule extends EnterpriseRule {
    public KafkaOffsetBeforeProcessingRule() {
        super(RuleCodes.KAFKA_OFFSET_BEFORE_PROCESSING_RULE_CODE,
                "Смещение Kafka подтверждено до обработки сообщения",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        ServiceBoundaries.inspect(scan, ServiceBoundaries.Kind.KAFKA_OFFSET_BEFORE_PROCESSING);
    }
}
