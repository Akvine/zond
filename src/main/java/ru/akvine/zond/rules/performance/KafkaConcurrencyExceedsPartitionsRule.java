package ru.akvine.zond.rules.performance;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.CapacityFacts;
import ru.akvine.zond.rules.support.Modules;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.messaging.KafkaListeners;
import ru.akvine.zond.rules.support.messaging.KafkaListeners.Listener;
import ru.akvine.zond.rules.support.messaging.KafkaSettings;
import ru.akvine.zond.rules.support.messaging.KafkaTopics;
import ru.akvine.zond.rules.support.messaging.KafkaTopics.Topic;

import java.util.List;
import java.util.Set;

@Component
public class KafkaConcurrencyExceedsPartitionsRule extends EnterpriseRule {
    public KafkaConcurrencyExceedsPartitionsRule() {
        super(RuleCodes.KAFKA_CONCURRENCY_EXCEEDS_PARTITIONS_RULE_CODE,
                "Для одного топика задано больше потребителей, чем партиций",
                ErrorLevel.MAJOR, ErrorType.PERFORMANCE, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        List<Listener> listeners = KafkaListeners.of(scan);
        if (listeners.isEmpty()) {
            return;
        }
        long replicas = CapacityFacts.replicas(scan);
        if (replicas < 1) {
            return;
        }
        List<Topic> definitions = KafkaTopics.of(scan);
        Modules modules = Modules.of(scan.context().sources());
        for (Listener listener : listeners) {
            List<String> topics = AnnotationValues.keys(listener.annotation(), Set.of("topics"), scan.classes());
            if (topics.size() != 1 || topics.getFirst().isBlank()) {
                continue;
            }
            String name = topics.getFirst();
            long partitions = definitions.stream().filter(topic -> name.equals(topic.name()))
                    .filter(topic -> topic.relevant(modules, listener.method())).mapToLong(Topic::partitions)
                    .reduce((first, other) -> first == other ? first : -1).orElse(-1);
            if (partitions < 1) {
                continue;
            }
            for (KafkaSettings settings : listener.options()) {
                long workers = settings.number("concurrency");
                if (workers > partitions / replicas) {
                    scan.report(listener.method(), "Число партиций топика " + name + " — " + partitions
                            + ", число потребителей — " + replicas + " × " + workers);
                    break;
                }
            }
        }
    }
}
