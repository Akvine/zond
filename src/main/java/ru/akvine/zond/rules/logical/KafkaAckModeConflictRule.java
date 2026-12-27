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
public class KafkaAckModeConflictRule extends EnterpriseRule {
    public KafkaAckModeConflictRule() {
        super(RuleCodes.KAFKA_ACK_MODE_CONFLICT_RULE_CODE,
                "Конфликт способа подтверждения сообщений в Spring Kafka",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        KafkaSettings.withListeners(scan).filter(client -> client.profile() != null).forEach(client -> {
            String mode = client.text("ack-mode").replace("-", "").replace("_", "");
            if (client.is("enable.auto.commit", "true")
                    && ("manual".equalsIgnoreCase(mode) || "manualImmediate".equalsIgnoreCase(mode))) {
                client.report(scan, "Spring Kafka не принимает ручное подтверждение при включённом enable.auto.commit",
                        "ack-mode", "enable.auto.commit");
            }
            if (client.is("listener.type", "batch") && "record".equalsIgnoreCase(mode)) {
                client.report(scan, "Для пакетного слушателя AckMode.RECORD недоступен",
                        "ack-mode", "listener.type");
            }
        });
    }
}
