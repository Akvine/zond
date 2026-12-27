package ru.akvine.zond.rules.performance;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.retry.ReactorRetries;
import ru.akvine.zond.rules.support.retry.RetriedCalls;

@Component
public class RetryMultiplicationRule extends EnterpriseRule {
    public RetryMultiplicationRule() {
        super(RuleCodes.RETRY_MULTIPLICATION_RULE_CODE,
                "Вложенные политики повторов перемножают число попыток",
                ErrorLevel.MAJOR, ErrorType.PERFORMANCE, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        RetriedCalls.inspect(scan, RetriedCalls.Kind.NESTED);
        ReactorRetries.inspect(scan, ReactorRetries.Kind.MULTIPLIED);
    }
}
