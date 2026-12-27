package ru.akvine.zond.rules.performance;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.TransactionFacts;
import ru.akvine.zond.rules.support.TransactionScopes;
import ru.akvine.zond.rules.support.messaging.KafkaListeners;
import ru.akvine.zond.rules.support.messaging.KafkaListeners.Listener;
import ru.akvine.zond.rules.support.messaging.KafkaSettings;

@Component
public class ConsumerProcessingTimeoutRule extends EnterpriseRule {
    public ConsumerProcessingTimeoutRule() {
        super(RuleCodes.CONSUMER_PROCESSING_TIMEOUT_RULE_CODE,
                "Время обработки пачки Kafka может превысить max.poll.interval.ms",
                ErrorLevel.MAJOR, ErrorType.PERFORMANCE, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        for (Listener listener : KafkaListeners.of(scan)) {
            if (listener.options().isEmpty() || TransactionScopes.isAsync(listener.method())) {
                continue;
            }
            long time = TransactionFacts.sleepTime(listener.method());
            if (time <= 0) {
                continue;
            }
            for (KafkaSettings settings : listener.options()) {
                long limit = Evidence.millis(settings.text("max.poll.interval.ms"));
                long multiplier = multiplier(listener, settings);
                if (multiplier > 0 && limit > 0 && time > limit / multiplier) {
                    scan.report(listener.method(), multiplier + " × " + time + " мс при лимите " + limit + " мс");
                    break;
                }
            }
        }
    }

    private long multiplier(Listener listener, KafkaSettings settings) {
        if (settings.settings().containsKey("batch")) {
            if (settings.is("batch", "true")) {
                return 1;
            }
            if (!settings.is("batch", "false")) {
                return -1;
            }
        } else if (settings.is("listener.type", "batch") || listener.customFactory()) {
            return 1;
        } else if (settings.settings().containsKey("listener.type") && !settings.is("listener.type", "single")) {
            return -1;
        }
        return settings.number("max.poll.records");
    }
}
