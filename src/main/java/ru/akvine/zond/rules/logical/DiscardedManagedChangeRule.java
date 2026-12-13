package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.PersistenceFlow;
import ru.akvine.zond.rules.support.Review;

@Component
public class DiscardedManagedChangeRule extends EnterpriseRule {
    public DiscardedManagedChangeRule() {
        super(RuleCodes.DISCARDED_MANAGED_CHANGE_RULE_CODE,
                "Изменения управляемой сущности могут потеряться до flush",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        PersistenceFlow.inspect(scan, PersistenceFlow.Kind.DISCARDED_MANAGED_CHANGE);
    }
}
