package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.TransactionalAnnotations;
import ru.akvine.zond.rules.support.TransactionFacts;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class TransactionTimeoutExceededRule extends EnterpriseRule {
    public TransactionTimeoutExceededRule() {
        super(RuleCodes.TRANSACTION_TIMEOUT_EXCEEDED_RULE_CODE,
                "Явное ожидание превышает таймаут транзакции",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        scan.methods()
                .forEach(
                        m ->
                                TransactionalAnnotations.transactionOf(m)
                                        .ifPresent(
                                                a -> {
                                                    long limit = positive(member(a, "timeout"));
                                                    if (limit <= 0) {
                                                        return;
                                                    }
                                                    long sleep = TransactionFacts.sleepTime(m);
                                                    long retry =
                                                            scan.graph().callsFrom(m).stream()
                                                                    .mapToLong(
                                                                            TransactionFacts
                                                                                    ::retryWait)
                                                                    .max()
                                                                    .orElse(0);
                                                    if (retry <= Long.MAX_VALUE - sleep
                                                            && (sleep + retry) / 1000 >= limit) {
                                                        scan.report(
                                                                a,
                                                                "Ожидание "
                                                                        + sleep
                                                                        + " мс"
                                                                        + (retry > 0
                                                                                ? " и паузы повторов до "
                                                                                        + retry
                                                                                        + " мс"
                                                                                : "")
                                                                        + " при лимите "
                                                                        + limit
                                                                        + " с");
                                                    }
                                                }));
    }
}
