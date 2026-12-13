package ru.akvine.zond.rules.concurrency;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.TransactionFacts;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class DistributedLockLeaseTooShortRule extends EnterpriseRule {
    public DistributedLockLeaseTooShortRule() {
        super(RuleCodes.DISTRIBUTED_LOCK_LEASE_TOO_SHORT_RULE_CODE,
                "Ожидание в задаче превышает срок действия блокировки ShedLock",
                ErrorLevel.CRITICAL, ErrorType.CONCURRENCY, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        scan.methods().filter(m -> Annotations.has(m, "SchedulerLock")).forEach(m -> {
            long lease = millis(annotation(m, "SchedulerLock", "lockAtMostFor"));
            long work = TransactionFacts.sleepTime(m);
            if (lease > 0 && work >= lease && inside(m).noneMatch(c -> named(c, "extendActiveLock"))) {
                scan.report(m, "Блокировка " + lease + " мс, ожидание " + work + " мс. Возможен параллельный запуск");
            }
        });
    }
}
