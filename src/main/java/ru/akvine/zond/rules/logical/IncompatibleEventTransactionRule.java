package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.events.SpringEventChecks;

@Component
public class IncompatibleEventTransactionRule extends EnterpriseRule {
    public IncompatibleEventTransactionRule() {
        super(RuleCodes.INCOMPATIBLE_EVENT_TRANSACTION_RULE_CODE,
                "Проверяет режим транзакции слушателя с учётом версии Spring и фазы события",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        SpringEventChecks.inspect(scan, SpringEventChecks.Kind.TRANSACTION);
    }
}
