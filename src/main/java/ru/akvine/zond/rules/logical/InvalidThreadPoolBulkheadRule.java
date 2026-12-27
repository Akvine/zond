package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.retry.ResilienceLimits;

@Component
public class InvalidThreadPoolBulkheadRule extends EnterpriseRule {
    public InvalidThreadPoolBulkheadRule() {
        super(RuleCodes.INVALID_THREAD_POOL_BULKHEAD_RULE_CODE,
                "Противоречивые параметры пула ThreadPoolBulkhead",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        ResilienceLimits.inspect(scan, ResilienceLimits.Kind.POOL);
    }
}
