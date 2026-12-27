package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.messaging.KafkaListeners;

@Component
public class IgnoredKafkaListenerIdentityRule extends EnterpriseRule {
    public IgnoredKafkaListenerIdentityRule() {
        super(RuleCodes.IGNORED_KAFKA_LISTENER_IDENTITY_RULE_CODE,
                "Spring Kafka игнорирует идентификатор в properties аннотации слушателя",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        KafkaListeners.of(scan).forEach(listener -> listener.ignored().forEach((key, value) -> {
            String attribute = "group.id".equals(key) ? "groupId" : "clientIdPrefix";
            value.report(scan, "@KafkaListener не применяет " + key + " из properties. Используйте " + attribute);
        }));
    }
}
