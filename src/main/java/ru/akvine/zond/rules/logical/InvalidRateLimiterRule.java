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
public class InvalidRateLimiterRule extends EnterpriseRule {
    public InvalidRateLimiterRule() {
        super(RuleCodes.INVALID_RATE_LIMITER_RULE_CODE,
                "Некорректный лимит или интервал пополнения RateLimiter",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        ResilienceLimits.inspect(scan, ResilienceLimits.Kind.RATE);
    }
}
