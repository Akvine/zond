package ru.akvine.zond.rules.performance;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.retry.ReactorRetries;

@Component
public class UnboundedReactiveRetryRule extends EnterpriseRule {
    public UnboundedReactiveRetryRule() {
        super(RuleCodes.UNBOUNDED_REACTIVE_RETRY_RULE_CODE,
                "Повторы Reactor без ограничения попыток и задержки",
                ErrorLevel.MAJOR, ErrorType.PERFORMANCE, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        ReactorRetries.inspect(scan, ReactorRetries.Kind.UNLIMITED);
    }
}
