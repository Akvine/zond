package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.MethodDeclaration;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractContextRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Messaging;
import ru.akvine.zond.rules.support.TestClasses;
import ru.akvine.zond.rules.support.messaging.ListenerPolicy;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

@Component
public class ListenerWithoutDeadLetterRule extends AbstractContextRule {
    public record Listener(SourceFile source, MethodDeclaration method) {
    }

    @Override
    public String code() {
        return RuleCodes.LISTENER_WITHOUT_DEAD_LETTER_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует проект и ищет слушателей очередей, для которых не настроены ни очередь ошибок, ни ограничение повторов";
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        List<Listener> rabbit = listeners(context, Messaging::isRabbitListener);
        List<Listener> kafka = listeners(context, Messaging::isKafkaListener);
        List<Violation> violations = new ArrayList<>();
        if (rabbit.isEmpty() && kafka.isEmpty()) {
            return violations;
        }
        ListenerPolicy policy = ListenerPolicy.of(context);
        rabbit.removeIf(item -> !policy.missing(item.method(), true));
        kafka.removeIf(item -> !policy.missing(item.method(), false));
        for (Listener listener : rabbit) {
            violations.add(violation(listener.source(), listener.method(),
                    "У слушателя '" + listener.method().getNameAsString() + "' не видна настройка отказа или "
                            + "ограничения повторов RabbitMQ (слушателей без защиты: " + rabbit.size() + "). "
                            + "Проверьте default-requeue-rejected, лимит попыток и маршрут x-dead-letter-exchange"));
        }
        for (Listener listener : kafka) {
            String manual = Messaging.acknowledgment(listener.method()).isPresent()
                    ? " При ручном подтверждении проверьте, что обработка завершилась до acknowledge()."
                    : "";
            violations.add(violation(listener.source(), listener.method(),
                    "Слушатель '" + listener.method().getNameAsString()
                            + "'. Не найдена настройка обработки неисправимых ошибок Kafka для этого слушателя"
                            + " (слушателей без защиты: " + kafka.size() + ")." + manual
                            + " Проверьте политику повторов и перенаправление в отдельный топик через"
                            + " DeadLetterPublishingRecoverer или @RetryableTopic"));
        }
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    // Слушатель, который сам глушит все исключения, до брокера ошибку не доводит: повторов у него не будет
    private List<Listener> listeners(ScanContext context, Predicate<MethodDeclaration> ofBroker) {
        List<Listener> listeners = new ArrayList<>();
        for (SourceFile source : context.sources()) {
            for (MethodDeclaration method : Messaging.listeners(source)) {
                if (ofBroker.test(method) && !TestClasses.isInside(method) && !Messaging.swallowsEverything(method)) {
                    listeners.add(new Listener(source, method));
                }
            }
        }
        return listeners;
    }
}
