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
public class RemoteEffectAfterRollbackRule extends EnterpriseRule {
    public RemoteEffectAfterRollbackRule() {
        super(RuleCodes.REMOTE_EFFECT_AFTER_ROLLBACK_RULE_CODE,
                "Локальный откат может оставить изменение во внешнем сервисе",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    protected void inspect(Review scan) {
        ServiceBoundaries.inspect(scan, ServiceBoundaries.Kind.REMOTE_EFFECT_AFTER_ROLLBACK);
    }
}
