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
public class ThreadPoolStarvationRule extends EnterpriseRule {
    public ThreadPoolStarvationRule() {
        super(RuleCodes.THREAD_POOL_STARVATION_RULE_CODE,
                "Рабочие потоки могут заблокироваться в ожидании задач своего ограниченного пула",
                ErrorLevel.CRITICAL, ErrorType.CONCURRENCY, Confidence.SUSPICION);
    }

    @Override
    protected void inspect(Review scan) {
        AsyncFacts.starvation(scan, false);
    }
}
