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
public class KafkaHeartbeatTimeoutRule extends EnterpriseRule {
    public KafkaHeartbeatTimeoutRule() {
        super(RuleCodes.KAFKA_HEARTBEAT_TIMEOUT_RULE_CODE,
                "Интервал heartbeat Kafka достигает таймаута сессии группы",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        KafkaSettings.withListeners(scan).filter(client -> !client.settings().containsKey("group.protocol")
                        || client.is("group.protocol", "classic"))
                .forEach(client -> {
                    long session = client.number("session.timeout.ms");
                    long interval = client.number("heartbeat.interval.ms");
                    if (session >= 0 && interval >= session) {
                        client.report(scan, "В классической группе heartbeat.interval.ms должен быть строго меньше "
                                + "session.timeout.ms", "heartbeat.interval.ms", "session.timeout.ms", "group.protocol");
                    }
                });
    }
}
