package ru.akvine.zond.rules.concurrency;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.concurrent.CompletableCancellation;

@Component
public class CompletableCancelInterruptionRule extends EnterpriseRule {
    public CompletableCancelInterruptionRule() {
        super(RuleCodes.COMPLETABLE_CANCEL_INTERRUPTION_RULE_CODE,
                "Отмена CompletableFuture не прерывает запущенную операцию",
                ErrorLevel.MAJOR, ErrorType.CONCURRENCY, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        CompletableCancellation.inspect(scan);
    }
}
