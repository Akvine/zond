package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.messaging.KafkaTopics;

@Component
public class KafkaMinimumReplicaConflictRule extends EnterpriseRule {
    public KafkaMinimumReplicaConflictRule() {
        super(RuleCodes.KAFKA_MINIMUM_REPLICA_CONFLICT_RULE_CODE,
                "Для записи с acks=all топику Kafka не хватит синхронных реплик",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        KafkaTopics.of(scan).stream()
                .filter(topic -> topic.replicas() > 0 && topic.inSync() > topic.replicas())
                .forEach(topic -> topic.report(scan, "min.insync.replicas=" + topic.inSync()
                        + " превышает заданное число реплик (" + topic.replicas() + ")"));
    }
}
