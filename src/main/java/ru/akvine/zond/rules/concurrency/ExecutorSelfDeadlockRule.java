package ru.akvine.zond.rules.concurrency;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.AsyncFacts;
import ru.akvine.zond.rules.support.Review;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class ExecutorSelfDeadlockRule extends EnterpriseRule {
    public ExecutorSelfDeadlockRule() {
        super(RuleCodes.EXECUTOR_SELF_DEADLOCK_RULE_CODE,
                "Единственный поток пула ожидает задачу из своей очереди",
                ErrorLevel.CRITICAL, ErrorType.CONCURRENCY, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        AsyncFacts.starvation(scan, true);
    }
}
