package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ServiceBoundaries;
import ru.akvine.zond.rules.support.Review;

@Component
public class CachePutOnRollbackRule extends EnterpriseRule {
    public CachePutOnRollbackRule() {
        super(RuleCodes.CACHE_PUT_ON_ROLLBACK_RULE_CODE,
                "Результат отменённой транзакции может попасть в кеш",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    protected void inspect(Review scan) {
        ServiceBoundaries.inspect(scan, ServiceBoundaries.Kind.CACHE_PUT_ON_ROLLBACK);
    }
}
