package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.expr.MethodCallExpr;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.Modules;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.TestClasses;
import ru.akvine.zond.rules.support.messaging.KafkaListeners;
import ru.akvine.zond.rules.support.messaging.KafkaListeners.Listener;
import ru.akvine.zond.rules.support.messaging.KafkaPublishing;
import ru.akvine.zond.rules.support.messaging.KafkaSettings;

@Component
public class KafkaUncommittedListenerRule extends EnterpriseRule {
    public KafkaUncommittedListenerRule() {
        super(RuleCodes.KAFKA_UNCOMMITTED_LISTENER_RULE_CODE,
                "Слушатель Kafka может прочитать сообщения отменённой транзакции",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        List<Listener> listeners = KafkaListeners.of(scan);
        if (listeners.isEmpty()) {
            return;
        }
        Map<String, List<MethodCallExpr>> topics = new HashMap<>();
        scan.calls("send").filter(send -> send.getArguments().size() >= 2 && !TestClasses.isInside(send))
                .filter(KafkaPublishing::sends).filter(KafkaPublishing::transactional)
                .forEach(send -> AnnotationValues.text(send.getArgument(0), scan.classes())
                        .filter(topic -> !topic.isBlank() && !topic.contains("${") && !topic.contains("#{"))
                        .ifPresent(topic -> topics.computeIfAbsent(topic, ignored -> new ArrayList<>()).add(send)));
        if (topics.isEmpty()) {
            return;
        }
        Modules modules = Modules.of(scan.context().sources());
        for (Listener listener : listeners) {
            if (listener.options().stream().noneMatch(this::uncommitted)) {
                continue;
            }
            boolean shared = AnnotationValues.keys(listener.annotation(), Set.of("topics"), scan.classes()).stream()
                    .flatMap(topic -> topics.getOrDefault(topic, List.of()).stream())
                    .anyMatch(send -> !modules.areSeparate(send, listener.method()));
            if (shared) {
                scan.report(listener.method(), "В этот топик пишут транзакционно. Если нужны только подтверждённые "
                        + "события, проверьте isolation.level=read_committed и настройки кластера");
            }
        }
    }

    private boolean uncommitted(KafkaSettings client) {
        return client.is("isolation.level", "read_uncommitted") || client.is("isolation.level", "read-uncommitted")
                || !client.settings().containsKey("isolation.level") && client.profile() != null
                && client.profile().get("spring.kafka.producer.transaction-id-prefix").isPresent();
    }
}
