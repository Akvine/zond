package ru.akvine.zond.rules.concurrency;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.concurrent.AsyncWrites;

@Component
public class FutureTimeoutDoesNotStopWorkRule extends EnterpriseRule {
    public FutureTimeoutDoesNotStopWorkRule() {
        super(RuleCodes.FUTURE_TIMEOUT_DOES_NOT_STOP_WORK_RULE_CODE,
                "По таймауту запущена повторная запись, пока исходная задача может работать",
                ErrorLevel.CRITICAL, ErrorType.CONCURRENCY, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        AsyncWrites.inspectTimeout(scan);
    }
}
