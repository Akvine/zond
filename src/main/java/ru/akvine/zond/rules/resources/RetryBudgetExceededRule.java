package ru.akvine.zond.rules.resources;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.retry.ResilienceLimits;

@Component
public class RetryBudgetExceededRule extends EnterpriseRule {
    public RetryBudgetExceededRule() {
        super(RuleCodes.RETRY_BUDGET_EXCEEDED_RULE_CODE,
                "Паузы между попытками превышают общий таймаут операции",
                ErrorLevel.MAJOR, ErrorType.RESOURCE, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        ResilienceLimits.inspect(scan, ResilienceLimits.Kind.BUDGET);
    }
}
