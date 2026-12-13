package ru.akvine.zond.rules.concurrency;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.LockDependencies;
import ru.akvine.zond.rules.support.Review;

@Component
public class CrossMethodLockCycleRule extends EnterpriseRule {
    public CrossMethodLockCycleRule() {
        super(RuleCodes.CROSS_METHOD_LOCK_CYCLE_RULE_CODE,
                "Цикл захвата блокировок между вызовами методов",
                ErrorLevel.MAJOR, ErrorType.CONCURRENCY, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        LockDependencies.inspect(scan);
    }
}
