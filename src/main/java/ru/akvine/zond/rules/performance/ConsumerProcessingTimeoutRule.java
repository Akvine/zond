package ru.akvine.zond.rules.performance;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.Messaging;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.TransactionFacts;
import ru.akvine.zond.rules.support.TransactionScopes;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class ConsumerProcessingTimeoutRule extends EnterpriseRule {
    public ConsumerProcessingTimeoutRule() {
        super(RuleCodes.CONSUMER_PROCESSING_TIMEOUT_RULE_CODE,
                "Время обработки пачки Kafka может превысить max.poll.interval.ms",
                ErrorLevel.MAJOR, ErrorType.PERFORMANCE, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        long count = scan.setting("spring.kafka.consumer.max-poll-records").map(Evidence::positive).orElse(-1L);
        long limit = scan.setting("spring.kafka.consumer.properties.max.poll.interval.ms").map(Evidence::millis).orElse(-1L);
        if (limit < 1 || count < 1) {
            return;
        }
        boolean batch = scan.setting("spring.kafka.listener.type").filter("batch"::equalsIgnoreCase).isPresent();
        scan.methods()
                .filter(Messaging::isKafkaListener)
                .filter(m -> !TransactionScopes.isAsync(m))
                .forEach(
                        m -> {
                            long time = TransactionFacts.sleepTime(m);
                            long multiplier =
                                    batch || "true".equals(annotation(m, "KafkaListener", "batch"))
                                            ? 1
                                            : count;
                            if (time > limit / multiplier) {
                                scan.report(
                                        m,
                                        multiplier
                                                + " × "
                                                + time
                                                + " мс при лимите "
                                                + limit
                                                + " мс");
                            }
                        });
    }
}
