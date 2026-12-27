package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.hibernate.SoftDeleteVisibility;

@Component
public class DuplicateSoftDeleteColumnRule extends EnterpriseRule {
    public DuplicateSoftDeleteColumnRule() {
        super(RuleCodes.DUPLICATE_SOFT_DELETE_COLUMN_RULE_CODE,
                "Колонка @SoftDelete отображена для повторной записи",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        SoftDeleteVisibility.duplicateColumns(scan);
    }
}
