package ru.akvine.zond.rules.concurrency;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.TestClasses;
import ru.akvine.zond.rules.support.concurrent.PoolLimits;

@Component
public class InvalidSchedulePeriodRule extends EnterpriseRule {
    public InvalidSchedulePeriodRule() {
        super(RuleCodes.INVALID_SCHEDULE_PERIOD_RULE_CODE,
                "Период запуска задачи должен быть положительным",
                ErrorLevel.MAJOR, ErrorType.CONCURRENCY, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        scan.calls("scheduleAtFixedRate", "scheduleWithFixedDelay")
                .filter(PoolLimits::invalidPeriod).filter(call -> !TestClasses.isInside(call))
                .filter(call -> Evidence.method(call).filter(owner -> ConstantValues.isUnreachable(call, owner)).isEmpty())
                .forEach(call -> scan.report(call.getArgument(2), "При периоде ≤ 0 планировщик выбрасывает "
                        + "IllegalArgumentException. Неположительной может быть только начальная задержка"));
    }
}
