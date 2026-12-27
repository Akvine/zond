package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.hibernate.BulkDeletes;

@Component
public class BulkDeleteBypassesSoftDeleteRule extends EnterpriseRule {
    public BulkDeleteBypassesSoftDeleteRule() {
        super(RuleCodes.BULK_DELETE_BYPASSES_SOFT_DELETE_RULE_CODE,
                "Массовый запрос обходит логическое удаление",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        BulkDeletes.inspect(scan);
    }
}
