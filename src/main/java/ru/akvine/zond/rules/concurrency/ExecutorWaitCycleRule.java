package ru.akvine.zond.rules.concurrency;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.AsyncFacts;
import ru.akvine.zond.rules.support.Review;

@Component
public class ExecutorWaitCycleRule extends EnterpriseRule {
    public ExecutorWaitCycleRule() {
        super(RuleCodes.EXECUTOR_WAIT_CYCLE_RULE_CODE,
                "Циклическое ожидание между однопоточными пулами",
                ErrorLevel.MAJOR, ErrorType.CONCURRENCY, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        AsyncFacts.cycles(scan);
    }
}
