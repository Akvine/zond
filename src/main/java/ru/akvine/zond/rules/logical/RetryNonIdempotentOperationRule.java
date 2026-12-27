package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.retry.RetriedCalls;

@Component
public class RetryNonIdempotentOperationRule extends EnterpriseRule {
    public RetryNonIdempotentOperationRule() {
        super(RuleCodes.RETRY_NON_IDEMPOTENT_OPERATION_RULE_CODE,
                "Повтор внешней записи без видимого ключа идемпотентности",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        RetriedCalls.inspect(scan, RetriedCalls.Kind.UNPROTECTED);
    }
}
