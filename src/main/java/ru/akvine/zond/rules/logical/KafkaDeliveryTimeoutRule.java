package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.messaging.KafkaSettings;

@Component
public class KafkaDeliveryTimeoutRule extends EnterpriseRule {
    public KafkaDeliveryTimeoutRule() {
        super(RuleCodes.KAFKA_DELIVERY_TIMEOUT_RULE_CODE,
                "Таймаут доставки Kafka меньше времени ожидания отправки и запроса",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        KafkaSettings.producers(scan).forEach(client -> {
            long delivery = client.number("delivery.timeout.ms");
            long request = client.number("request.timeout.ms");
            long linger = client.number("linger.ms");
            if (delivery >= 0 && (request > delivery || linger > delivery
                    || request >= 0 && linger >= 0 && delivery - request < linger)) {
                client.report(scan, "delivery.timeout.ms должен быть не меньше request.timeout.ms + linger.ms",
                        "delivery.timeout.ms", "request.timeout.ms", "linger.ms");
            }
        });
    }
}
