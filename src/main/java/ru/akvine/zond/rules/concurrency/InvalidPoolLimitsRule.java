package ru.akvine.zond.rules.concurrency;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.concurrent.PoolLimits;

@Component
public class InvalidPoolLimitsRule extends EnterpriseRule {
    public InvalidPoolLimitsRule() {
        super(RuleCodes.INVALID_POOL_LIMITS_RULE_CODE,
                "Недопустимое сочетание параметров пула потоков",
                ErrorLevel.MAJOR, ErrorType.CONCURRENCY, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        PoolLimits.inspect(scan);
    }
}
