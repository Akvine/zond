package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.messaging.RetryInterceptors;

@Component
public class AlwaysRetryOperationsRule extends EnterpriseRule {
    public AlwaysRetryOperationsRule() {
        super(RuleCodes.ALWAYS_RETRY_OPERATIONS_RULE_CODE,
                "Spring Retry настроен без предела повторов",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        RetryInterceptors.inspect(scan, RetryInterceptors.Kind.UNBOUNDED);
    }
}
