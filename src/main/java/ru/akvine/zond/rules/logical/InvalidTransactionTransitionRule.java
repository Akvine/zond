package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ProtocolFlow;
import ru.akvine.zond.rules.support.Review;

@Component
public class InvalidTransactionTransitionRule extends EnterpriseRule {
    public InvalidTransactionTransitionRule() {
        super(RuleCodes.INVALID_TRANSACTION_TRANSITION_RULE_CODE,
                "Операция не соответствует состоянию ручной транзакции",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        ProtocolFlow.inspect(scan, ProtocolFlow.Kind.INVALID_TRANSACTION_TRANSITION);
    }
}
