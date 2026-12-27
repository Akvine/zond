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
public class KafkaRetryReorderingRule extends EnterpriseRule {
    public KafkaRetryReorderingRule() {
        super(RuleCodes.KAFKA_RETRY_REORDERING_RULE_CODE,
                "Повторная отправка Kafka может нарушить порядок сообщений одной партиции",
                ErrorLevel.MINOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        KafkaSettings.producers(scan).filter(client -> !client.transactional())
                .filter(client -> client.number("retries") > 0)
                .filter(client -> client.number("max.in.flight.requests.per.connection") > 1)
                .filter(this::withoutIdempotence)
                .forEach(client -> client.report(scan,
                        "При повторе первая партия может прийти после следующей. Для строгого порядка проверьте "
                                + "идемпотентность или ограничьте запросы в полёте до одного",
                        "max.in.flight.requests.per.connection", "retries", "enable.idempotence", "acks"));
    }

    private boolean withoutIdempotence(KafkaSettings client) {
        return client.is("enable.idempotence", "false")
                || !client.settings().containsKey("enable.idempotence")
                && (client.is("acks", "1") || client.is("acks", "0")
                        || client.number("max.in.flight.requests.per.connection") > 5);
    }
}
