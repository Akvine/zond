package ru.akvine.zond.rules.logical;

import java.util.List;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.messaging.KafkaSettings;

@Component
public class KafkaConsumerProtocolConflictRule extends EnterpriseRule {
    public KafkaConsumerProtocolConflictRule() {
        super(RuleCodes.KAFKA_CONSUMER_PROTOCOL_CONFLICT_RULE_CODE,
                "Параметр классической группы несовместим с новым протоколом Kafka",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        KafkaSettings.withListeners(scan).filter(client -> client.is("group.protocol", "consumer"))
                .forEach(client -> {
                    for (String key : List.of("session.timeout.ms", "heartbeat.interval.ms", "partition.assignment.strategy")) {
                        if (client.settings().containsKey(key)) {
                            client.report(scan, "При group.protocol=consumer нельзя задавать " + key
                                    + " на клиенте. Проверьте конфигурацию группы на брокере", key, "group.protocol");
                        }
                    }
                });
    }
}
