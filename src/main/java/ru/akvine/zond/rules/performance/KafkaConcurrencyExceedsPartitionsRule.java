package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.CapacityFacts;
import ru.akvine.zond.rules.support.Messaging;
import ru.akvine.zond.rules.support.Review;

import java.util.HashMap;
import java.util.Map;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class KafkaConcurrencyExceedsPartitionsRule extends EnterpriseRule {
    public KafkaConcurrencyExceedsPartitionsRule() {
        super(RuleCodes.KAFKA_CONCURRENCY_EXCEEDS_PARTITIONS_RULE_CODE,
                "Для одного топика задано больше потребителей, чем партиций",
                ErrorLevel.MAJOR, ErrorType.PERFORMANCE, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        Map<String, Long> counts = new HashMap<>();
        scan.calls("partitions").filter(c -> c.getArguments().size() == 1 && c.getScope().isPresent())
                .filter(c -> c.getScope().get() instanceof MethodCallExpr name && named(name, "name")
                        && receiver(name).equals("TopicBuilder") && name.getArguments().size() == 1
                        && name.getArgument(0).isStringLiteralExpr())
                .forEach(c -> counts.merge(literal(c.getScope().get().asMethodCallExpr().getArgument(0)),
                        positive(literal(c.getArgument(0))), (a, b) -> a.equals(b) ? a : -1L));
        long replicas = CapacityFacts.replicas(scan);
        if (replicas < 1) {
            return;
        }
        scan.methods()
                .filter(Messaging::isKafkaListener)
                .forEach(
                        m -> {
                            String topic = annotation(m, "KafkaListener", "topics");
                            long partitions = counts.getOrDefault(topic, -1L);
                            String own = annotation(m, "KafkaListener", "concurrency");
                            long workers =
                                    positive(
                                            own.isEmpty()
                                                    ? scan.setting(
                                                                    "spring.kafka.listener.concurrency")
                                                            .orElse("")
                                                    : own);
                            if (partitions > 0 && workers > partitions / replicas) {
                                scan.report(
                                        m,
                                        "Число партиций топика "
                                                + topic
                                                + " — "
                                                + partitions
                                                + ", число потребителей — "
                                                + replicas
                                                + " × "
                                                + workers);
                            }
                        });
    }
}
