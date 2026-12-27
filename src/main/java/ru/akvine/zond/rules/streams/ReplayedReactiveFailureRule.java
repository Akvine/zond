package ru.akvine.zond.rules.streams;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.retry.ReactorRetries;

@Component
public class ReplayedReactiveFailureRule extends EnterpriseRule {
    public ReplayedReactiveFailureRule() {
        super(RuleCodes.REPLAYED_REACTIVE_FAILURE_RULE_CODE,
                "При повторной подписке используется сохранённый результат ошибки",
                ErrorLevel.MAJOR, ErrorType.STREAM, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        ReactorRetries.inspect(scan, ReactorRetries.Kind.REPLAY);
    }
}
