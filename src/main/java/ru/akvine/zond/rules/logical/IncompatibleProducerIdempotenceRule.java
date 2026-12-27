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
public class IncompatibleProducerIdempotenceRule extends EnterpriseRule {
    public IncompatibleProducerIdempotenceRule() {
        super(RuleCodes.INCOMPATIBLE_PRODUCER_IDEMPOTENCE_RULE_CODE,
                "Конфликт настроек идемпотентной или транзакционной отправки Kafka",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        KafkaSettings.producers(scan).forEach(client -> check(scan, client));
    }

    private void check(Review scan, KafkaSettings client) {
        if (client.transactional() && client.is("enable.idempotence", "false")) {
            client.report(scan, "Транзакционный producer требует идемпотентности", "enable.idempotence",
                    "transactional.id", "transaction-id-prefix");
            return;
        }
        if (!client.transactional() && !client.is("enable.idempotence", "true")) {
            return;
        }
        if (client.is("acks", "0") || client.is("acks", "1")) {
            conflict(scan, client, "acks", "Для идемпотентной отправки требуется acks=all или -1");
        }
        if (client.number("retries") == 0) {
            conflict(scan, client, "retries", "Для идемпотентной отправки retries должно быть больше нуля");
        }
        if (client.number("max.in.flight.requests.per.connection") > 5) {
            conflict(scan, client, "max.in.flight.requests.per.connection",
                    "Идемпотентный producer допускает не более пяти неподтверждённых запросов на соединение");
        }
    }

    private void conflict(Review scan, KafkaSettings client, String key, String detail) {
        client.report(scan, detail, key, "enable.idempotence", "transactional.id", "transaction-id-prefix");
    }
}
