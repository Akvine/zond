package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.retry.ResilienceLimits;

@Component
public class ImplicitBulkheadCapacityRule extends EnterpriseRule {
    public ImplicitBulkheadCapacityRule() {
        super(RuleCodes.IMPLICIT_BULKHEAD_CAPACITY_RULE_CODE,
                "Запуск ThreadPoolBulkhead зависит от числа доступных процессоров",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        ResilienceLimits.inspect(scan, ResilienceLimits.Kind.PROCESSORS);
    }
}
