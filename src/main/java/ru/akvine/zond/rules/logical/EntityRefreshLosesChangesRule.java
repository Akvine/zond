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
public class EntityRefreshLosesChangesRule extends EnterpriseRule {
    public EntityRefreshLosesChangesRule() {
        super(RuleCodes.ENTITY_REFRESH_LOSES_CHANGES_RULE_CODE,
                "Refresh может затереть изменения сущности до flush",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        PersistenceFlow.inspect(scan, PersistenceFlow.Kind.REFRESH_BEFORE_FLUSH);
    }
}
