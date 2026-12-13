package ru.akvine.zond.rules.concurrency;

import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Messaging;
import ru.akvine.zond.rules.support.Review;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class KafkaOrderingViolationRule extends EnterpriseRule {
    public KafkaOrderingViolationRule() {
        super(RuleCodes.KAFKA_ORDERING_VIOLATION_RULE_CODE,
                "Обработчик Kafka передаёт записи в пул без сохранения порядка",
                ErrorLevel.CRITICAL, ErrorType.CONCURRENCY, Confidence.SUSPICION);
    }

    @Override
    protected void inspect(Review scan) {
        scan.methods().filter(Messaging::isKafkaListener).filter(m -> m.getType().isVoidType())
                .forEach(m -> inside(m).filter(Evidence::asyncCall).filter(Evidence::discarded)
                        .filter(c -> c.getArguments().stream().anyMatch(a -> m.getParameters().stream()
                                .anyMatch(p -> uses(a, p.getNameAsString()))))
                        .filter(c -> c.getScope().flatMap(LocalTypes::findInitializer)
                                .filter(i -> i instanceof MethodCallExpr pool && (named(pool, "newSingleThreadExecutor")
                                        || named(pool, "newFixedThreadPool") && !pool.getArguments().isEmpty()
                                        && literal(pool.getArgument(0)).equals("1"))).isEmpty())
                        .forEach(c -> scan.report(c, "Если порядок внутри партиции важен, проверьте последовательность выполнения задач")));
    }
}
