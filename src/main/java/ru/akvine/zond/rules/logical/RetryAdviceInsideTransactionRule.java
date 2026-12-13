package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ServiceBoundaries;
import ru.akvine.zond.rules.support.Review;

@Component
public class RetryAdviceInsideTransactionRule extends EnterpriseRule {
    public RetryAdviceInsideTransactionRule() {
        super(RuleCodes.RETRY_ADVICE_INSIDE_TRANSACTION_RULE_CODE,
                "По явному порядку аспектов повторная попытка выполняется внутри транзакции",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    protected void inspect(Review scan) {
        ServiceBoundaries.inspect(scan, ServiceBoundaries.Kind.RETRY_ADVICE_INSIDE_TRANSACTION);
    }
}
