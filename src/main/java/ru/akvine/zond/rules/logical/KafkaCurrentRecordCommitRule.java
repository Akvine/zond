package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.messaging.KafkaOffsetCommits;

@Component
public class KafkaCurrentRecordCommitRule extends EnterpriseRule {
    public KafkaCurrentRecordCommitRule() {
        super(RuleCodes.KAFKA_CURRENT_RECORD_COMMIT_RULE_CODE,
                "После обработки Kafka сохраняется смещение той же записи",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        KafkaOffsetCommits.inspect(scan);
    }
}
