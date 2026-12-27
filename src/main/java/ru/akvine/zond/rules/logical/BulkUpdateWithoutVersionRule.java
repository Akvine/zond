package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.hibernate.VersionedBulkUpdates;

@Component
public class BulkUpdateWithoutVersionRule extends EnterpriseRule {
    public BulkUpdateWithoutVersionRule() {
        super(RuleCodes.BULK_UPDATE_WITHOUT_VERSION_RULE_CODE,
                "Массовый UPDATE версионируемой сущности обходит поле версии",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        VersionedBulkUpdates.inspect(scan);
    }
}
