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
public class ChangingRetryKeyRule extends EnterpriseRule {
    public ChangingRetryKeyRule() {
        super(RuleCodes.CHANGING_RETRY_KEY_RULE_CODE,
                "Ключ идемпотентности меняется при повторе POST",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        RetriedCalls.inspect(scan, RetriedCalls.Kind.REGENERATED);
    }
}
