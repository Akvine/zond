package ru.akvine.zond.rules.concurrency;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.concurrent.GateProtocols;

@Component
public class UncheckedLatchDeadlineRule extends EnterpriseRule {
    public UncheckedLatchDeadlineRule() {
        super(RuleCodes.UNCHECKED_LATCH_DEADLINE_RULE_CODE,
                "Результат публикуется без проверки таймаута CountDownLatch",
                ErrorLevel.MAJOR, ErrorType.CONCURRENCY, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        GateProtocols.timedLatch(scan);
    }
}
