package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.TransactionFacts;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class TransactionalEventFallbackMismatchRule extends EnterpriseRule {
    public TransactionalEventFallbackMismatchRule() {
        super(RuleCodes.TRANSACTIONAL_EVENT_FALLBACK_MISMATCH_RULE_CODE,
                "Обработчик с fallbackExecution рассчитывает на успешный коммит",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    protected void inspect(Review scan) {
        scan.methods().filter(TransactionFacts::afterCommit)
                .filter(m -> "true".equals(annotation(m, "TransactionalEventListener", "fallbackExecution")))
                .filter(m -> inside(m).anyMatch(c -> longRunning(c) || named(c, "registerSynchronization")))
                .forEach(m -> scan.report(m, "При публикации вне транзакции слушатель тоже выполнится. Проверьте допустимость побочных эффектов"));
    }
}
