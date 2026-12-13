package ru.akvine.zond.rules.streams;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.ReactiveFacts;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.TransactionalAnnotations;
import ru.akvine.zond.rules.support.TransactionScopes;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class ReactiveTransactionDetachedRule extends EnterpriseRule {
    public ReactiveTransactionDetachedRule() {
        super(RuleCodes.REACTIVE_TRANSACTION_DETACHED_RULE_CODE,
                "Ручная подписка отделяет запись от реактивной транзакции",
                ErrorLevel.CRITICAL, ErrorType.STREAM, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        scan.calls("subscribe").filter(c -> method(c).filter(m -> ReactiveFacts.returnsPublisher(m)
                && TransactionalAnnotations.transactionOf(m).isPresent()).isPresent()
                || TransactionScopes.enclosingCallback(c).filter(t -> receiverType(t).equals("TransactionalOperator")).isPresent())
                .filter(c -> c.getScope().map(v -> LocalTypes.findInitializer(v).orElse(v))
                        .filter(v -> inside(v).anyMatch(write -> ReactiveFacts.reactiveWrite(scan, write))).isPresent())
                .forEach(c -> scan.report(c, "Свяжите запись с возвращаемым Publisher вместо отдельного subscribe"));
    }
}
